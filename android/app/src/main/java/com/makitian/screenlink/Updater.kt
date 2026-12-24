package com.makitian.screenlink

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class Update(val version: Int, val size: Long, val sha256: String, val notes: String)
data class UpdateState(val found: Update? = null, val busy: Boolean = false, val message: String = "")

/**
 * Looks for a newer build in this app's GitHub releases and hands it to Android's installer.
 * Android itself refuses anything not signed with the same key as the installed app.
 */
object Updater {
    val state = MutableStateFlow(UpdateState())
    // A plain file rather than GitHub's API, which limits requests per address. Phones on mobile data share addresses.
    private const val RELEASES = "https://github.com/huanglee26/screenlink/releases"
    private const val FILE = "ScreenLink.apk"
    private val http by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build() }
    @Volatile private var checkedAt = 0L

    /** [asked] is false for the quiet check when the app opens, which never shows errors. */
    fun check(asked: Boolean) {
        if (state.value.busy || (!asked && System.currentTimeMillis() - checkedAt < 3_600_000)) return
        checkedAt = System.currentTimeMillis()
        state.update { it.copy(busy = true, message = if (asked) "Checking…" else "") }
        thread {
            val result = try {
                val request = Request.Builder().url("$RELEASES/latest/download/version.json").build()
                val ask = {
                    http.newCall(request).execute().use { r ->
                        if (!r.isSuccessful) throw IOException("GitHub answered ${r.code}")
                        parse(JSONObject(r.body!!.string()))
                    }
                }
                // The connection is often not ready yet in the first seconds after opening.
                try { ask() } catch (e: IOException) { Thread.sleep(4000); ask() }
            } catch (e: Exception) {
                android.util.Log.w("ScreenLink", "Update check failed", e)
                checkedAt = 0
                state.value = UpdateState(message = if (asked) "Couldn't check for updates: ${e.message}" else "")
                return@thread
            }
            state.value = UpdateState(
                found = result.takeIf { it.version > BuildConfig.VERSION_CODE },
                message = if (asked && result.version <= BuildConfig.VERSION_CODE) "You have the latest version." else "",
            )
        }
    }

    private fun parse(j: JSONObject) =
        Update(j.getInt("version"), j.getLong("size"), j.getString("sha256"), j.optString("notes").take(300))

    fun install(context: Context) {
        val app = context.applicationContext
        val update = state.value.found ?: return
        if (state.value.busy) return
        state.update { it.copy(busy = true, message = "Downloading…") }
        thread {
            val installer = app.packageManager.packageInstaller
            var id = -1
            try {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(app.packageName)
                params.setSize(update.size)
                // Once ScreenLink has updated itself, Android can skip the extra question.
                if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    http.newCall(Request.Builder().url("$RELEASES/download/v${update.version}/$FILE").build()).execute().use { r ->
                        if (!r.isSuccessful) throw IOException("GitHub answered ${r.code}")
                        session.openWrite(FILE, 0, update.size).use { out ->
                            val buffer = ByteArray(65536)
                            var done = 0L
                            var shown = -1L
                            val hash = MessageDigest.getInstance("SHA-256")
                            r.body!!.byteStream().use { input ->
                                while (true) {
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    out.write(buffer, 0, n)
                                    hash.update(buffer, 0, n)
                                    done += n
                                    val percent = done * 100 / update.size
                                    if (percent != shown) {
                                        shown = percent
                                        state.update { it.copy(message = "Downloading… $percent%") }
                                    }
                                }
                            }
                            if (done != update.size) throw IOException("the download was cut short")
                            if (hash.digest().joinToString("") { "%02x".format(it) } != update.sha256) throw IOException("the download was damaged")
                            session.fsync(out)
                        }
                    }
                    state.update { it.copy(message = "Installing…") }
                    val answer = PendingIntent.getBroadcast(
                        app, id, Intent(app, UpdateReceiver::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
                    )
                    session.commit(answer.intentSender)
                }
            } catch (e: Exception) {
                if (id >= 0) try { installer.abandonSession(id) } catch (_: Exception) {}
                state.update { it.copy(busy = false, message = "Update failed: ${e.message}") }
            }
        }
    }
}

/** Android reports here how the installation went. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Updater.state.update { it.copy(busy = false, message = "Confirm the update when Android asks.") }
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                    ?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> Updater.state.value = UpdateState(message = "Updated.")
            else -> {
                val why = when (status) {
                    PackageInstaller.STATUS_FAILURE_ABORTED -> "Update cancelled."
                    PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                        "This update is signed differently. Uninstall ScreenLink, then install it again from GitHub."
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough free space for the update."
                    else -> "Update failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown reason"}"
                }
                Updater.state.update { it.copy(busy = false, message = why) }
            }
        }
    }
}
