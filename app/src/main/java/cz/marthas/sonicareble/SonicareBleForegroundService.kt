package cz.marthas.sonicareble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * Owns the Android BLE scanner and BluetoothGatt connection.
 *
 * MainActivity remains the current Condor protocol/UI controller. The service
 * creates the BLE objects with its own Service context and forwards Android
 * callbacks to the currently bound controller. This keeps the physical BLE
 * connection and scanner attached to a foreground service while the screen is
 * off, without rewriting the proven Condor framing/queue implementation.
 */
class SonicareBleForegroundService : Service() {

    companion object {
        private const val TAG = "SonicareBleService"
        private const val CHANNEL_ID = "sonicare_ble_gateway"
        private const val NOTIFICATION_ID = 7401
        // Keep the CPU awake only while GATT traffic is active. The timeout
        // is refreshed by callbacks and is a safety net if disconnect is missed.
        private const val GATT_WAKELOCK_TIMEOUT_MS = 5 * 60 * 1000L
        // Avoid calling the system service for every high-frequency GATT notification.
        private const val GATT_WAKELOCK_REFRESH_INTERVAL_MS = 5_000L

        fun startIntent(context: android.content.Context): Intent =
            Intent(context, SonicareBleForegroundService::class.java)
    }

    inner class LocalBinder : Binder() {
        fun getService(): SonicareBleForegroundService = this@SonicareBleForegroundService
    }

    private val binder = LocalBinder()
    private val bleCallbackHandler = Handler(Looper.getMainLooper())
    private var foregroundActive = false
    private var foregroundStartError: String? = null
    private var bluetoothLeScanner: BluetoothLeScanner? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var activeScanCallback: ScanCallback? = null
    private var scanCallbackProxy: ScanCallback? = null
    private var gattCallbackDelegate: BluetoothGattCallback? = null
    private var logListener: ((String) -> Unit)? = null

    // A connectedDevice foreground service does not itself keep the CPU awake.
    // Hold a short, renewable partial wake lock only while GATT traffic is active.
    private var gattWakeLock: PowerManager.WakeLock? = null
    private var lastWakeLockPowerState: String? = null
    private var lastWakeLockRefreshAtMs = 0L

