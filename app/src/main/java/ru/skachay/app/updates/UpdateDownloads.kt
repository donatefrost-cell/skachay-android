package ru.skachay.app.updates

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

internal sealed interface UpdateDownloadState {
    data object Idle : UpdateDownloadState

    data class Downloading(
        val receivedBytes: Long,
        val totalBytes: Long?,
    ) : UpdateDownloadState {
        val percent: Int? get() = totalBytes?.takeIf { it > 0 }?.let { (receivedBytes * 100 / it).toInt().coerceIn(0, 100) }
    }

    data class Ready(
        val uri: Uri,
    ) : UpdateDownloadState

    data class Failed(
        val message: String,
    ) : UpdateDownloadState
}

/**
 * Runs the update download in the application's scope: leaving the screen, rotating the phone or closing the banner
 * no longer cancels it halfway.
 */
internal object UpdateDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val state: StateFlow<UpdateDownloadState> = mutableState.asStateFlow()
    private var job: Job? = null

    @Synchronized
    fun start(
        context: Context,
        release: ReleaseInfo,
    ) {
        if (job?.isActive == true) return
        val appContext = context.applicationContext
        mutableState.value = UpdateDownloadState.Downloading(0, null)
        job =
            scope.launch {
                val progress = ProgressThrottle { received, total -> mutableState.value = UpdateDownloadState.Downloading(received, total) }
                mutableState.value =
                    try {
                        UpdateDownloadState.Ready(UpdateDownloader(appContext).download(release, progress::report))
                    } catch (_: InvalidUpdateException) {
                        UpdateDownloadState.Failed("Обновление не подошло к установленной версии. Проверьте подпись приложения")
                    } catch (_: IOException) {
                        UpdateDownloadState.Failed("Не удалось скачать обновление. Проверьте интернет и попробуйте снова")
                    }
            }
    }

    /** Called once the installer was opened or the error was shown. */
    fun consume(shown: UpdateDownloadState) {
        mutableState.compareAndSet(shown, UpdateDownloadState.Idle)
    }
}

/** Passes on progress at most a few times a second, plus the first and the final update. */
internal class ProgressThrottle(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val intervalMillis: Long = 250,
    private val publish: (Long, Long?) -> Unit,
) {
    private var lastTime: Long? = null

    @Synchronized
    fun report(
        received: Long,
        total: Long?,
    ) {
        val now = clock()
        val previous = lastTime
        val done = total != null && received >= total
        if (previous == null || done || now - previous >= intervalMillis) {
            lastTime = now
            publish(received, total)
        }
    }
}
