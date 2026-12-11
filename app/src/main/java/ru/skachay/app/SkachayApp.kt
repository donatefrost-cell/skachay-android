package ru.skachay.app

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.StrictMode
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import coil3.ImageLoader
import coil3.SingletonImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import ru.skachay.app.choice.createThumbnailImageLoader
import ru.skachay.app.diagnostics.DiagnosticsStore
import ru.skachay.app.download.YtDlpRuntime
import ru.skachay.app.queue.DownloadQueueDatabase
import ru.skachay.app.recipes.RecipeStore
import ru.skachay.app.recipes.RecipeWorker
import ru.skachay.app.updates.UpdateDownloader
import ru.skachay.app.updates.UpdateWorker
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val STALE_PARTIAL_DOWNLOAD_MS = 3 * 24 * 60 * 60 * 1000L
private val JOB_FOLDER_NAME = Regex(DownloadService.JOB_DIRECTORY_PREFIX + "\\d+-[0-9a-f]{12}")

class SkachayApp :
    Application(),
    SingletonImageLoader.Factory {
    private val maintenance = Executors.newSingleThreadScheduledExecutor()

    override fun newImageLoader(context: Context): ImageLoader = createThumbnailImageLoader(context)

    override fun onCreate() {
        super.onCreate()
        val processStartedAt = System.currentTimeMillis()
        enableDebugStrictMode()
        installUncaughtExceptionLogger()
        DiagnosticsStore.markInterrupted(this)
        RecipeStore.load(this)
        maintenance.execute {
            runCatching {
                runBlocking(Dispatchers.IO) {
                    DownloadQueueDatabase.get(this@SkachayApp).queue().markInterrupted(processStartedAt, System.currentTimeMillis())
                }
            }.onFailure { Log.w("Skachay", "Не удалось восстановить очередь после перезапуска: ${it.javaClass.simpleName}") }
        }
        maintenance.execute {
            runCatching { cleanUpStalePartialDownloads() }
                .onFailure { Log.w("Skachay", "Не удалось очистить старые части загрузок: ${it.javaClass.simpleName}") }
            runCatching { UpdateDownloader.removeStale(this) }
                .onFailure { Log.w("Skachay", "Не удалось удалить старый файл обновления: ${it.javaClass.simpleName}") }
        }
        val recipes =
            PeriodicWorkRequest
                .Builder(RecipeWorker::class.java, 1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork("recipe-update", ExistingPeriodicWorkPolicy.KEEP, recipes)
        val updates =
            PeriodicWorkRequest
                .Builder(UpdateWorker::class.java, 1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork("app-update", ExistingPeriodicWorkPolicy.KEEP, updates)
        maintenance.execute {
            try {
                YtDlpRuntime.initialize(this)
            } catch (error: Exception) {
                Log.w("Skachay", "Не удалось подготовить движок: ${error.javaClass.simpleName}")
            }
        }
        maintenance.scheduleWithFixedDelay({
            try {
                YtDlpRuntime.updateIfDue(this)
            } catch (error: Exception) {
                Log.w("Skachay", "Не удалось обновить движок: ${error.javaClass.simpleName}")
            }
        }, 1, 24 * 60L, TimeUnit.MINUTES)
    }

    /** Partial files are kept so a retry can continue; drop the ones nobody came back for. */
    private fun cleanUpStalePartialDownloads() {
        val cutoff = System.currentTimeMillis() - STALE_PARTIAL_DOWNLOAD_MS
        cacheDir
            .listFiles { file -> file.isDirectory && file.name.startsWith(DownloadService.JOB_DIRECTORY_PREFIX) }
            .orEmpty()
            .forEach { folder ->
                val legacyFolder = !JOB_FOLDER_NAME.matches(folder.name)
                val newest = folder.walkTopDown().maxOfOrNull(File::lastModified) ?: 0L
                if (legacyFolder || newest < cutoff) folder.deleteRecursively()
            }
    }

    private fun enableDebugStrictMode() {
        if (!BuildConfig.DEBUG) return
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy
                .Builder()
                .detectAll()
                .penaltyLog()
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy
                .Builder()
                .detectLeakedClosableObjects()
                .detectLeakedRegistrationObjects()
                .detectActivityLeaks()
                .detectFileUriExposure()
                .penaltyLog()
                .build(),
        )
    }

    private fun installUncaughtExceptionLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { DiagnosticsStore.recordUnhandledException(this, thread, error) }
            Log.e("Skachay", "Необработанная ошибка: ${error.javaClass.simpleName}")
            previous?.uncaughtException(thread, error)
        }
    }
}