    // Reconnect scanning and retry timing belong to the service, not Activity timers.
    // Each partial wake lock is bounded and released when its operation ends.
    private var reconnectWakeLock: PowerManager.WakeLock? = null
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private var scanTimeoutRunnable: Runnable? = null
    private var reconnectRunnable: Runnable? = null
    private var scanFinishedCallback: (() -> Unit)? = null
    private var reconnectLockRefreshAtMs = 0L
    private val scanWakeLockTimeoutMs = 30_000L
    private val retryWakeLockTimeoutMs = 25_000L
    private val connectWakeLockTimeoutMs = 60_000L

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(BluetoothManager::class.java)
        bluetoothLeScanner = manager?.adapter?.bluetoothLeScanner
        serviceLog("Service created; BLE scanner available=${bluetoothLeScanner != null}")
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        serviceLog(
            "LIFECYCLE: onStartCommand() startId=$startId flags=$flags " +
                "foregroundActive=$foregroundActive"
        )
        try {
            val notification = buildNotification()
            val serviceType =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                } else {
                    0
                }

            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                serviceType
            )

            foregroundActive = true
            foregroundStartError = null
            serviceLog("Foreground active; type=connectedDevice")
        } catch (e: Exception) {
            foregroundActive = false
            foregroundStartError = "${e.javaClass.simpleName}: ${e.message}"
            serviceLog("FOREGROUND START FAILED: $foregroundStartError")
            stopSelf(startId)
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        serviceLog("LIFECYCLE: onBind()")
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        serviceLog("LIFECYCLE: onUnbind()")
        return super.onUnbind(intent)
    }

    fun isForegroundActive(): Boolean = foregroundActive

    fun getForegroundStartError(): String? = foregroundStartError

    fun setLogListener(listener: ((String) -> Unit)?) {
        logListener = listener
    }

    fun setGattCallbackDelegate(callback: BluetoothGattCallback?) {
        gattCallbackDelegate = callback
        serviceLog("GATT callback delegate ${if (callback == null) "detached" else "attached"}")
    }

    fun getBluetoothGatt(): BluetoothGatt? = bluetoothGatt

    fun setBluetoothGatt(gatt: BluetoothGatt?) {
        bluetoothGatt = gatt
        serviceLog(
            if (gatt == null) "GATT reference cleared"
            else "GATT reference stored id=${System.identityHashCode(gatt)}"
        )
    }

    @Suppress("MissingPermission")
    fun startBleScan(filters: List<ScanFilter>, settings: ScanSettings, delegate: ScanCallback, durationMs: Long, onFinished: () -> Unit): Boolean {
        val scanner = bluetoothLeScanner ?: run {
            serviceLog("SCAN failed: BluetoothLeScanner is unavailable")
            return false
        }
        cancelReconnect()
        stopBleScan()
        acquireReconnectWakeLock("BLE scan started", scanWakeLockTimeoutMs)
        val proxy = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                refreshReconnectWakeLock("BLE scan result", scanWakeLockTimeoutMs)
                delegate.onScanResult(callbackType, result)
            }
            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                refreshReconnectWakeLock("BLE batch scan results", scanWakeLockTimeoutMs)
                delegate.onBatchScanResults(results)
            }
            override fun onScanFailed(errorCode: Int) {
                serviceLog("BLE scan callback failed: errorCode=$errorCode")
                delegate.onScanFailed(errorCode)
                finishManagedScan("scan failed")
            }
        }
        return try {
            activeScanCallback = delegate
            scanCallbackProxy = proxy
            scanFinishedCallback = onFinished
            scanner.startScan(filters, settings, proxy)
            serviceLog("BLE filtered scan started by foreground service; filters=${filters.size}; duration=${durationMs}ms")
            val timeout = Runnable { finishManagedScan("scan window elapsed") }
            scanTimeoutRunnable = timeout
            reconnectHandler.postDelayed(timeout, durationMs)
            true
        } catch (e: Exception) {
            activeScanCallback = null
            scanCallbackProxy = null
            scanFinishedCallback = null
            releaseReconnectWakeLock("BLE scan start failed")
            serviceLog("BLE scan start failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    @Suppress("MissingPermission")
    fun stopBleScan(delegate: ScanCallback? = null) {
        val activeDelegate = activeScanCallback
        if (activeDelegate == null) return
        if (delegate != null && delegate !== activeDelegate) return
        scanTimeoutRunnable?.let { reconnectHandler.removeCallbacks(it) }
        scanTimeoutRunnable = null
        try {
            scanCallbackProxy?.let { bluetoothLeScanner?.stopScan(it) }
            serviceLog("BLE scan stopped by foreground service")
        } catch (e: Exception) {
            serviceLog("BLE scan stop failed: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            activeScanCallback = null
            scanCallbackProxy = null
            scanFinishedCallback = null
            releaseReconnectWakeLock("BLE scan stopped")
        }
    }

    private fun finishManagedScan(reason: String) {
        val callback = scanFinishedCallback
        if (activeScanCallback == null && callback == null) return
        serviceLog("SCAN window finished: $reason")
        stopBleScan()
        callback?.invoke()
    }

    fun scheduleReconnect(delayMs: Long, action: () -> Unit) {
        cancelReconnect()
        val boundedDelay = delayMs.coerceIn(0L, 120_000L)
        // Do not keep the CPU awake for the entire backoff interval. The
        // handler may run later if Android enters Doze; the wake lock is only
        // a short bounded grace period around the scheduled retry.
        acquireReconnectWakeLock("reconnect scheduled in ${boundedDelay}ms", retryWakeLockTimeoutMs)
        val task = Runnable {
            reconnectRunnable = null
            releaseReconnectWakeLock("reconnect timer fired")
            serviceLog("AUTO: service-owned reconnect timer fired")
            action()
        }
        reconnectRunnable = task
        serviceLog("AUTO: reconnect scheduled by service in ${boundedDelay}ms (requested=${delayMs}ms; max=120000ms)")
        reconnectHandler.postDelayed(task, boundedDelay)
    }

    fun cancelReconnect() {
        reconnectRunnable?.let { reconnectHandler.removeCallbacks(it) }
        reconnectRunnable = null
        releaseReconnectWakeLock("reconnect cancelled")
    }

    private fun acquireReconnectWakeLock(reason: String, timeoutMs: Long) {
        try {
            val lock = reconnectWakeLock ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:SonicareReconnect")
                ?.apply { setReferenceCounted(false) }
                ?.also { reconnectWakeLock = it }
            if (lock == null) {
                serviceLog("RECONNECT WAKELOCK: unavailable; reason=$reason")
                return
            }
            lock.acquire(timeoutMs.coerceAtLeast(1_000L))
            reconnectLockRefreshAtMs = SystemClock.elapsedRealtime()
            serviceLog("RECONNECT WAKELOCK: acquired; timeout=${timeoutMs}ms; reason=$reason")
        } catch (e: Exception) {
            serviceLog("RECONNECT WAKELOCK: acquire failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun refreshReconnectWakeLock(reason: String, timeoutMs: Long) {
        val now = SystemClock.elapsedRealtime()
        if (reconnectWakeLock?.isHeld != true || now - reconnectLockRefreshAtMs >= 5_000L) {
            acquireReconnectWakeLock(reason, timeoutMs)
        }
    }

    private fun releaseReconnectWakeLock(reason: String) {
        try {
            reconnectWakeLock?.let { if (it.isHeld) it.release() }
            reconnectLockRefreshAtMs = 0L
            serviceLog("RECONNECT WAKELOCK: released; reason=$reason")
        } catch (e: Exception) {
            serviceLog("RECONNECT WAKELOCK: release failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
    /**
     * Ignore late callbacks from a GATT instance that has already disconnected.
     * Such callbacks must not reacquire the CPU wake lock for an obsolete connection.
     */
    private fun refreshGattWakeLockForCurrentGatt(gatt: BluetoothGatt, reason: String) {
        if (bluetoothGatt === gatt) {
            refreshGattWakeLock(reason)
        } else {
            serviceLog("WAKELOCK: ignored callback from stale GATT object; reason=$reason; gattId=${System.identityHashCode(gatt)}")
        }
    }

    /** Refresh the bounded CPU wake lock while GATT callbacks are active. */
    private fun refreshGattWakeLock(reason: String) {
        try {
            val lock = gattWakeLock ?: run {
                val powerManager = getSystemService(PowerManager::class.java)
                powerManager?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "$packageName:SonicareGatt"
                )?.apply {
                    setReferenceCounted(false)
                }?.also { gattWakeLock = it }
            }

            if (lock == null) {
                serviceLog("WAKELOCK: unavailable; reason=$reason")
                return
            }

            val now = SystemClock.elapsedRealtime()
            val newlyAcquired = !lock.isHeld
            val refreshDue =
                newlyAcquired ||
                    lastWakeLockRefreshAtMs == 0L ||
                    now - lastWakeLockRefreshAtMs >= GATT_WAKELOCK_REFRESH_INTERVAL_MS

            // PowerManager owns the timeout. Re-acquire only periodically rather
            // than making a system-service call for every GATT notification.
            if (refreshDue) {
                lock.acquire(GATT_WAKELOCK_TIMEOUT_MS)
                lastWakeLockRefreshAtMs = now
            }

            val powerManager = getSystemService(PowerManager::class.java)
            val powerState =
                "interactive=${powerManager?.isInteractive}; " +
                    "deviceIdle=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) powerManager?.isDeviceIdleMode else "n/a"}"
            if (newlyAcquired) {
                serviceLog("WAKELOCK: acquired; reason=$reason; $powerState")
            } else if (refreshDue) {
                serviceLog("WAKELOCK: timeout refreshed; reason=$reason; $powerState")
            } else if (lastWakeLockPowerState != powerState) {
                serviceLog("WAKELOCK: power state changed; reason=$reason; $powerState")
            }
            lastWakeLockPowerState = powerState
        } catch (e: Exception) {
            serviceLog("WAKELOCK: acquire/refresh failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun releaseGattWakeLock(reason: String) {
        try {
            val lock = gattWakeLock
            if (lock?.isHeld == true) {
                lock.release()
                serviceLog("WAKELOCK: released; reason=$reason")
            }
            lastWakeLockRefreshAtMs = 0L
            lastWakeLockPowerState = null
        } catch (e: Exception) {
            serviceLog("WAKELOCK: release failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @Suppress("MissingPermission")
    fun connectGatt(device: BluetoothDevice): BluetoothGatt? {
        if (bluetoothGatt != null) {
            serviceLog("GATT connect ignored: an existing GATT object is still stored")
            return bluetoothGatt
        }

        val proxy = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(
                gatt: BluetoothGatt,
                status: Int,
                newState: Int
            ) {
                serviceLog("GATT callback in Service: state=$newState status=$status")
                if (bluetoothGatt === gatt) {
                    if (newState == BluetoothGatt.STATE_CONNECTED) {
                        refreshGattWakeLock("GATT connected")
                        releaseReconnectWakeLock("GATT connected; GATT wake lock is active")
                    } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                        // Drop the service-owned reference before forwarding the callback.
                        // MainActivity closes this disconnected object; clearing it here
                        // allows the next reconnect attempt to create a fresh BluetoothGatt.
                        bluetoothGatt = null
                        serviceLog("GATT reference cleared after disconnect; gattId=${System.identityHashCode(gatt)}")
                        releaseGattWakeLock("GATT disconnected")
                        releaseReconnectWakeLock("GATT disconnected")
                    }
                } else {
                    serviceLog("GATT: ignored state callback from stale object; gattId=${System.identityHashCode(gatt)}")
                }
                gattCallbackDelegate?.onConnectionStateChange(gatt, status, newState)
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                refreshGattWakeLockForCurrentGatt(gatt, "services discovered")
                gattCallbackDelegate?.onServicesDiscovered(gatt, status)
            }

            @Deprecated("Deprecated in Android 13; use value overload")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                refreshGattWakeLockForCurrentGatt(gatt, "characteristic read callback")
                gattCallbackDelegate?.onCharacteristicRead(gatt, characteristic, status)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                refreshGattWakeLockForCurrentGatt(gatt, "characteristic read callback")
                gattCallbackDelegate?.onCharacteristicRead(gatt, characteristic, value, status)
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int
            ) {
                refreshGattWakeLockForCurrentGatt(gatt, "descriptor write callback")
                gattCallbackDelegate?.onDescriptorWrite(gatt, descriptor, status)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                refreshGattWakeLockForCurrentGatt(gatt, "characteristic write callback")
                gattCallbackDelegate?.onCharacteristicWrite(gatt, characteristic, status)
            }

            @Deprecated("Deprecated in Android 13; use value overload")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                refreshGattWakeLockForCurrentGatt(gatt, "notification callback")
                gattCallbackDelegate?.onCharacteristicChanged(gatt, characteristic)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                refreshGattWakeLockForCurrentGatt(gatt, "notification callback")
                gattCallbackDelegate?.onCharacteristicChanged(gatt, characteristic, value)
            }
        }

        acquireReconnectWakeLock("GATT connection attempt", connectWakeLockTimeoutMs)
        return try {
            val gatt = device.connectGatt(
                this,
                false,
                proxy,
                BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK,
                bleCallbackHandler
            )
            if (gatt == null) {
                releaseReconnectWakeLock("GATT connect returned null")
                serviceLog("GATT connect returned null BluetoothGatt")
                return null
            }
            bluetoothGatt = gatt
            serviceLog(
                "GATT connect created from Service context; " +
                    "device=${device.address}; gattId=${System.identityHashCode(gatt)}"
            )
            gatt
        } catch (e: Exception) {
            releaseReconnectWakeLock("GATT connection attempt failed")
            serviceLog("GATT connect exception: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    @Suppress("MissingPermission")
    fun disconnectGatt() {
        cancelReconnect()
        releaseReconnectWakeLock("manual GATT disconnect requested")
        releaseGattWakeLock("manual GATT disconnect requested")
        val gatt = bluetoothGatt ?: return
        serviceLog("GATT disconnect requested by client")
        try {
            gatt.disconnect()
        } catch (e: Exception) {
            serviceLog("GATT disconnect exception: ${e.message}")
        }
    }

    @Suppress("MissingPermission")
    fun shutdownGateway() {
        serviceLog("Gateway shutdown requested")
        cancelReconnect()
        releaseReconnectWakeLock("gateway shutdown")
        releaseGattWakeLock("gateway shutdown")
        stopBleScan()
        val gatt = bluetoothGatt
        bluetoothGatt = null
        if (gatt != null) {
            try {
                gatt.disconnect()
            } catch (_: Exception) {
            }
            try {
                gatt.close()
            } catch (_: Exception) {
            }
        }
        gattCallbackDelegate = null
        logListener = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundActive = false
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        serviceLog("LIFECYCLE: onTaskRemoved() -> shutdownGateway()")

        serviceLog("Task removed; stopping BLE gateway")
        shutdownGateway()
        super.onTaskRemoved(rootIntent)
    }

    private fun serviceLog(message: String) {
        Log.i(TAG, message)
        try {
            logListener?.invoke(message)
        } catch (e: Exception) {
            Log.w(TAG, "Log listener failed", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sonicare BLE gateway",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Stav služby pro udržení BLE gateway na pozadí"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        createNotificationChannel()
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Sonicare BLE Gateway v${BuildConfig.VERSION_NAME}")
            .setContentText("BLE spojení běží na pozadí · v${BuildConfig.VERSION_NAME}")
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(contentPendingIntent)
            .build()
    }

    override fun onDestroy() {
        serviceLog(
            "LIFECYCLE: onDestroy(); foregroundActive=$foregroundActive; " +
                "gattPresent=${bluetoothGatt != null}"
        )
        cancelReconnect()
        releaseReconnectWakeLock("service destroyed")
        releaseGattWakeLock("service destroyed")
        serviceLog("Service destroyed")
        stopBleScan()
        val gatt = bluetoothGatt
        bluetoothGatt = null
        try {
            gatt?.close()
        } catch (_: Exception) {
        }
        gattCallbackDelegate = null
        logListener = null
        foregroundActive = false
        super.onDestroy()
    }
}
