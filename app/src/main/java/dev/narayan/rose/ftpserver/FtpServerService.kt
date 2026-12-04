package dev.narayan.rose.ftpserver

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.content.ContextCompat
import dev.narayan.rose.SettingsManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import kotlin.concurrent.thread

enum class FtpServerState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING
}

class FtpServerService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var wakeWifiLock: WakeWifiLock
    private lateinit var notification: FtpServerNotification
    private lateinit var settings: SettingsManager

    private var ftpServer: FtpServer? = null
    @Volatile
    private var stopRequested = false
    @Volatile
    private var activeStopThread: Thread? = null

    private var connectivityManager: ConnectivityManager? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private fun refreshNotification() {
            mainHandler.post {
                if (_state.value == FtpServerState.RUNNING) {
                    notification.updateNotification()
                }
            }
        }

        override fun onAvailable(network: Network) {
            refreshNotification()
        }

        override fun onLost(network: Network) {
            refreshNotification()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            refreshNotification()
        }
    }

    override fun onCreate() {
        super.onCreate()
        wakeWifiLock = WakeWifiLock(this, "ROSE:FtpServer")
        notification = FtpServerNotification(this)
        settings = SettingsManager(this)

        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        try {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
        } catch (_: Exception) {
            // Best-effort network change monitoring
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            executeStop()
            stopSelf()
            return START_NOT_STICKY
        }
        executeStart()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        executeStop()
        stopSelf()
    }

    override fun onTimeout(startId: Int) {
        executeStop()
        stopSelf(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        executeStop()
        stopSelf(startId)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
            // ignore
        }
        executeStop()
    }

    private fun executeStart() {
        stopRequested = false
        if (_state.value == FtpServerState.STARTING || _state.value == FtpServerState.RUNNING) {
            return
        }
        _state.value = FtpServerState.STARTING
        wakeWifiLock.isAcquired = true
        notification.startForeground()

        val pendingStop = activeStopThread
        thread(name = "FtpServer-Start", isDaemon = true) {
            try {
                // Wait for any in-flight stop to release the port before binding again
                pendingStop?.join(3000L)
            } catch (_: InterruptedException) {
            }
            if (stopRequested) {
                mainHandler.post {
                    _state.value = FtpServerState.STOPPED
                    wakeWifiLock.isAcquired = false
                    notification.stopForeground()
                    stopSelf()
                }
                return@thread
            }

            try {
                val username = if (settings.ftpServerAnonymousLogin) {
                    USERNAME_ANONYMOUS
                } else {
                    settings.ftpServerUsername
                }
                val password = if (settings.ftpServerAnonymousLogin) {
                    null
                } else {
                    settings.ftpServerPassword.ifEmpty { null }
                }
                val port = settings.ftpServerPort
                val homeDir = File(settings.ftpServerHomeDirectory)
                val writable = settings.ftpServerWritable

                val server = FtpServer(
                    username = username,
                    password = password,
                    port = port,
                    homeDirectory = homeDir,
                    writable = writable,
                    anonymousLogin = settings.ftpServerAnonymousLogin
                )
                server.start()
                if (stopRequested) {
                    try {
                        server.stop()
                    } catch (_: Exception) {
                    }
                    mainHandler.post {
                        _state.value = FtpServerState.STOPPED
                        wakeWifiLock.isAcquired = false
                        notification.stopForeground()
                        stopSelf()
                    }
                    return@thread
                }
                ftpServer = server
                mainHandler.post {
                    if (stopRequested) {
                        executeStop()
                        stopSelf()
                    } else {
                        _state.value = FtpServerState.RUNNING
                        notification.updateNotification()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                mainHandler.post {
                    _state.value = FtpServerState.STOPPED
                    wakeWifiLock.isAcquired = false
                    notification.stopForeground()
                    Toast.makeText(this@FtpServerService, "FTP Server error: ${e.message}", Toast.LENGTH_LONG).show()
                    stopSelf()
                }
            }
        }
    }

    private fun executeStop() {
        stopRequested = true
        _state.value = FtpServerState.STOPPING
        wakeWifiLock.isAcquired = false
        try {
            notification.stopForeground()
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val server = ftpServer
        ftpServer = null

        if (server == null) {
            // If a start thread is still unwinding, it will transition state to STOPPED.
            // Otherwise, mark STOPPED immediately.
            if (activeStopThread == null) {
                _state.value = FtpServerState.STOPPED
            }
            return
        }

        val stopThread = thread(name = "FtpServer-Stop", isDaemon = true) {
            try {
                server.stop()
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                activeStopThread = null
                mainHandler.post {
                    if (stopRequested) {
                        _state.value = FtpServerState.STOPPED
                    }
                }
            }
        }
        activeStopThread = stopThread
    }

    companion object {
        const val USERNAME_ANONYMOUS = "anonymous"
        const val ACTION_STOP = "dev.narayan.rose.ftpserver.ACTION_STOP"

        private val _state = MutableStateFlow(FtpServerState.STOPPED)
        val state: StateFlow<FtpServerState> = _state.asStateFlow()

        val isRunning: Boolean
            get() = _state.value == FtpServerState.RUNNING || _state.value == FtpServerState.STARTING

        fun start(context: Context) {
            val intent = Intent(context, FtpServerService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            _state.value = FtpServerState.STOPPING
            val intent = Intent(context, FtpServerService::class.java)
            val stopped = context.stopService(intent)
            if (!stopped) {
                _state.value = FtpServerState.STOPPED
            }
        }

        fun toggle(context: Context) {
            when (_state.value) {
                FtpServerState.STARTING, FtpServerState.STOPPING -> {}
                FtpServerState.RUNNING -> stop(context)
                FtpServerState.STOPPED -> start(context)
            }
        }
    }
}
