package com.tvsdash.app.update

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Drop-in, non-blocking update prompt. On first composition it quietly asks
 * GitHub whether there's a newer release; if there is, it shows the changelog
 * and a one-tap Update that downloads the APK and opens the system installer.
 * No newer release, no network, or "Later" → it renders nothing.
 *
 * Fully silent install isn't possible on a non-rooted phone, so this is the
 * honest UX: check → show changelog → one-tap install (the installer still
 * asks, and the rider needs "install unknown apps" allowed for the app once).
 */
@Composable
fun UpdateGate() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var update by remember { mutableStateOf<UpdateChecker.Update?>(null) }
    var dismissed by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var percent by remember { mutableStateOf(0) }
    var failed by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { update = UpdateChecker.fetchLatest() }

    val u = update ?: return
    if (dismissed) return

    AlertDialog(
        onDismissRequest = { if (!downloading) dismissed = true },
        title = { Text("Update available · ${u.tag}") },
        text = {
            Column {
                when {
                    downloading -> Text("Downloading update…  $percent%")
                    failed -> Text("Download failed — check your connection and try again.")
                    else -> {
                        Text("What's new", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            u.notes,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 280.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !downloading,
                onClick = {
                    failed = false
                    downloading = true
                    scope.launch {
                        val apk = UpdateInstaller.download(context, u) { percent = (it * 100).toInt() }
                        downloading = false
                        if (apk != null) {
                            dismissed = true
                            UpdateInstaller.install(context, apk)
                        } else {
                            failed = true
                        }
                    }
                },
            ) { Text(if (failed) "Retry" else "Update") }
        },
        dismissButton = {
            TextButton(enabled = !downloading, onClick = { dismissed = true }) { Text("Later") }
        },
    )
}
