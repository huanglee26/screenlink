package com.makitian.screenlink

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.update
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {
    private val settings by lazy { Settings(this) }

    private val askScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == Activity.RESULT_OK && data != null) {
            startForegroundService(
                ShareService.intent(this, ShareService.START).putExtra(ShareService.RESULT, r.resultCode).putExtra(ShareService.DATA, data),
            )
        }
    }

    // Sharing still works if these are refused, just without sound or pop-up requests.
    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        askScreen.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }

    private var playAfterPermission: String? = null
    private val shizukuAnswer = Shizuku.OnRequestPermissionResultListener { _, _ ->
        val id = playAfterPermission
        playAfterPermission = null
        if (id != null) {
            if (Pads.allowed()) tell(ShareService.PLAY, id) else say("Controllers need the Shizuku permission.")
        }
    }

    private fun say(problem: String) { Share.state.update { it.copy(error = problem) } }

    private fun letPlay(id: String) {
        if (!Pads.running()) {
            say("Controllers need Shizuku. Open it, start it, then come back and tap Let play again.")
            val open = packageManager.getLaunchIntentForPackage(SHIZUKU)
                ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$SHIZUKU"))
            try { startActivity(open) } catch (_: ActivityNotFoundException) {}
        } else if (Pads.allowed()) {
            tell(ShareService.PLAY, id)
        } else {
            playAfterPermission = id
            try { Shizuku.requestPermission(1) } catch (e: Exception) { say("Shizuku refused: ${e.message}") }
        }
    }

    override fun onResume() {
        super.onResume()
        Updater.check(asked = false)
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuAnswer)
        super.onDestroy()
    }

    private fun startSharing() {
        Share.state.update { it.copy(error = "") }
        askPermissions.launch(
            buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }.toTypedArray(),
        )
    }

    private fun tell(action: String, id: String? = null) { startService(ShareService.intent(this, action, id)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Shizuku.addRequestPermissionResultListener(shizukuAnswer)
        setContent {
            MaterialTheme(
                darkColorScheme(
                    primary = Color(0xFFFFC24B), onPrimary = Color(0xFF1B1300), secondaryContainer = Color(0xFF4A3A12),
                    background = Color(0xFF0D1117), surface = Color(0xFF0D1117), surfaceContainerHighest = Color(0xFF171D26),
                ),
            ) {
                val s by Share.state.collectAsState()
                val scroll = rememberScrollState()
                val update by Updater.state.collectAsState()
                // The offer appears at the top, but "Check for updates" is at the bottom.
                LaunchedEffect(update.found) { if (update.found != null) scroll.animateScrollTo(0) }
                Scaffold { inner ->
                    Column(
                        Modifier.fillMaxSize().verticalScroll(scroll).padding(inner).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text("ScreenLink", style = MaterialTheme.typography.headlineMedium)
                        UpdateCard(s.running)
                        if (s.error.isNotEmpty()) Text(s.error, color = MaterialTheme.colorScheme.error)
                        if (s.running) Sharing(s) else Ready()
                        QualityPicker(s)
                        Version()
                    }
                }
            }
        }
    }

    private fun installUpdate() {
        if (packageManager.canRequestPackageInstalls()) return Updater.install(this)
        Updater.state.update { it.copy(message = "Allow ScreenLink to install apps, then come back and tap Update again.") }
        startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
    }

    @Composable
    private fun UpdateCard(running: Boolean) {
        val u by Updater.state.collectAsState()
        val found = u.found ?: return
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Update available: 0.1.${found.version}", style = MaterialTheme.typography.titleMedium)
                if (found.notes.isNotBlank()) Text(found.notes, style = MaterialTheme.typography.bodySmall)
                if (u.message.isNotEmpty()) Text(u.message)
                // Updating restarts the app, which would cut everyone off.
                Button(::installUpdate, enabled = !u.busy && !running) { Text(if (running) "Stop sharing to update" else "Update") }
            }
        }
    }

    @Composable
    private fun Version() {
        val u by Updater.state.collectAsState()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Version ${BuildConfig.VERSION_NAME}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton({ Updater.check(asked = true) }, enabled = !u.busy) { Text("Check for updates") }
        }
        if (u.found == null && u.message.isNotEmpty()) Text(u.message, style = MaterialTheme.typography.bodySmall)
    }

    @Composable
    private fun Ready() {
        var server by remember { mutableStateOf(settings.server) }
        var key by remember { mutableStateOf(settings.key) }
        val complete = Settings.tidy(server).isNotEmpty() && key.trim().length >= 12
        var open by remember { mutableStateOf(!complete) }
        Text("Share this phone's screen with someone far away. They open a link in their browser, and you choose who gets in.")
        if (open) Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Server settings", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(server, { server = it }, Modifier.fillMaxWidth(), label = { Text("Server address") }, singleLine = true)
                OutlinedTextField(
                    key, { key = it }, Modifier.fillMaxWidth(), label = { Text("Host key") }, singleLine = true,
                    supportingText = { Text("The same HOST_KEY you saved in GitHub, 12 characters or more") },
                    visualTransformation = PasswordVisualTransformation(),
                )
            }
        } else TextButton({ open = true }) { Text("Server settings") }
        Button({
            settings.server = server
            settings.key = key
            startSharing()
        }, Modifier.fillMaxWidth(), enabled = complete) { Text("Start sharing") }
        Text(
            "Anyone you allow sees everything on the screen, including messages that pop up. Netflix and similar apps show as black.",
            style = MaterialTheme.typography.bodySmall,
        )
    }

    @Composable
    private fun Sharing(s: UiState) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (s.code.isEmpty()) Text("Connecting to the server…") else {
                    Text("Code", style = MaterialTheme.typography.labelLarge)
                    Text(s.code.chunked(4).joinToString(" "), style = MaterialTheme.typography.displaySmall, fontFamily = FontFamily.Monospace)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button({
                            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, s.link)
                            startActivity(Intent.createChooser(send, "Send the link"))
                        }) { Text("Send link") }
                        OutlinedButton({
                            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("ScreenLink", s.link))
                        }) { Text("Copy") }
                    }
                    if (!s.online) Text("Server connection lost, reconnecting… People already watching aren't affected.")
                }
                if (!s.sound) Text("Sharing without sound. To include it, allow the microphone permission. Your voice is never sent.")
            }
        }
        if (s.viewers.isEmpty()) Text("Nobody is watching yet.")
        s.viewers.forEach { v ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(v.name + if (v.player > 0) " · Player ${v.player}" else "", style = MaterialTheme.typography.titleMedium)
                    Text(v.status, style = MaterialTheme.typography.bodySmall)
                    if (v.asking) Text("Wants to play. A controller can also move around your phone's menus, so only let people you trust.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!v.approved) Button({ tell(ShareService.APPROVE, v.id) }) { Text("Allow") }
                        else if (v.player > 0) OutlinedButton({ tell(ShareService.UNPLAY, v.id) }) { Text("Take controller") }
                        else Button({ letPlay(v.id) }) { Text("Let play") }
                        OutlinedButton({ tell(ShareService.DENY, v.id) }) { Text(if (v.approved) "Remove" else "Deny") }
                    }
                }
            }
        }
        Button({ tell(ShareService.STOP) }, Modifier.fillMaxWidth()) { Text("Stop sharing") }
    }

    @Composable
    private fun QualityPicker(s: UiState) {
        var picked by remember { mutableStateOf(settings.quality) }
        Column {
            Text("Quality", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Quality.entries.forEach { q ->
                    FilterChip(picked == q, {
                        picked = q
                        settings.quality = q
                        if (s.running) tell(ShareService.QUALITY)
                    }, { Text(q.label) })
                }
            }
            Text(if (s.savingData) "You're on mobile data, so Saver is being used for now." else picked.hint, style = MaterialTheme.typography.bodySmall)
            var saver by remember { mutableStateOf(settings.saveMobileData) }
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Use Saver on mobile data", Modifier.weight(1f))
                Switch(saver, {
                    saver = it
                    settings.saveMobileData = it
                    if (s.running) tell(ShareService.QUALITY)
                })
            }
        }
    }

    private companion object { const val SHIZUKU = "moe.shizuku.privileged.api" }
}
