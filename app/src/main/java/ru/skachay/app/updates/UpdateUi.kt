@file:Suppress("ktlint:standard:function-naming")

package ru.skachay.app.updates

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.skachay.app.diagnostics.formatBytes

@Composable
internal fun UpdateBanner() {
    val context = LocalContext.current
    val preferences = remember { context.getSharedPreferences("updates", Context.MODE_PRIVATE) }
    var release by remember { mutableStateOf(ReleaseStore.available(context)) }
    val download by UpdateDownloads.state.collectAsState()
    var installerUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> release = ReleaseStore.available(context) }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val allowInstall =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val uri = installerUri
            if (uri != null && context.packageManager.canRequestPackageInstalls()) {
                openInstaller(context, uri)
            } else {
                message(context, "Чтобы установить обновление, разрешите установку для «Скачай»")
            }
        }
    LaunchedEffect(download) {
        when (val state = download) {
            is UpdateDownloadState.Ready -> {
                UpdateDownloads.consume(state)
                installerUri = state.uri
                if (context.packageManager.canRequestPackageInstalls()) {
                    openInstaller(context, state.uri)
                } else {
                    try {
                        allowInstall.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()))
                    } catch (_: ActivityNotFoundException) {
                        message(context, "Откройте настройки телефона и разрешите установку для «Скачай»")
                    }
                }
            }

            is UpdateDownloadState.Failed -> {
                UpdateDownloads.consume(state)
                message(context, state.message)
            }

            else -> {}
        }
    }
    release?.let { update ->
        val downloading = download as? UpdateDownloadState.Downloading
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Доступно обновление", style = MaterialTheme.typography.titleLarge)
                Text(
                    listOfNotNull("Версия ${update.tag.removePrefix("v")}", update.sizeBytes?.let(::formatBytes)).joinToString(" · "),
                )
                if (update.notes.isNotEmpty()) {
                    // Folded by default so the link field stays on screen, also on small phones and with large text.
                    var showNotes by rememberSaveable(update.tag) { mutableStateOf(false) }
                    TextButton(
                        onClick = { showNotes = !showNotes },
                        modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(vertical = 8.dp),
                    ) {
                        Text(if (showNotes) "Скрыть список изменений" else "Что нового")
                    }
                    if (showNotes) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            update.notes.forEach { note ->
                                Text(
                                    "• $note",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                // Checked when the banner appears: an update of ~50–100 MB is worth a warning on paid traffic.
                val metered =
                    remember(update.tag) {
                        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true
                    }
                if (metered && downloading == null) {
                    Text(
                        "Сейчас мобильный интернет — лучше обновиться по Wi-Fi.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (downloading != null) {
                    val percent = downloading.percent
                    if (percent == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                    Text(
                        updateProgressText(downloading),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(
                    enabled = downloading == null,
                    onClick = { UpdateDownloads.start(context, update) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Text(if (downloading != null) "Скачиваю обновление…" else "Обновить")
                }
            }
        }
    }
}

private fun updateProgressText(state: UpdateDownloadState.Downloading): String {
    val total = state.totalBytes ?: return "Подключаюсь…"
    return "${state.percent ?: 0}% · ${formatBytes(state.receivedBytes)} из ${formatBytes(total)} · можно выйти с экрана"
}

/** State of the manual «Проверить обновления» row: whether a check is running, and how to start one. */
internal class UpdateCheck(
    val checking: Boolean,
    val start: () -> Unit,
)

@Composable
internal fun rememberUpdateCheck(): UpdateCheck {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    return UpdateCheck(checking) {
        if (!checking) {
            scope.launch {
                checking = true
                try {
                    val result = withContext(Dispatchers.IO) { ReleaseStore.check(context.applicationContext) }
                    message(
                        context,
                        when (result) {
                            is ReleaseCheck.Found -> "Доступно обновление. Откройте главный экран"
                            ReleaseCheck.UpToDate -> "У вас последняя версия"
                            ReleaseCheck.Unavailable -> "Не удалось проверить обновления. Попробуйте позже"
                        },
                    )
                } finally {
                    checking = false
                }
            }
        }
    }
}

private fun openInstaller(
    context: Context,
    uri: Uri,
) {
    try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        )
    } catch (_: ActivityNotFoundException) {
        message(context, "Не удалось открыть установщик. Попробуйте ещё раз")
    } catch (_: SecurityException) {
        message(context, "Не удалось открыть установщик. Проверьте разрешения телефона")
    }
}

private fun message(
    context: Context,
    value: String,
) = Toast.makeText(context, value, Toast.LENGTH_LONG).show()
