package com.eladkay.vibeview.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.eladkay.vibeview.Prefs
import com.eladkay.vibeview.R
import com.eladkay.vibeview.airplay.AirPlayConfig
import com.eladkay.vibeview.airplay.AirPlayServer
import com.eladkay.vibeview.dlna.DlnaConfig
import com.eladkay.vibeview.dlna.DlnaRenderer
import com.eladkay.vibeview.ui.MainActivity
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors

/**
 * Foreground service owning the AirPlay receiver sockets and Bonjour advertisement.
 * Media rendering is coordinated through [ReceiverSessionHub].
 */
class AirPlayService : Service() {

    private var multicastLock: WifiManager.MulticastLock? = null

    /** Serializes server start/stop so a restart never overlaps the previous instance. */
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "AirPlayLifecycle") }
    private val mainHandler = Handler(Looper.getMainLooper())

    // Touched only on [worker].
    private var server: AirPlayServer? = null
    private var dlnaRenderer: DlnaRenderer? = null
    private var boundAddress: InetAddress? = null

    private val recheckAddress = Runnable { worker.execute(::rebindIfAddressChanged) }

    /**
     * The advertised address is fixed when the servers start, so a new DHCP lease or a
     * switch between Ethernet and Wi-Fi would leave Bonjour and SSDP pointing senders
     * at an address the TV no longer has. Re-check on every network change.
     */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = scheduleAddressCheck()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
            scheduleAddressCheck()
        override fun onLost(network: Network) = scheduleAddressCheck()
    }

    override fun onCreate() {
        super.onCreate()
        startInForeground()
        acquireMulticastLock()
        worker.execute(::startServer)
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                .registerDefaultNetworkCallback(networkCallback)
        }.onFailure { Log.w(TAG, "Could not watch for network changes", it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                .unregisterNetworkCallback(networkCallback)
        }
        mainHandler.removeCallbacks(recheckAddress)
        worker.execute(::stopServer)
        worker.shutdown()
        ReceiverSessionHub.shutdown()
        ReceiverSessionHub.updateServerInfo(
            ServerInfo(Prefs.deviceName(this), null, running = false)
        )
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
        super.onDestroy()
    }

    /** Link changes arrive in bursts; wait for them to settle before reacting. */
    private fun scheduleAddressCheck() {
        mainHandler.removeCallbacks(recheckAddress)
        mainHandler.postDelayed(recheckAddress, ADDRESS_CHECK_DELAY_MS)
    }

    private fun rebindIfAddressChanged() {
        if (worker.isShutdown) return
        // While the network is down keep what we have; there is nobody to advertise to.
        val current = pickLocalAddress() ?: return
        if (current == boundAddress) return
        Log.i(TAG, "Local address changed ${boundAddress?.hostAddress} -> ${current.hostAddress}, restarting receiver")
        ReceiverSessionHub.shutdown()
        stopServer()
        startServer()
    }

    private fun stopServer() {
        ReceiverSessionHub.attachDlna(null)
        runCatching { server?.stop() }
        runCatching { dlnaRenderer?.stop() }
        server = null
        dlnaRenderer = null
        boundAddress = null
    }

    private fun startServer() {
        val deviceName = Prefs.deviceName(this)
        val passcode = if (Prefs.requirePasscode(this)) Prefs.passcode(this) else null
        val config = AirPlayConfig(
            serverName = deviceName,
            deviceId = Prefs.deviceId(this),
            password = passcode,
        )
        ReceiverSessionHub.audioEnabled = Prefs.audioEnabled(this)

        val address = pickLocalAddress()
        if (address == null) {
            // No network yet (e.g. started at boot before Wi-Fi associates). The network
            // callback starts the receiver once an address shows up.
            Log.i(TAG, "No LAN address yet, waiting for the network")
            ReceiverSessionHub.updateServerInfo(
                ServerInfo(deviceName, null, running = false, passcode = passcode)
            )
            return
        }
        try {
            val newServer = AirPlayServer(config, ReceiverSessionHub)
            ReceiverSessionHub.attach(this, newServer)
            newServer.start(address)
            server = newServer
            boundAddress = address

            // A DLNA failure (e.g. port 1900 busy) must not take down AirPlay.
            runCatching {
                val renderer = DlnaRenderer(
                    DlnaConfig(friendlyName = deviceName, uuid = Prefs.dlnaUuid(this)),
                    ReceiverSessionHub,
                )
                renderer.start(address)
                dlnaRenderer = renderer
                ReceiverSessionHub.attachDlna(renderer)
            }.onFailure { Log.w(TAG, "DLNA renderer failed to start", it) }

            ReceiverSessionHub.updateServerInfo(
                ServerInfo(deviceName, address.hostAddress, running = true, passcode = passcode)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start AirPlay server", e)
            ReceiverSessionHub.updateServerInfo(
                ServerInfo(deviceName, null, running = false, passcode = passcode)
            )
            stopSelf()
        }
    }

    private fun startInForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notification_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            // High importance so the full-screen intent that pulls the receiver UI
            // forward is allowed to interrupt.
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID_SESSION,
                    getString(R.string.notification_channel_session),
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_text, Prefs.deviceName(this)))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
        )
    }

    private fun acquireMulticastLock() {
        runCatching {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("vibeview-airplay").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Log.w(TAG, "Could not acquire multicast lock", it) }
    }

    private fun pickLocalAddress(): InetAddress? =
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { runCatching { it.isUp && !it.isLoopback && !it.isVirtual }.getOrDefault(false) }
            .sortedBy { nic ->
                val name = nic.name
                when {
                    name.startsWith("eth") -> 0
                    name.startsWith("wlan") -> 1
                    else -> 2
                }
            }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }

    companion object {
        private const val TAG = "AirPlayService"
        private const val CHANNEL_ID = "receiver"
        const val CHANNEL_ID_SESSION = "session"
        private const val NOTIFICATION_ID = 1
        private const val ADDRESS_CHECK_DELAY_MS = 1_500L

        fun start(context: Context) {
            context.startForegroundService(Intent(context, AirPlayService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AirPlayService::class.java))
        }

        fun restart(context: Context) {
            stop(context)
            start(context)
        }
    }
}
