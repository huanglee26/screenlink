package com.makitian.screenlink

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.update
import org.json.JSONObject

class ShareService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val notices by lazy { getSystemService(NotificationManager::class.java) }
    private var projection: MediaProjection? = null
    private var signal: Signal? = null
    private var watchingNetwork = false
    private var streamer: Streamer? = null
    private val leaving = HashMap<String, Runnable>()
    private val players = HashMap<String, Int>()
    private val lazyPads = lazy { Pads(this, ::padsLost) }
    private val pads by lazyPads
    private var mobile = false
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
            val now = isMobile(c)
            main.post { if (watchingNetwork && now != mobile) { mobile = now; applyQuality() } }
        }
    }
    // Wi-Fi power saving holds packets back in bursts, which shows up as delay.
    @Suppress("DEPRECATION")
    private val wifi by lazy {
        val mode = if (Build.VERSION.SDK_INT >= 34) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        getSystemService(WifiManager::class.java).createWifiLock(mode, "ScreenLink").apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(ID)
        when (intent?.action) {
            START -> if (projection == null) start(intent)
            APPROVE -> if (id != null) approve(id)
            DENY -> if (id != null) deny(id)
            PLAY -> if (id != null) play(id)
            UNPLAY -> if (id != null) unplay(id)
            QUALITY -> applyQuality()
            STOP -> finish("")
        }
        if (projection == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        notices.createNotificationChannel(NotificationChannel(SHARING, "Sharing", NotificationManager.IMPORTANCE_LOW))
        notices.createNotificationChannel(NotificationChannel(REQUESTS, "People asking to join", NotificationManager.IMPORTANCE_HIGH))
        val sound = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (sound && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try {
            ServiceCompat.startForeground(this, 1, sharingNotice(), type)
            val data = checkNotNull(IntentCompat.getParcelableExtra(intent, DATA, Intent::class.java))
            val mp = checkNotNull(
                getSystemService(MediaProjectionManager::class.java).getMediaProjection(intent.getIntExtra(RESULT, Activity.RESULT_CANCELED), data),
            )
            projection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() = finish("")
                override fun onCapturedContentResize(width: Int, height: Int) { streamer?.screen?.contentResized(width, height) }
            }, main)
            val settings = Settings(this)
            Share.state.value = UiState(running = true, sound = sound)
            val link = Signal(settings.server, settings.key, ::onMessage, { on -> Share.state.update { it.copy(online = on) } }, ::finish)
            signal = link
            val connectivity = getSystemService(ConnectivityManager::class.java)
            mobile = connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.let(::isMobile) ?: false
            streamer = Streamer(
                this, mp, sound, settings.qualityFor(mobile), link,
                onStatus = { viewer, status -> edit(viewer) { it.copy(status = status) } },
                playerOf = { players[it] ?: 0 },
                onWantsToPlay = ::wantsToPlay,
                onPad = { player, report -> pads.report(player, report) },
            )
            applyQuality()
            connectivity.registerDefaultNetworkCallback(network)
            watchingNetwork = true
            link.connect()
            wifi.acquire()
        } catch (e: Exception) {
            android.util.Log.e("ScreenLink", "Could not start", e)
            finish("Could not start sharing: ${e.message}")
        }
    }

    private fun onMessage(m: JSONObject) {
        val id = m.optString("id")
        when (m.getString("t")) {
            "room" -> {
                val code = m.getString("code")
                signal?.code = code
                streamer?.iceServers = Streamer.parseIce(m.getJSONArray("iceServers"))
                Share.state.update { it.copy(code = code, link = "${Settings(this).server}/#$code") }
            }
            "join" -> {
                leaving.remove(id)?.let(main::removeCallbacks)
                val approved = m.getBoolean("approved")
                val known = Share.state.value.viewers.firstOrNull { it.id == id }
                val viewer = Viewer(id, m.getString("name"), approved, if (approved) known?.status ?: "Connecting…" else "Wants to watch", players[id] ?: 0)
                Share.state.update { s -> s.copy(viewers = s.viewers.filter { it.id != id } + viewer) }
                if (approved) streamer?.add(id, m.optBoolean("fresh", true)) else notices.notify(id, 2, requestNotice(viewer))
            }
            "ready" -> streamer?.add(id, true)
            "answer", "ice" -> streamer?.handle(id, m)
            "left" -> if (m.optBoolean("final")) drop(id) else {
                // Their connection to the server dropped; the video may still be running, so wait before giving up.
                val later = Runnable { drop(id) }
                leaving.put(id, later)?.let(main::removeCallbacks)
                main.postDelayed(later, 60_000)
            }
        }
    }

    private fun isMobile(c: NetworkCapabilities) =
        c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)

    private fun applyQuality() {
        val settings = Settings(this)
        val q = settings.qualityFor(mobile)
        streamer?.setQuality(q)
        Share.state.update { it.copy(savingData = q != settings.quality) }
    }

    private fun wantsToPlay(id: String, wants: Boolean) {
        val viewer = Share.state.value.viewers.firstOrNull { it.id == id && it.approved } ?: return
        if (!wants) return unplay(id)
        if (viewer.player > 0 || viewer.asking) return
        edit(id) { it.copy(asking = true) }
        notices.notify(id, 3, playNotice(viewer))
    }

    private fun play(id: String) {
        notices.cancel(id, 3)
        if (players[id] != null || Share.state.value.viewers.none { it.id == id && it.approved }) return
        val slot = (2..4).firstOrNull { it !in players.values } ?: return
        players[id] = slot
        Share.state.update { it.copy(error = "") }
        pads.open(slot) { problem ->
            if (problem != null) {
                players.remove(id)
                Share.state.update { it.copy(error = "Couldn't create a controller. $problem") }
            } else if (players[id] == slot) showPlayer(id, slot)
            else pads.close(slot)
        }
    }

    private fun unplay(id: String) {
        notices.cancel(id, 3)
        players.remove(id)?.let { pads.close(it) }
        showPlayer(id, 0)
    }

    private fun showPlayer(id: String, player: Int) {
        edit(id) { it.copy(player = player, asking = false) }
        streamer?.playerChanged(id)
    }

    private fun padsLost() {
        if (players.isEmpty()) return
        players.keys.toList().forEach { unplay(it) }
        Share.state.update { it.copy(error = "Shizuku stopped, so the controllers were removed. Start it again to keep playing.") }
    }

    private fun approve(id: String) {
        notices.cancel(id, 2)
        if (Share.state.value.viewers.none { it.id == id && !it.approved }) return
        signal?.send("approve", id)
        edit(id) { it.copy(approved = true, status = "Connecting…") }
    }

    private fun deny(id: String) {
        signal?.send("deny", id)
        drop(id)
    }

    private fun drop(id: String) {
        leaving.remove(id)?.let(main::removeCallbacks)
        notices.cancel(id, 2)
        notices.cancel(id, 3)
        players.remove(id)?.let { pads.close(it) }
        streamer?.remove(id)
        Share.state.update { s -> s.copy(viewers = s.viewers.filter { it.id != id }) }
    }

    private fun edit(id: String, change: (Viewer) -> Viewer) =
        Share.state.update { s -> s.copy(viewers = s.viewers.map { if (it.id == id) change(it) else it }) }

    private fun finish(error: String) {
        val mp = projection
        projection = null
        if (wifi.isHeld) wifi.release()
        main.removeCallbacksAndMessages(null)
        Share.state.value.viewers.forEach { notices.cancel(it.id, 2); notices.cancel(it.id, 3) }
        if (watchingNetwork) getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        watchingNetwork = false
        players.clear()
        if (lazyPads.isInitialized()) pads.shutdown()
        signal?.close()
        signal = null
        streamer?.close()
        streamer = null
        mp?.stop()
        if (Share.state.value.running || error.isNotEmpty()) Share.state.value = UiState(error = error)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (projection != null) finish("")
        super.onDestroy()
    }

    private fun sharingNotice(): Notification = NotificationCompat.Builder(this, SHARING)
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle("Your screen is being shared")
        .setContentText("People you allow can see everything on it.")
        .setOngoing(true)
        .setContentIntent(openApp())
        .addAction(0, "Stop", action(STOP, ""))
        .build()

    private fun requestNotice(v: Viewer): Notification = NotificationCompat.Builder(this, REQUESTS)
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle("${v.name} wants to watch")
        .setContentText("They will see everything on your screen.")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setCategory(NotificationCompat.CATEGORY_CALL)
        .setContentIntent(openApp())
        .addAction(NotificationCompat.Action.Builder(0, "Allow", action(APPROVE, v.id)).setAuthenticationRequired(true).build())
        .addAction(0, "Deny", action(DENY, v.id))
        .build()

    // Opens the app instead of offering a button, because Shizuku may need to ask first.
    private fun playNotice(v: Viewer): Notification = NotificationCompat.Builder(this, REQUESTS)
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle("${v.name} wants to play")
        .setContentText("Tap to open ScreenLink and give them a controller.")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(openApp())
        .build()

    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun action(name: String, id: String) = PendingIntent.getService(
        this, (name + id).hashCode(), intent(this, name, id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        const val START = "start"
        const val STOP = "stop"
        const val APPROVE = "approve"
        const val DENY = "deny"
        const val QUALITY = "quality"
        const val PLAY = "play"
        const val UNPLAY = "unplay"
        const val ID = "id"
        const val RESULT = "result"
        const val DATA = "data"
        private const val SHARING = "sharing"
        private const val REQUESTS = "requests"

        fun intent(context: Context, name: String, id: String? = null): Intent =
            Intent(context, ShareService::class.java).setAction(name).putExtra(ID, id)
    }
}
