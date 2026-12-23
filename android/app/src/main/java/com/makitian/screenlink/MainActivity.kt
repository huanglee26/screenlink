package com.makitian.screenlink

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.media.projection.MediaProjectionManager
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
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
        setContent {
            MaterialTheme(
                darkColorScheme(
                    primary = Color(0xFFFFC24B), onPrimary = Color(0xFF1B1300), secondaryContainer = Color(0xFF4A3A12),
                    background = Color(0xFF0D1117), surface = Color(0xFF0D1117), surfaceContainerHighest = Color(0xFF171D26),
                ),
            ) {
                val s by Share.state.collectAsState()
                Scaffold { inner ->
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(inner).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text("ScreenLink", style = MaterialTheme.typography.headlineMedium)
                        if (s.error.isNotEmpty()) Text(s.error, color = MaterialTheme.colorScheme.error)
                        if (s.running) Sharing(s) else Ready()
                        QualityPicker(s.running)
                    }
                }
            }
        }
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
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(v.name, style = MaterialTheme.typography.titleMedium)
                        Text(v.status, style = MaterialTheme.typography.bodySmall)
                    }
                    if (!v.approved) Button({ tell(ShareService.APPROVE, v.id) }) { Text("Allow") }
                    OutlinedButton({ tell(ShareService.DENY, v.id) }) { Text(if (v.approved) "Remove" else "Deny") }
                }
            }
        }
        Button({ tell(ShareService.STOP) }, Modifier.fillMaxWidth()) { Text("Stop sharing") }
    }

    @Composable
    private fun QualityPicker(running: Boolean) {
        var picked by remember { mutableStateOf(settings.quality) }
        Column {
            Text("Quality", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Quality.entries.forEach { q ->
                    FilterChip(picked == q, {
                        picked = q
                        settings.quality = q
                        if (running) tell(ShareService.QUALITY)
                    }, { Text(q.label) })
                }
            }
            Text(picked.hint, style = MaterialTheme.typography.bodySmall)
        }
    }
}
