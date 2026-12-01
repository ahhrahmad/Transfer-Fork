// SPDX-License-Identifier: MIT
package com.transfer.fork.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.transfer.fork.util.Constants
import com.transfer.fork.MainActivity
import com.transfer.fork.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

data class IpPermissionRequest(val ipAddress: String, val deferred: CompletableDeferred<Boolean>)


class FileServerService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {

    private val binder = LocalBinder()
    private var rustHandle: Long = 0L
    private var safBridge: SafBridge? = null
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)

    private val _serverState = MutableStateFlow<ServerState>(ServerState.UserStopped)
    val serverState: StateFlow<ServerState> = _serverState.asStateFlow()

    private val _ipPermissionRequests =
        MutableSharedFlow<IpPermissionRequest>(replay = 0, extraBufferCapacity = 1)
    val ipPermissionRequests = _ipPermissionRequests.asSharedFlow()

    private val _pullRefresh = MutableSharedFlow<Unit>(replay = 0)
    val pullRefresh: SharedFlow<Unit> = _pullRefresh.asSharedFlow()

    private lateinit var sharedPreferences: SharedPreferences
    private val approvedIps = ConcurrentHashMap<String, Long>()
    private lateinit var networkHelper: NetworkHelper
    
    // Timeout untuk approval (5 detik) untuk mencegah hang
    private val approvalTimeout = 5000L

    var currentSharedFolderUri: Uri? = null
        private set

    @Volatile
    private var isActivityInForeground = false
    private val pendingNotificationRequests =
        java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    private val pendingIntentFlags by lazy {
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    }

    inner class LocalBinder : Binder() {
        fun getService(): FileServerService = this@FileServerService
    }

    companion object {
        private val logger = Timber.tag("FileServerService")

        // Constants for IP Permission Notification
        const val PERMISSION_NOTIFICATION_CHANNEL_ID = "ip_permission_channel"
        const val ACTION_IP_PERMISSION_RESPONSE =
            "com.transfer.fork.ACTION_IP_PERMISSION_RESPONSE"
        const val EXTRA_IP_ADDRESS = "extra_ip_address"
        const val EXTRA_IP_PERMISSION_APPROVED = "extra_ip_permission_approved"
    }

    override fun onCreate() {
        super.onCreate()
        sharedPreferences = getSharedPreferences(Constants.SHARED_PREFS_NAME, MODE_PRIVATE)

        sharedPreferences.registerOnSharedPreferenceChangeListener(this) // track changes
        createNotificationChannel()

        networkHelper = NetworkHelper(this)
        networkHelper.register()
        observeIpChanges()

        logger.d("FileServerService onCreate")
    }

    private fun observeIpChanges() {
        serviceScope.launch {
            networkHelper.networkInfo.collectLatest { info ->
                val ipAddress = info.mainIp

                val currentState = _serverState.value
                if (currentState is ServerState.Error || currentState is ServerState.UserStopped) { // ignore user stopped/error IP changes
                    return@collectLatest
                }

                if (currentState is ServerState.AwaitNetwork || currentState is ServerState.Running) {
                    if (ipAddress != null) {
                        if (currentState is ServerState.Running && currentState.hosts.mainIp != ipAddress) {
                            logger.i("IP address changed from ${currentState.hosts.mainIp} to $ipAddress. restarting server.")
                            startServer()
                        }
                        else{ // ServerState.AwaitNetwork
                            logger.i("IP address changed to $ipAddress.  restarting server.")
                            startServer()
                        }
                        updateNotification()
                    } else {
                        logger.w("WiFi disconnected. Stopping server.")
                        stopServer(ServerState.AwaitNetwork) // This will also update notification
                    }

                }
            }
        }
    }

    fun activityResumed() {
        isActivityInForeground = true
        if (pendingNotificationRequests.isNotEmpty()) {
            serviceScope.launch {
                val requestsToForward = pendingNotificationRequests.toMap()
                pendingNotificationRequests.clear()
                requestsToForward.forEach { (ip, deferred) ->
                    val notificationManager =
                        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    notificationManager.cancel(ip.hashCode())
                    logger.d("Forwarding background IP request for $ip to foreground activity.")
                    _ipPermissionRequests.emit(IpPermissionRequest(ip, deferred))
                }
            }
        }
    }

    fun activityPaused() {
        isActivityInForeground = false
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        val passwordKey = getString(R.string.pref_key_server_password)
        val ipPermissionKey = getString(R.string.pref_key_ip_permission_enabled)

        // Check if a setting that requires a server restart was changed
        if (key == passwordKey || key == ipPermissionKey) {
            // Only restart if the server is currently running
            if (rustHandle != 0L) {
                logger.i("A server setting changed. Restarting server.")
                startServer() // The restart is now handled by startServer
            }
        }
    }

    // Called from the server to create a “refresh” event
    fun notifyFilePushed() {
        CoroutineScope(Dispatchers.Default).launch {
            _pullRefresh.emit(Unit)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(Constants.NOTIFICATION_ID, createNotification())
        logger.d("onStartCommand: ${intent?.action}")
        when (intent?.action) {
            Constants.ACTION_START_SERVICE -> {
                val folderUriString = intent.getStringExtra(Constants.EXTRA_FOLDER_URI)
                if (folderUriString != null) {
                    currentSharedFolderUri = folderUriString.toUri()
                    startServer()
                } else {
                    logger.e("Folder URI missing, stopping service")
                    _serverState.value = ServerState.Error("Folder URI missing.")
                    stopSelf()
                }
            }

            Constants.ACTION_STOP_SERVICE -> {
                stopServer(ServerState.UserStopped)
                stopSelf()
            }

            ACTION_IP_PERMISSION_RESPONSE -> handleIpPermissionResponse(intent)
        }
        return START_NOT_STICKY
    }

    private fun handleIpPermissionResponse(intent: Intent) {
        val ipAddress = intent.getStringExtra(EXTRA_IP_ADDRESS)
        val approved = intent.getBooleanExtra(EXTRA_IP_PERMISSION_APPROVED, false)
        if (ipAddress == null) {
            logger.e("IP address missing in permission response intent.")
            return
        }
        val deferred = pendingNotificationRequests.remove(ipAddress)
        if (deferred != null) {
            if (!deferred.isCompleted) {
                logger.i("Completing permission for $ipAddress with result: $approved via notification.")
                deferred.complete(approved)
            }
        }
        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(ipAddress.hashCode())
    }

    private fun stopRustServer() {
        val handle = rustHandle
        rustHandle = 0L
        safBridge = null
        if (handle != 0L) RustServer.stop0(handle)
    }

    private fun startServer() {
        serviceScope.launch {
            _serverState.value = ServerState.Starting
            updateNotification()

            stopRustServer()

            if (currentSharedFolderUri == null) {
                _serverState.value = ServerState.Error("Shared folder not set.")
                updateNotification()
                return@launch
            }
            val baseDocFile =
                DocumentFile.fromTreeUri(this@FileServerService, currentSharedFolderUri!!)
            if (baseDocFile == null || !baseDocFile.canRead()) {
                _serverState.value = ServerState.Error("Shared folder not accessible.")
                updateNotification()
                return@launch
            }

            try {
                val networkState = networkHelper.networkInfo.value

                val ipAddress = networkState.mainIp
                if (ipAddress == null) {
                    _serverState.value = ServerState.AwaitNetwork
                    logger.e("Failed to get local IP address.")
                    updateNotification()
                    return@launch
                }

                val bridge = SafBridge(
                    this@FileServerService, applicationContext, currentSharedFolderUri!!
                )
                safBridge = bridge
                rustHandle = RustServer.start0(
                    RustServer.configJson(
                        applicationContext, Constants.SERVER_PORT, getServerPassword()
                    ),
                    bridge,
                )

                _serverState.value = ServerState.Running(networkState, Constants.SERVER_PORT)
                logger.i("Server started on $ipAddress:${Constants.SERVER_PORT}")
                updateNotification()
            } catch (e: Exception) {
                val cause = e.cause;
                if (cause is java.net.BindException || e is java.net.BindException){
                    logger.e("Port ${Constants.SERVER_PORT} is already in use. ")
                    _serverState.value = ServerState.Error("Port ${Constants.SERVER_PORT} is already in use.")
                };
                else{
                logger.e(e)
                _serverState.value = ServerState.Error("INTERNAL: Failed to start server: ${e.localizedMessage}")

                }
                stopRustServer()
                updateNotification()
            }
        }
    }

    private fun stopServer(state: ServerState) {
        serviceScope.launch {
            try {
                stopRustServer()
            } catch (e: Exception) {
                logger.e(e, "Exception while stopping server $e")
            } finally {
                _serverState.value = state
                logger.i("Server stopped.")
                stopForeground(STOP_FOREGROUND_REMOVE)
                if (state != ServerState.UserStopped) updateNotification() // if user stopped, the notification can be removed
            }

        }
    }

    suspend fun requestIpApprovalFromClient(ipAddress: String): Boolean {
        val startTime = System.currentTimeMillis()
        logger.d("Requesting IP approval from $ipAddress")
        
        val now = System.currentTimeMillis()
        approvedIps.entries.removeIf { (_, expiryTime) -> expiryTime <= now }
        if (approvedIps.containsKey(ipAddress)) {
            logger.i("IP $ipAddress already approved (cached)")
            return true
        }

        // Rust asks from several worker threads at once; pack them onto one prompt per IP.
        val (deferred, isOwner) = synchronized(pendingNotificationRequests) {
            val existing = pendingNotificationRequests[ipAddress]
            if (existing != null) {
                logger.d("Using existing deferred for $ipAddress")
                existing to false
            } else {
                logger.d("Creating new deferred for $ipAddress")
                CompletableDeferred<Boolean>()
                    .also { pendingNotificationRequests[ipAddress] = it } to true
            }
        }
        
        if (!isOwner) {
            return try {
                logger.d("Waiting for deferred approval for $ipAddress")
                val result = withTimeout(approvalTimeout) {
                    deferred.await()
                }
                val waitTime = System.currentTimeMillis() - startTime
                logger.i("Deferred approval for $ipAddress: $result (${waitTime}ms)")
                result
            } catch (e: TimeoutCancellationException) {
                val waitTime = System.currentTimeMillis() - startTime
                logger.w("Timeout waiting for approval for $ipAddress (${waitTime}ms)")
                false
            } catch (e: CancellationException) {
                val waitTime = System.currentTimeMillis() - startTime
                logger.w("Approval for $ipAddress was cancelled (${waitTime}ms)")
                false
            }
        }

        if (isActivityInForeground) {
            logger.d("Activity is in foreground. Emitting request to UI.")
            _ipPermissionRequests.emit(IpPermissionRequest(ipAddress, deferred))
        } else {
            logger.d("Activity is in background. Showing notification for IP permission.")
            showIpPermissionNotification(ipAddress)
        }

        val approved = try {
            logger.d("Waiting for approval response for $ipAddress")
            withTimeout(approvalTimeout) {
                deferred.await()
            }
        } catch (e: TimeoutCancellationException) {
            val waitTime = System.currentTimeMillis() - startTime
            logger.w("Timeout waiting for approval response for $ipAddress (${waitTime}ms)")
            false
        } catch (e: CancellationException) {
            val waitTime = System.currentTimeMillis() - startTime
            logger.w("IP approval for $ipAddress was cancelled (${waitTime}ms)")
            false
        }
        
        // Removal and cache write must be atomic, or a fast-follow request sees
        // no pending prompt and no cached approval -> its prompt is never shown
        // and the Rust worker thread blocks forever.
        synchronized(pendingNotificationRequests) {
            pendingNotificationRequests.remove(ipAddress)
            if (approved) {
                approvedIps[ipAddress] = now + Constants.IP_PERMISSION_VALIDITY_MS
                logger.i("IP $ipAddress approved and cached")
            } else {
                logger.i("IP $ipAddress denied")
            }
        }
        
        val totalTime = System.currentTimeMillis() - startTime
        logger.i("IP approval process for $ipAddress completed: $approved (${totalTime}ms)")
        return approved
    }

    fun isIpPermissionRequired(): Boolean =
        sharedPreferences.getBoolean(getString(R.string.pref_key_ip_permission_enabled), true)

    fun isPasswordProtectionEnabled(): Boolean =
        !sharedPreferences.getString(getString(R.string.pref_key_server_password), null)
            .isNullOrEmpty()

    fun getServerPassword(): String? =
        sharedPreferences.getString(getString(R.string.pref_key_server_password), null)

    fun checkPassword(providedPassword: String): Boolean = getServerPassword() == providedPassword

    private fun createNotificationChannel() {
        val serviceChannel = NotificationChannel(
            Constants.NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        serviceChannel.description = getString(R.string.notification_channel_description)
        val permissionChannel = NotificationChannel(
            PERMISSION_NOTIFICATION_CHANNEL_ID,
            "IP Permission Requests",
            NotificationManager.IMPORTANCE_HIGH
        )
        permissionChannel.description =
            "Shows notifications to allow or deny connections from new IP addresses."
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(serviceChannel)
        manager.createNotificationChannel(permissionChannel)
    }

    private fun showIpPermissionNotification(ipAddress: String) {
        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val uniqueId = ipAddress.hashCode()
        val contentIntent = Intent(this, MainActivity::class.java).let {
            PendingIntent.getActivity(this, uniqueId, it, pendingIntentFlags)
        }
        val allowIntent = Intent(this, FileServerService::class.java).apply {
            action = ACTION_IP_PERMISSION_RESPONSE
            putExtra(EXTRA_IP_ADDRESS, ipAddress)
            putExtra(EXTRA_IP_PERMISSION_APPROVED, true)
        }
        val allowPendingIntent =
            PendingIntent.getService(this, uniqueId * 2, allowIntent, pendingIntentFlags)
        val denyIntent = Intent(this, FileServerService::class.java).apply {
            action = ACTION_IP_PERMISSION_RESPONSE
            putExtra(EXTRA_IP_ADDRESS, ipAddress)
            putExtra(EXTRA_IP_PERMISSION_APPROVED, false)
        }
        val denyPendingIntent =
            PendingIntent.getService(this, uniqueId * 2 + 1, denyIntent, pendingIntentFlags)
        val notification = NotificationCompat.Builder(this, PERMISSION_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.permission_request_title))
            .setContentText(getString(R.string.permission_request_message, ipAddress))
            .setSmallIcon(R.drawable.ic_swap_vert).setContentIntent(contentIntent)
            .setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, getString(R.string.allow), allowPendingIntent)
            .addAction(0, getString(R.string.deny), denyPendingIntent).build()
        notificationManager.notify(uniqueId, notification)
    }

    private fun updateNotification() {
        val notification = createNotification()
        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(Constants.NOTIFICATION_ID, notification)
    }

    private fun createNotification(): Notification {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent =
            PendingIntent.getActivity(this, 0, notificationIntent, pendingIntentFlags)
        val stopIntent = Intent(this, FileServerService::class.java).apply {
            action = Constants.ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(this, 0, stopIntent, pendingIntentFlags)

        val (title, text) = when (val state = _serverState.value) {
            is ServerState.Running -> getString(R.string.file_server_notification_title) to getString(
                R.string.file_server_notification_text, state.hosts.mainIp, state.port
            )

            is ServerState.Starting -> getString(R.string.file_server_notification_title) to getString(
                R.string.server_starting
            )

            is ServerState.UserStopped -> getString(R.string.file_server_notification_title) to getString(
                R.string.server_stopped
            )
            is ServerState.AwaitNetwork -> getString(R.string.file_server_notification_title) to getString(
                R.string.waiting_for_network
            )

            is ServerState.Error -> getString(R.string.file_server_notification_title) to getString(
                R.string.server_error_format, state.message
            )
        }

        return NotificationCompat.Builder(this, Constants.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title).setContentText(text).setSmallIcon(R.drawable.ic_swap_vert)
            .setContentIntent(pendingIntent).setOngoing(true)
            .addAction(R.drawable.ic_stop_black, getString(R.string.stop_server), stopPendingIntent)
            .build()
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        logger.d("FileServerService onDestroy")
        networkHelper.unregister()
        sharedPreferences.unregisterOnSharedPreferenceChangeListener(this)
        stopServer(ServerState.UserStopped) // Ensure server is stopped
        serviceJob.cancel() // Cancel all coroutines in this scope
        super.onDestroy()
    }

}