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
import dev.sysmoon.ferry.Logs
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.sysmoon.ferry.net.NsdAdvertiser
import dev.sysmoon.ferry.server.ConfigServer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the config server, MQTT bridge and playlist refresh alive while the TV is on,
 * even when Ferry isn't the foreground app — that's what makes HA control work.
 */
class FerryService : Service() {
    private lateinit var server: ConfigServer
    private lateinit var nsd: NsdAdvertiser
    private var refreshJob: Job? = null
    private var syncJob: Job? = null
    private var harbourJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        startInForeground()
        val g = graph
        server = ConfigServer(g)
        nsd = NsdAdvertiser(this)
        // Off the main thread: starting the web server and reading settings here used to hold up
        // Ferry's first screen by a couple of seconds.
        g.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            g.settings.claimDevice() // before anything reads the device identity
            runCatching { server.start(PORT) }.onFailure { Logs.w(TAG, "Config server failed to start", it) }
            g.settings.pin() // make sure a pairing PIN exists before anyone opens Settings
            g.mqtt.start()
            nsd.register(g.settings.deviceName(), PORT, g.settings.deviceId())
        }
        refreshJob = g.scope.launch {
            delay(20_000) // a due refresh (thousands of channels) shouldn't compete with start-up
            var heldSince = 0L
            while (isActive) {
                // Reloading 10k channels and several guides is minutes of CPU and I/O: not while
                // someone is watching. Wait for playback to stop, for at most two hours.
                val playing = g.player.state.value.state == dev.sysmoon.ferry.player.PlaybackState.PLAYING
                if (playing && (heldSince == 0L || System.currentTimeMillis() - heldSince < 2 * 3_600_000L)) {
                    if (heldSince == 0L) heldSince = System.currentTimeMillis()
                    delay(5 * 60_000L)
                    continue
                }
                heldSince = 0L
                runCatching { g.repository.refreshDue() }.onFailure { Logs.w(TAG, "refresh loop", it) }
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

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, FerryService::class.java))
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Boot, and after an update (the old process is killed and some TVs don't restart it),
        // so Home Assistant control and the web page come back on their own.
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            FerryService.start(context)
        }
    }
}
