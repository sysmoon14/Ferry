package dev.sysmoon.ferry

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.sysmoon.ferry.net.NsdAdvertiser
import dev.sysmoon.ferry.server.ConfigServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the config server, MQTT bridge and playlist refresh alive while the TV is on,
 * even when Ferry isn't the foreground app — that's what makes HA control work.
 */
class FerryService : Service() {
    private lateinit var server: ConfigServer
    private lateinit var nsd: NsdAdvertiser
    private var startJob: Job? = null
    private var refreshJob: Job? = null
    private var syncJob: Job? = null
    private var harbourJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        startInForeground()
        val g = graph
        server = ConfigServer(g)
        nsd = NsdAdvertiser(this)
        startJob = g.scope.launch(Dispatchers.IO) {
            g.settings.claimDevice() // before anything reads the device identity
            g.settings.pin() // make sure a pairing PIN exists before anyone opens Settings
            // The web server and MQTT are half of Ferry's code and take seconds to load on a TV.
            // Behind the first screen they made it wait, so they start once it has been drawn.
            if (forScreen) {
                withTimeoutOrNull(FIRST_FRAME_MAX_MS) { firstFrame.await() }
                delay(SETTLE_MS)
            }
            startedUp.complete(Unit)
            runCatching { server.start(PORT) }.onFailure { Logs.w(TAG, "Config server failed to start", it) }
            g.mqtt.start()
            nsd.register(g.settings.deviceName(), PORT, g.settings.deviceId())
        }
        refreshJob = g.scope.launch {
            delay(20_000) // a due refresh (thousands of channels) shouldn't compete with start-up
            while (isActive) {
                // Waits for playback to stop: see GuideWork.
                runCatching { g.guideWork.later(GuideWork.due(g.db.sources().all(), System.currentTimeMillis())) }
                    .onFailure { Logs.w(TAG, "refresh loop", it) }
                delay(30 * 60_000L)
            }
        }
        // Ferry shows its own reminders while it is on screen. Over anything else, Harbour does.
        harbourJob = g.scope.launch {
            g.reminders.fired.collect {
                if (!g.uiVisible.value) sendBroadcast(Intent(HARBOUR_REMINDER).setPackage(HARBOUR))
            }
        }
        syncJob = g.scope.launch {
            delay(60_000) // let start-up and the first tune finish
            while (isActive) {
                runCatching { g.sync.syncNow() }.onFailure { Logs.w(TAG, "sync loop", it) }
                delay(15 * 60_000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        startJob?.cancel()
        refreshJob?.cancel()
        syncJob?.cancel()
        harbourJob?.cancel()
        graph.mqtt.stop()
        nsd.unregister()
        server.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.service_channel), NotificationManager.IMPORTANCE_MIN)
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.service_running))
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    companion object {
        const val PORT = 8765
        private const val CHANNEL = "service"
        private const val NOTIFICATION_ID = 1
        private const val TAG = "FerryService"
        /** The home screen app. It is told only that something is due, and asks what with its own pairing. */
        private const val HARBOUR = "dev.sysmoon.harbour"
        private const val HARBOUR_REMINDER = "dev.sysmoon.harbour.REMINDER"

        private const val FIRST_FRAME_MAX_MS = 12_000L
        private const val SETTLE_MS = 3_000L
        private val firstFrame = CompletableDeferred<Unit>()
        private val startedUp = CompletableDeferred<Unit>()
        @Volatile private var forScreen = false

        /** Ferry's first frame is on screen: what was held back for it starts about three seconds from now. */
        fun screenReady() { firstFrame.complete(Unit) }

        /** Returns once work that isn't the first screen may begin; at once when that was long ago. */
        suspend fun awaitStartUp() { withTimeoutOrNull(FIRST_FRAME_MAX_MS + SETTLE_MS) { startedUp.await() } }

        /** [screen]: Ferry's own screen is opening, and comes first. */
        fun start(context: Context, screen: Boolean = true) {
            forScreen = screen
            val service = Intent(context, FerryService::class.java)
            // A foreground start has ten seconds to say so or Android closes the app, and on a slow
            // TV the first screen can take all of them. From the screen itself a plain start will
            // do, with no such limit. From Android 12 the other is the one that's sure to be allowed.
            if (screen && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                try {
                    context.startService(service)
                    return
                } catch (e: IllegalStateException) {
                    Logs.i(TAG, "Opened behind something else") // the TV may be asleep
                }
            }
            ContextCompat.startForegroundService(context, service)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Boot, and after an update (the old process is killed and some TVs don't restart it),
        // so Home Assistant control and the web page come back on their own.
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            FerryService.start(context, screen = false)
        }
    }
}
