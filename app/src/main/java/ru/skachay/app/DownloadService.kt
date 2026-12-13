package ru.skachay.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import ru.skachay.app.choice.PreviewStore
import ru.skachay.app.choice.SocialPreviewStore
import ru.skachay.app.choice.SocialSelection
import ru.skachay.app.diagnostics.DiagnosticStatus
import ru.skachay.app.diagnostics.DiagnosticsStore
import ru.skachay.app.diagnostics.DownloadStage
import ru.skachay.app.diagnostics.StageTimer
import ru.skachay.app.diagnostics.TransferSnapshot
import ru.skachay.app.diagnostics.TransferStats
import ru.skachay.app.diagnostics.YtDlpProgress
import ru.skachay.app.diagnostics.diagnosticError
import ru.skachay.app.diagnostics.diagnosticTechnicalSummary
import ru.skachay.app.diagnostics.formatBytes
import ru.skachay.app.diagnostics.formatDuration
import ru.skachay.app.diagnostics.formatSpeed
import ru.skachay.app.diagnostics.providerFor
import ru.skachay.app.download.AudioBitrate
import ru.skachay.app.download.AudioExport
import ru.skachay.app.download.DownloadFolderGrantRegistry
import ru.skachay.app.download.FileNameTemplate
import ru.skachay.app.download.InstagramLink
import ru.skachay.app.download.InstagramResolver
import ru.skachay.app.download.MediaDownloadClient
import ru.skachay.app.download.MediaStoreWriter
import ru.skachay.app.download.MediaType
import ru.skachay.app.download.ResolvedMedia
import ru.skachay.app.download.ResolvedMediaNetworkPolicy
import ru.skachay.app.download.SavedFileName
import ru.skachay.app.download.SocialFallbackPolicy
import ru.skachay.app.download.SourceType
import ru.skachay.app.download.TikTokLink
import ru.skachay.app.download.TikTokResolver
import ru.skachay.app.download.TikTokVideoTransfer
import ru.skachay.app.download.YouTubeDirectTransfer
import ru.skachay.app.download.YouTubeFormatSelector
import ru.skachay.app.download.YouTubePlaylistLink
import ru.skachay.app.download.YtDlpRuntime
import ru.skachay.app.network.NetworkGate
import ru.skachay.app.network.NetworkRequirement
import ru.skachay.app.network.NetworkWait
import ru.skachay.app.network.RetryAfterNetwork
import ru.skachay.app.network.UrlNetworkPolicy
import ru.skachay.app.notifications.DownloadNotificationId
import ru.skachay.app.notifications.DownloadNotificationSnapshot
import ru.skachay.app.notifications.DownloadNotificationState
import ru.skachay.app.notifications.setDownloadArtwork
import ru.skachay.app.queue.DownloadControl
import ru.skachay.app.queue.DownloadQueueDatabase
import ru.skachay.app.queue.DownloadQueueEntry
import ru.skachay.app.queue.DownloadQueueStatus
import ru.skachay.app.queue.DownloadRequestCodec
import ru.skachay.app.recipes.RecipeRegistry
import ru.skachay.app.settings.AppSettings
import ru.skachay.app.settings.Quality
import ru.skachay.app.settings.SettingsRepository
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

private class SocialPreviewUnavailable : IOException()

private class WifiOnlyRequiredException : IOException()

private class NetworkUnavailableException : IOException("No network connection")

class DownloadService : Service() {
    private val scheduler = Executors.newSingleThreadExecutor()

    @Volatile private var stoppedBySystemLimit = false
    private val thumbnailExecutor = Executors.newFixedThreadPool(2)
    private val executor = ThreadPoolExecutor(2, 4, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue())
    private val downloader = MediaDownloadClient.downloader
    private val instagram = InstagramResolver()
    private val tiktok = TikTokResolver()
    private val activeUrls = ConcurrentHashMap<String, DownloadControl>()
    private val controls = ConcurrentHashMap<Int, DownloadControl>()
    private val jobThreads = ConcurrentHashMap<Int, Thread>()
    private val queueDao by lazy { DownloadQueueDatabase.get(this).queue() }
    private val networkGate by lazy { NetworkGate(this) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val notificationCenter by lazy {
        DownloadNotificationCenter(this, notifications, ::groupSummaryNotification, GROUP_SUMMARY_ID)
    }
    private val thumbnailClient by lazy {
        UrlNetworkPolicy.publicHttpsClient(
            callTimeoutSeconds = 5,
            connectTimeoutSeconds = 5,
            readTimeoutSeconds = 5,
            writeTimeoutSeconds = 5,
            allowedRedirectHostSuffixes = setOf("ytimg.com", "ggpht.com"),
        )
    }
    private val notificationLargeIcon by lazy {
        createBitmap(108, 108).also { bitmap ->
            val canvas = Canvas(bitmap)
            canvas.drawColor(0xFF534AB7.toInt())
            AppCompatResources.getDrawable(this, R.drawable.ic_launcher_foreground)?.apply {
                setBounds(0, 0, 108, 108)
                draw(canvas)
            }
        }
    }
    private val lock = Any()
    private var running = 0
    private var latestStartId = 0

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Загрузки", NotificationManager.IMPORTANCE_LOW))
        notifications.createNotificationChannel(
            NotificationChannel(COMPLETED_CHANNEL, "Скачивание завершено", NotificationManager.IMPORTANCE_HIGH),
        )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action?.let { it in setOf(ACTION_PAUSE, ACTION_RESUME, ACTION_CANCEL, ACTION_RETRY) } == true) {
            return handleQueueAction(intent, flags, startId)
        }
        val shared = SharedUrl.firstIn(intent?.getStringExtra(EXTRA_URL))
        if (shared == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val url = shared
        val id = notificationIdFor(intent, url)
        val requestJson =
            try {
                DownloadRequestCodec.encode(intent ?: Intent().putExtra(EXTRA_URL, url))
            } catch (error: Exception) {
                Log.w("Skachay", "Не удалось сохранить параметры загрузки: ${error.javaClass.simpleName}")
                SharedUrl.firstIn(url)?.let { valid -> DownloadRequestCodec.encode(Intent().putExtra(EXTRA_URL, valid)) }
                    ?: return START_NOT_STICKY
            }
        val overrideQuality = Quality.entries.firstOrNull { it.name == intent?.getStringExtra(EXTRA_QUALITY) }
        val audioExport = AudioExport.entries.firstOrNull { it.name == intent?.getStringExtra(EXTRA_AUDIO_EXPORT) } ?: AudioExport.SOURCE
        val audioBitrate =
            AudioBitrate.entries.firstOrNull { it.kilobits == intent?.getIntExtra(EXTRA_AUDIO_BITRATE, 192) } ?: AudioBitrate.K192
        val subtitleLanguage =
            intent
                ?.getStringExtra(EXTRA_SUBTITLE_LANGUAGE)
                ?.takeIf { Regex("[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*").matches(it) }
        val subtitleAutomatic = intent?.getBooleanExtra(EXTRA_SUBTITLE_AUTOMATIC, false) ?: false
        val embedSubtitles = intent?.getBooleanExtra(EXTRA_EMBED_SUBTITLES, false) ?: false
        val embedThumbnail = intent?.getBooleanExtra(EXTRA_EMBED_THUMBNAIL, false) ?: false
        val allowPlaylist = (intent?.getBooleanExtra(EXTRA_ALLOW_PLAYLIST, false) ?: false) && YouTubePlaylistLink.isPurePlaylist(url)
        val playlistAudioOnly = allowPlaylist && (intent?.getBooleanExtra(EXTRA_PLAYLIST_AUDIO_ONLY, false) ?: false)
        val downloadFolderUri = intent?.getStringExtra(EXTRA_DOWNLOAD_FOLDER_URI)
        val overrideDownloadFolder = intent?.getBooleanExtra(EXTRA_OVERRIDE_DOWNLOAD_FOLDER, false) ?: false
        val folderGrantLeased = intent?.getBooleanExtra(EXTRA_FOLDER_GRANT_LEASED, false) ?: false
        val fileName = SavedFileName.clean(intent?.getStringExtra(EXTRA_FILE_NAME))
        if (!notificationCenter.start(id, progressNotification(null, url, id, overrideQuality, fileName))) {
            return START_NOT_STICKY
        }
        synchronized(lock) {
            running++
            latestStartId = startId
        }
        val control = DownloadControl()
        controls[id] = control
        val formatId = intent?.getStringExtra(EXTRA_FORMAT_ID)?.takeIf { Regex("[A-Za-z0-9._-]{1,80}").matches(it) }
        val videoOnly = intent?.getBooleanExtra(EXTRA_VIDEO_ONLY, false) ?: false
        val usePreview = intent?.getBooleanExtra(EXTRA_USE_PREVIEW, false) ?: false
        val socialPreviewId = intent?.getStringExtra(EXTRA_SOCIAL_PREVIEW_ID)
        val selectedItems = intent?.getIntArrayExtra(EXTRA_SELECTED_ITEMS)
        val folderLeaseAtStart =
            if (!folderGrantLeased && downloadFolderUri == null && !overrideDownloadFolder) {
                DownloadFolderGrantRegistry.acquireSelected()
            } else {
                null
            }
        scheduler.execute {
            var leasedFolderUri = if (folderGrantLeased) downloadFolderUri else folderLeaseAtStart
            try {
                val now = System.currentTimeMillis()
                runBlocking(Dispatchers.IO) {
                    val old = queueDao.get(id)
                    queueDao.upsert(
                        old?.copy(
                            url = url,
                            requestJson = requestJson,
                            status =
                                when {
                                    control.isCancelled() -> DownloadQueueStatus.CANCELLED
                                    control.isPaused() -> DownloadQueueStatus.PAUSED
                                    else -> DownloadQueueStatus.QUEUED
                                },
                            updatedAt = now,
                            percent = null,
                            bytesReceived = 0,
                            totalBytes = null,
                            speedBytesPerSecond = null,
                            resultUri = null,
                            error = null,
                        ) ?: DownloadQueueEntry(
                            id = id,
                            url = url,
                            title = url.toUri().host?.removePrefix("www.") ?: "Скачай",
                            requestJson = requestJson,
                            status =
                                when {
                                    control.isCancelled() -> DownloadQueueStatus.CANCELLED
                                    control.isPaused() -> DownloadQueueStatus.PAUSED
                                    else -> DownloadQueueStatus.QUEUED
                                },
                            createdAt = now,
                            updatedAt = now,
                        ),
                    )
                }
                if (control.isCancelled()) {
                    DownloadFolderGrantRegistry.release(this@DownloadService, leasedFolderUri)
                    finishJob(id, control)
                    return@execute
                }
                val settings = runBlocking { SettingsRepository.forContext(this@DownloadService).settings.first() }
                executor.corePoolSize = settings.parallelDownloads
                val existingFolderLease = leasedFolderUri
                val requestedFolderUri =
                    when {
                        existingFolderLease != null -> {
                            DownloadFolderGrantRegistry.initialize(this@DownloadService, settings.downloadFolderUri)
                            if (overrideDownloadFolder) downloadFolderUri else downloadFolderUri ?: existingFolderLease
                        }

                        overrideDownloadFolder && downloadFolderUri == null -> {
                            DownloadFolderGrantRegistry.initialize(this@DownloadService, settings.downloadFolderUri)
                            null
                        }

                        else -> {
                            DownloadFolderGrantRegistry
                                .initializeAndAcquire(
                                    this@DownloadService,
                                    settings.downloadFolderUri,
                                    preferredUri = downloadFolderUri,
                                ).also { leasedFolderUri = it }
                        }
                    }
                val folderUriToRelease = leasedFolderUri
                executor.execute {
                    jobThreads[id] = Thread.currentThread()
                    try {
                        val pausedBeforeStart = control.isPaused()
                        updateQueueStatus(id, if (pausedBeforeStart) DownloadQueueStatus.PAUSED else DownloadQueueStatus.RUNNING)
                        if (pausedBeforeStart) {
                            runCatching { runBlocking(Dispatchers.IO) { queueDao.get(id) } }
                                .getOrNull()
                                ?.let { notifySafely(id, pausedNotification(it)) }
                        }
                        control.checkpoint()
                        var networkRetries = 0
                        while (true) {
                            try {
                                download(
                                    url,
                                    id,
                                    settings.copy(quality = overrideQuality ?: settings.qualityForUrl(url)),
                                    usePreview,
                                    formatId,
                                    videoOnly,
                                    socialPreviewId,
                                    selectedItems,
                                    fileName,
                                    audioExport,
                                    audioBitrate,
                                    subtitleLanguage,
                                    subtitleAutomatic,
                                    embedSubtitles,
                                    embedThumbnail,
                                    allowPlaylist,
                                    playlistAudioOnly,
                                    requestedFolderUri,
                                    true,
                                    control,
                                    networkRetries,
                                )
                                break
                            } catch (_: RetryAfterNetwork) {
                                networkRetries++
                                control.checkpoint()
                            }
                        }
                    } catch (error: Exception) {
                        if (control.isCancelled()) {
                            updateQueueStatus(id, DownloadQueueStatus.CANCELLED)
                        } else {
                            Log.w("SkachayDownload", "Очередь ${providerFor(url).label}: ${diagnosticTechnicalSummary(error)}")
                            val reason = if (stoppedBySystemLimit) SYSTEM_LIMIT_MESSAGE else diagnosticError(providerFor(url), error)
                            updateQueueStatus(id, DownloadQueueStatus.FAILED, reason)
                            notificationCenter.discard(id)
                        }
                    } finally {
                        jobThreads.remove(id, Thread.currentThread())
                        DownloadFolderGrantRegistry.release(this@DownloadService, folderUriToRelease)
                        finishJob(id, control)
                    }
                }
                leasedFolderUri = null
            } catch (error: Exception) {
                DownloadFolderGrantRegistry.release(this@DownloadService, leasedFolderUri)
                Log.w("SkachayDownload", "Не удалось начать загрузку: ${diagnosticTechnicalSummary(error)}")
                val provider = providerFor(url)
                val job = DiagnosticsStore.begin(this, provider)
                val technicalDetails = diagnosticTechnicalSummary(error)
                DiagnosticsStore.recordTechnicalFailure(this, provider, technicalDetails)
                DiagnosticsStore.finish(this, provider, job, DiagnosticStatus.FAILED, emptyMap(), diagnosticError(provider, error))
                updateQueueStatus(id, DownloadQueueStatus.FAILED, diagnosticError(provider, error))
                notifySafely(
                    id,
                    errorNotification(
                        url,
                        id,
                        overrideQuality,
                        usePreview,
                        formatId,
                        videoOnly,
                        socialPreviewId,
                        selectedItems,
                        fileName,
                        audioExport = audioExport,
                        audioBitrate = audioBitrate,
                        subtitleLanguage = subtitleLanguage,
                        subtitleAutomatic = subtitleAutomatic,
                        embedSubtitles = embedSubtitles,
                        embedThumbnail = embedThumbnail,
                        allowPlaylist = allowPlaylist,
                        playlistAudioOnly = playlistAudioOnly,
                        reason = diagnosticError(provider, error),
                    ),
                )
                finishJob(id, control)
            }
        }
        return START_NOT_STICKY
    }

    private fun handleQueueAction(
        intent: Intent,
        flags: Int,
        startId: Int,
    ): Int {
        val id = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        if (id == 0) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val entry = runCatching { runBlocking(Dispatchers.IO) { queueDao.get(id) } }.getOrNull()
        val control = controls[id]
        when (intent.action) {
            ACTION_PAUSE -> {
                control?.pause()
                updateQueueStatus(id, DownloadQueueStatus.PAUSED)
                val paused = entry?.copy(status = DownloadQueueStatus.PAUSED)
                if (paused != null) {
                    if (control == null) {
                        notificationCenter.start(id, pausedNotification(paused))
                    } else {
                        notifySafely(id, pausedNotification(paused))
                    }
                }
                if (control == null) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelfResult(startId)
                }
            }

            ACTION_CANCEL -> {
                control?.cancel()
                jobThreads[id]?.interrupt()
                updateQueueStatus(id, DownloadQueueStatus.CANCELLED)
                if (control != null) {
                    notificationCenter.discard(id)
                } else {
                    notificationCenter.start(id, entry?.let(::pausedNotification) ?: actionPlaceholderNotification())
                    notificationCenter.discard(id)
                    stopSelfResult(startId)
                }
            }

            ACTION_RESUME -> {
                if (control != null) {
                    control.resume()
                    if (control.isHeldForNetwork()) {
                        updateQueueStatus(id, DownloadQueueStatus.WAITING, waitingNote(NetworkWait.WIFI))
                    } else {
                        updateQueueStatus(id, DownloadQueueStatus.RUNNING)
                    }
                    entry?.let {
                        notifySafely(
                            id,
                            progressNotification(
                                it.percent,
                                it.url,
                                id,
                                null,
                                null,
                                TransferSnapshot(it.bytesReceived, it.totalBytes, null, it.speedBytesPerSecond, null),
                                it.title,
                            ),
                        )
                    }
                } else if (entry != null) {
                    notificationCenter.discard(id)
                    runCatching { runBlocking(Dispatchers.IO) { queueDao.restart(id, System.currentTimeMillis()) } }
                    return onStartCommand(DownloadRequestCodec.restore(this, entry.requestJson, id), flags, startId)
                }
            }

            ACTION_RETRY -> {
                if (entry != null) {
                    notificationCenter.discard(id)
                    runCatching { runBlocking(Dispatchers.IO) { queueDao.restart(id, System.currentTimeMillis()) } }
                    return onStartCommand(DownloadRequestCodec.restore(this, entry.requestJson, id), flags, startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun actionPlaceholderNotification(): Notification =
        Notification
            .Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("Скачай")
            .setContentText("Обновляю очередь…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun finishJob(
        id: Int,
        control: DownloadControl,
    ) {
        controls.remove(id, control)
        jobThreads.remove(id, Thread.currentThread())
        synchronized(lock) {
            running--
            if (running == 0) {
                stopSelfResult(latestStartId)
            }
        }
    }

    private fun updateQueueStatus(
        id: Int,
        status: String,
        error: String? = null,
    ) {
        runCatching {
            runBlocking(Dispatchers.IO) { queueDao.setStatus(id, status, System.currentTimeMillis(), error) }
        }.onFailure { Log.w("Skachay", "Не удалось сохранить состояние очереди: ${it.javaClass.simpleName}") }
    }

    private fun updateQueueProgress(
        id: Int,
        percent: Int?,
        transfer: TransferSnapshot,
    ) {
        runCatching {
            runBlocking(Dispatchers.IO) {
                queueDao.updateProgress(
                    id,
                    percent,
                    transfer.bytesReceived,
                    transfer.totalBytes,
                    transfer.averageBytesPerSecond,
                    System.currentTimeMillis(),
                )
            }
        }.onFailure { Log.w("Skachay", "Не удалось сохранить прогресс очереди: ${it.javaClass.simpleName}") }
    }

    private fun updateQueueComplete(
        id: Int,
        resultUri: String?,
        title: String,
    ) {
        runCatching {
            runBlocking(Dispatchers.IO) { queueDao.setComplete(id, resultUri, title, System.currentTimeMillis()) }
        }.onFailure { Log.w("Skachay", "Не удалось сохранить результат очереди: ${it.javaClass.simpleName}") }
    }

    private fun updateQueueTitle(
        id: Int,
        title: String,
    ) {
        runCatching { runBlocking(Dispatchers.IO) { queueDao.updateTitle(id, title, System.currentTimeMillis()) } }
            .onFailure { Log.w("Skachay", "Не удалось сохранить название загрузки: ${it.javaClass.simpleName}") }
    }

    private fun deleteQueueEntry(id: Int) {
        runCatching { runBlocking(Dispatchers.IO) { queueDao.delete(id) } }
            .onFailure { Log.w("Skachay", "Не удалось убрать повтор из очереди: ${it.javaClass.simpleName}") }
    }

    private fun download(
        url: String,
        id: Int,
        settings: AppSettings,
        usePreview: Boolean,
        formatId: String?,
        videoOnly: Boolean,
        socialPreviewId: String?,
        selectedItems: IntArray?,
        fileName: String?,
        audioExport: AudioExport,
        audioBitrate: AudioBitrate,
        subtitleLanguage: String?,
        subtitleAutomatic: Boolean,
        embedSubtitles: Boolean,
        embedThumbnail: Boolean,
        allowPlaylist: Boolean,
        playlistAudioOnly: Boolean,
        downloadFolderUri: String?,
        overrideDownloadFolder: Boolean,
        control: DownloadControl,
        networkRetries: Int = 0,
    ) {
        val requestedFolderUri = if (overrideDownloadFolder) downloadFolderUri else downloadFolderUri ?: settings.downloadFolderUri
        val baseKey = InstagramLink.canonical(url) ?: TikTokLink.postId(url)?.let { "tiktok:$it" } ?: url
        val socialRequested = socialPreviewId != null || selectedItems != null
        val socialPreview =
            if (socialPreviewId != null && selectedItems != null) {
                try {
                    SocialPreviewStore.load(this, url, socialPreviewId)
                } catch (_: IOException) {
                    null
                }
            } else {
                null
            }
        val chosenItems =
            if (socialPreview != null &&
                selectedItems != null
            ) {
                SocialSelection.items(socialPreview.items, selectedItems)
            } else {
                null
            }
        val baseHistoryKey =
            when {
                allowPlaylist -> {
                    "$baseKey::playlist:${if (playlistAudioOnly) "audio" else "video"}"
                }

                socialPreview != null && chosenItems != null && selectedItems != null -> {
                    SocialSelection.historyKey(
                        baseKey,
                        selectedItems,
                        socialPreview.items.size,
                    )
                }

                socialRequested -> {
                    "$baseKey::expired-selection"
                }

                formatId != null -> {
                    "$baseKey::format:$formatId:$videoOnly"
                }

                else -> {
                    baseKey
                }
            }
        val optionSuffix =
            buildString {
                if (audioExport != AudioExport.SOURCE) append("::audio:${audioExport.name}:${audioBitrate.kilobits}")
                if (subtitleLanguage !=
                    null
                ) {
                    append(
                        "::subs:$subtitleLanguage:${if (subtitleAutomatic) "auto" else "manual"}:${if (embedSubtitles) "embedded" else "file"}",
                    )
                }
                if (settings.quality != Quality.AUTO && formatId == null && !socialRequested) append("::quality:${settings.quality.name}")
                requestedFolderUri?.let { append("::folder:${it.hashCode().toUInt()}") }
            }
        val historyKey = baseHistoryKey + optionSuffix
        if (activeUrls.putIfAbsent(historyKey, control) != null) {
            deleteQueueEntry(id)
            notificationCenter.discard(id)
            return
        }
        val provider = providerFor(url)
        val job = DiagnosticsStore.begin(this, provider)
        val timer = StageTimer(SystemClock::elapsedRealtime)
        val transferStats = TransferStats(SystemClock::elapsedRealtime)
        var directory: File? = null
        var keepPartialFiles = false
        var wifiWatch: WifiOnlyWatch? = null
        var mediaTitle: String? = null
        var thumbnailTask: Future<Bitmap?>? = null
        try {
            control.checkpoint()
            val outputFolderUri = resolveDownloadFolder(requestedFolderUri, null)
            if (!awaitNetwork(id, url, settings, fileName, control, START_NETWORK_WAIT_MS)) {
                val missing = networkGate.missing(settings.wifiOnly)
                throw if (missing == NetworkWait.WIFI) WifiOnlyRequiredException() else NetworkUnavailableException()
            }
            if (socialRequested && chosenItems == null) throw SocialPreviewUnavailable()
            val history = getSharedPreferences("downloads", MODE_PRIVATE)
            val previous = history.getString(historyKey, null)?.let(Uri::parse)
            if (previous != null && exists(previous)) {
                val type = contentResolver.getType(previous) ?: "*/*"
                DiagnosticsStore.finish(this, provider, job, DiagnosticStatus.ALREADY, emptyMap())
                updateQueueComplete(id, previous.toString(), "Уже скачано")
                notifySafely(
                    id,
                    resultNotification(
                        "Уже скачано",
                        "Нажмите, чтобы открыть",
                        previous,
                        type,
                        url,
                        id,
                        settings.quality,
                        fileName,
                        thumbnailFromFile(previous, type),
                        alertOnCompletion = false,
                    ),
                )
                return
            }
            // A stable folder per request keeps partial files, so a retry continues instead of starting over.
            // The folder name carries the chosen options: parts of another format must never be continued.
            val jobFolder = jobDirectoryName(id, historyKey)
            cacheDir
                .listFiles { file -> file.name.startsWith("$JOB_DIRECTORY_PREFIX$id-") && file.name != jobFolder }
                ?.forEach(File::deleteRecursively)
            directory = File(cacheDir, jobFolder)
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create temporary folder")
            if (settings.wifiOnly) {
                wifiWatch = WifiOnlyWatch(id, url, settings, fileName, control).also(WifiOnlyWatch::start)
            }
            var lastUpdate = 0L
            var lastCheckpoint = 0L

            fun publishProgress(
                percent: Int?,
                stage: DownloadStage? = null,
            ) {
                val now = SystemClock.elapsedRealtime()
                lastUpdate = now
                val transfer = transferStats.snapshot()
                if (now - lastCheckpoint >= 5_000 || stage != null) {
                    lastCheckpoint = now
                    DiagnosticsStore.checkpoint(this, provider, job, transfer, timer.snapshot(), vpnActive())
                }
                val visiblePercent = percent?.coerceIn(0, 99)
                val notification =
                    progressNotification(
                        visiblePercent,
                        url,
                        id,
                        settings.quality,
                        fileName,
                        transfer,
                        mediaTitle,
                        readyThumbnail(thumbnailTask),
                        stage,
                    )
                notifySafely(id, notification, if (stage == null) transfer.averageBytesPerSecond else 0L)
                val queueTransfer = if (stage == null) transfer else transfer.copy(averageBytesPerSecond = null)
                updateQueueProgress(id, visiblePercent, queueTransfer)
            }

            val report: (Int?) -> Unit = { percent ->
                control.checkpoint()
                if (SystemClock.elapsedRealtime() - lastUpdate >= 500 || percent == 100) publishProgress(percent)
            }
            var lastStage: DownloadStage? = null
            val onStage: (DownloadStage) -> Unit = { stage ->
                timer.switchTo(stage)
                if (stage != lastStage && (stage == DownloadStage.MERGE || stage == DownloadStage.SAVING)) publishProgress(null, stage)
                lastStage = stage
            }
            val detailedReport: (YtDlpProgress) -> Unit = { progress ->
                control.checkpoint()
                val sample = transferStats.update(progress.receivedBytes, progress.totalBytes)
                val percent =
                    sample.totalBytes
                        ?.takeIf { it > 0 }
                        ?.let { (sample.bytesReceived * 100 / it).coerceIn(0, 100).toInt() } ?: progress.percent
                report(percent)
            }
            timer.switchTo(DownloadStage.EXTRACTION)
            val items =
                chosenItems ?: when {
                    InstagramLink.supports(url) -> instagram.resolve(url)
                    TikTokLink.supports(url) -> tiktok.resolve(url)
                    else -> emptyList()
                }
            val saved =
                if (items.isNotEmpty()) {
                    timer.switchTo(DownloadStage.TRANSFER)
                    transferStats.start()
                    saveResolvedItems(
                        url,
                        items,
                        directory,
                        settings.connections,
                        settings.retries,
                        onStage,
                        report,
                        detailedReport,
                        fileName,
                        transferStats,
                        outputFolderUri,
                    )
                } else {
                    if (TikTokLink.isPhoto(url)) throw IOException("Photo post unavailable")
                    var audioOnly = false
                    if (InstagramLink.supports(url) || TikTokLink.supports(url)) {
                        if (TikTokLink.isPhoto(
                                url,
                            )
                        ) {
                            throw IOException(
                                "Не удалось получить фотографии из слайдшоу TikTok. Откройте публикацию и попробуйте ещё раз.",
                            )
                        }
                        if (!SocialFallbackPolicy.ytDlpEnabled(url, RecipeRegistry.current)) {
                            throw IOException("Прямая ссылка недоступна, а запасной способ для этой площадки отключён правилами.")
                        }
                    }
                    var playlistFiles: List<File>? = null
                    val file =
                        if (SourceType.isYouTube(url)) {
                            if (allowPlaylist) {
                                timer.record(DownloadStage.RUNTIME_START, YtDlpRuntime.startupDurationMs() ?: 0L)
                                transferStats.start()
                                val downloadedPlaylistFiles =
                                    YtDlpRuntime.downloadPlaylist(
                                        context = this,
                                        url = url,
                                        directory = directory,
                                        quality = settings.quality,
                                        onProgress = report,
                                        onStage = onStage,
                                        retries = settings.retries,
                                        audioExport = audioExport,
                                        audioBitrate = audioBitrate,
                                        audioOnly = playlistAudioOnly,
                                        subtitleLanguage = subtitleLanguage,
                                        subtitleAutomatic = subtitleAutomatic,
                                        embedSubtitles = embedSubtitles,
                                        onDetailedProgress = detailedReport,
                                        onNewStream = { transferStats.nextStream() },
                                        videoBitrateLimit = settings.videoBitrateLimit,
                                        embedThumbnail = embedThumbnail,
                                    )
                                if (downloadedPlaylistFiles.isEmpty()) throw IOException("Playlist did not produce media files")
                                playlistFiles = downloadedPlaylistFiles
                                mediaTitle = "Плейлист · " + downloadedPlaylistFiles.size + " файлов"
                                downloadedPlaylistFiles.first()
                            } else {
                                val extractionStarted = SystemClock.elapsedRealtime()
                                val youtubeDirectory = requireNotNull(directory)
                                val cached =
                                    if (usePreview || formatId != null) {
                                        PreviewStore.load(this, url, forDownload = true) ?: PreviewStore.getOrFetch(this, url)
                                    } else {
                                        PreviewStore.getOrFetch(this, url)
                                    }
                                val previewTitle = cached.preview.title.take(100)
                                mediaTitle = previewTitle
                                updateQueueTitle(id, previewTitle)
                                thumbnailTask =
                                    cached.preview.thumbnailUrl?.let { imageUrl ->
                                        thumbnailExecutor.submit<Bitmap?> { loadNotificationThumbnail(imageUrl) }
                                    }
                                report(null)
                                val extractionElapsed = (SystemClock.elapsedRealtime() - extractionStarted).coerceAtLeast(0)
                                timer.record(DownloadStage.EXTRACTION, PreviewStore.extractionDuration(url) ?: extractionElapsed)
                                timer.record(DownloadStage.RUNTIME_START, YtDlpRuntime.startupDurationMs() ?: 0L)
                                val selected =
                                    formatId?.let { wanted ->
                                        cached.preview.formats.firstOrNull { it.id == wanted }
                                            ?: throw IOException("Selected format unavailable")
                                    }
                                audioOnly = selected != null && !selected.hasVideo && selected.hasAudio
                                val streams =
                                    if (audioExport == AudioExport.SOURCE && subtitleLanguage == null && !embedThumbnail) {
                                        if (selected != null) {
                                            YouTubeFormatSelector.selected(cached.preview, selected, videoOnly)
                                        } else {
                                            YouTubeFormatSelector.automatic(cached.preview, settings.quality, settings.videoBitrateLimit)
                                        }
                                    } else {
                                        null
                                    }
                                if (streams != null) {
                                    transferStats.start()
                                    YouTubeDirectTransfer.withFallback(
                                        direct = {
                                            YouTubeDirectTransfer.download(
                                                context = this,
                                                streams = streams,
                                                directory = youtubeDirectory,
                                                connections = settings.connections,
                                                retries = settings.retries,
                                                onStage = onStage,
                                                onProgress = { received, total ->
                                                    val sample = transferStats.update(received, total)
                                                    val percent =
                                                        sample.totalBytes
                                                            ?.takeIf { it > 0 }
                                                            ?.let { (sample.bytesReceived * 100 / it).coerceIn(0, 100).toInt() }
                                                    report(percent)
                                                },
                                                onFirstByte = { transferStats.markFirstByte() },
                                            )
                                        },
                                        onDirectFailure = { error ->
                                            val selectedFormatLabel = selected?.id ?: "авто"
                                            val failureDetails = diagnosticTechnicalSummary(error)
                                            Log.w(
                                                "SkachayDownload",
                                                "Прямая загрузка YouTube не удалась; запускаю yt-dlp со свежим извлечением. " +
                                                    "Формат=$selectedFormatLabel; причина=$failureDetails",
                                            )
                                            youtubeDirectory
                                                .listFiles()
                                                ?.filter { it.name.startsWith("youtube-") || it.name == "video.mp4" }
                                                ?.forEach(File::delete)
                                            transferStats.start()
                                        },
                                        fallback = {
                                            YtDlpRuntime.download(
                                                this,
                                                url,
                                                youtubeDirectory,
                                                settings.quality,
                                                report,
                                                onStage,
                                                infoJson = null,
                                                selected = selected ?: streams.video,
                                                videoOnly = videoOnly,
                                                retries = settings.retries,
                                                audioExport = audioExport,
                                                audioBitrate = audioBitrate,
                                                subtitleLanguage = subtitleLanguage,
                                                subtitleAutomatic = subtitleAutomatic,
                                                embedSubtitles = embedSubtitles,
                                                onDetailedProgress = detailedReport,
                                                onNewStream = { transferStats.nextStream() },
                                                onRestart = transferStats::start,
                                                videoBitrateLimit = settings.videoBitrateLimit,
                                                embedThumbnail = embedThumbnail,
                                            )
                                        },
                                    )
                                } else {
                                    // yt-dlp's own height filter would take a vertical Short for twice its quality,
                                    // so the stream chosen from the preview (short side) is named explicitly.
                                    val engineFormat =
                                        selected ?: YouTubeFormatSelector
                                            .preferredVideo(cached.preview, settings.quality, settings.videoBitrateLimit)
                                            ?.takeIf { settings.quality != Quality.MAX }
                                    Log.i(
                                        "SkachayDownload",
                                        "YouTube пойдёт через yt-dlp со свежим извлечением, формат=${engineFormat?.id ?: "авто"}",
                                    )
                                    transferStats.start()
                                    YtDlpRuntime.download(
                                        this,
                                        url,
                                        youtubeDirectory,
                                        settings.quality,
                                        report,
                                        onStage,
                                        null,
                                        engineFormat,
                                        videoOnly,
                                        settings.retries,
                                        audioExport,
                                        audioBitrate,
                                        subtitleLanguage,
                                        subtitleAutomatic,
                                        embedSubtitles,
                                        onDetailedProgress = detailedReport,
                                        onNewStream = { transferStats.nextStream() },
                                        videoBitrateLimit = settings.videoBitrateLimit,
                                        embedThumbnail = embedThumbnail,
                                        onRestart = transferStats::start,
                                    )
                                }
                            }
                        } else if (InstagramLink.supports(url) || TikTokLink.supports(url)) {
                            transferStats.start()
                            YtDlpRuntime.download(
                                context = this,
                                url = url,
                                directory = directory,
                                quality = settings.quality,
                                onProgress = report,
                                onStage = onStage,
                                retries = settings.retries,
                                onDetailedProgress = detailedReport,
                                onNewStream = { transferStats.nextStream() },
                                videoBitrateLimit = settings.videoBitrateLimit,
                                embedThumbnail = embedThumbnail,
                            )
                        } else {
                            val direct = File(directory, "direct.tmp")
                            timer.switchTo(DownloadStage.TRANSFER)
                            transferStats.start()
                            downloader.download(
                                url,
                                direct,
                                connections = settings.connections,
                                retries = settings.retries,
                            ) { received, total ->
                                transferStats.update(received, total)
                                report(total?.takeIf { it > 0 }?.let { (received * 100 / it).coerceIn(0, 100).toInt() })
                            }
                            if (detect(direct, url) == null) {
                                direct.delete()
                                transferStats.start()
                                YtDlpRuntime.download(
                                    this,
                                    url,
                                    directory,
                                    settings.quality,
                                    report,
                                    onStage,
                                    retries = settings.retries,
                                    onDetailedProgress = detailedReport,
                                    onNewStream = { transferStats.nextStream() },
                                    embedThumbnail = embedThumbnail,
                                )
                            } else {
                                direct
                            }
                        }
                    onStage(DownloadStage.SAVING)
                    val output = mutableListOf<Pair<Uri, String>>()
                    val fileNameForMedia = fileName ?: FileNameTemplate.resolve(settings.fileNameTemplate, mediaTitle, url, provider.label)
                    try {
                        val completedPlaylistFiles = playlistFiles
                        if (completedPlaylistFiles != null) {
                            val writer = MediaStoreWriter(this)
                            completedPlaylistFiles.forEachIndexed { index, playlistFile ->
                                val playlistMime =
                                    detect(playlistFile, playlistFile.name)
                                        ?: throw IOException("Not a supported playlist media file")
                                val playlistTemplateName =
                                    FileNameTemplate.resolve(
                                        settings.fileNameTemplate,
                                        playlistFile.nameWithoutExtension,
                                        url,
                                        provider.label,
                                        index + 1,
                                    )
                                val itemName = fileName ?: playlistTemplateName ?: playlistFile.nameWithoutExtension
                                output +=
                                    writer.save(
                                        playlistFile,
                                        playlistMime,
                                        itemName,
                                        if (fileName !=
                                            null
                                        ) {
                                            index + 1
                                        } else {
                                            null
                                        },
                                        outputFolderUri,
                                    ) to
                                    playlistMime
                                val subtitles =
                                    subtitleLanguage
                                        ?.let { language ->
                                            directory
                                                .listFiles()
                                                ?.filter { sidecar ->
                                                    sidecar.isFile &&
                                                        sidecar.name.startsWith("${playlistFile.nameWithoutExtension}.$language.") &&
                                                        sidecar.extension.equals("srt", true)
                                                }.orEmpty()
                                        }.orEmpty()
                                subtitles.forEach { subtitle ->
                                    val subtitleName = "$itemName.$subtitleLanguage"
                                    output +=
                                        writer.save(
                                            subtitle,
                                            "application/x-subrip",
                                            subtitleName,
                                            if (fileName !=
                                                null
                                            ) {
                                                index + 1
                                            } else {
                                                null
                                            },
                                            outputFolderUri,
                                        ) to
                                        "application/x-subrip"
                                }
                            }
                        } else {
                            val mime =
                                detect(file, if (file.name == "direct.tmp") url else file.name, audioOnly)
                                    ?: throw IOException("Not a supported media file")
                            if (InstagramLink.isVideoPost(url) && !mime.startsWith("video/")) throw IOException("Expected video")
                            if (TikTokLink.supports(url) && mime.startsWith("audio/")) throw IOException("Photos or video unavailable")
                            output += MediaStoreWriter(this).save(file, mime, fileNameForMedia, folderUri = outputFolderUri) to mime
                            val subtitleFiles =
                                subtitleLanguage
                                    ?.let { language ->
                                        directory
                                            .listFiles()
                                            ?.filter {
                                                it.isFile && it.name.startsWith("video.$language.") &&
                                                    it.extension.equals("srt", true)
                                            }.orEmpty()
                                    }.orEmpty()
                            subtitleFiles.forEach { subtitle ->
                                val subtitleName = "${fileNameForMedia ?: file.nameWithoutExtension}.$subtitleLanguage"
                                output +=
                                    MediaStoreWriter(
                                        this,
                                    ).save(subtitle, "application/x-subrip", subtitleName, folderUri = outputFolderUri) to
                                    "application/x-subrip"
                            }
                        }
                    } catch (error: Throwable) {
                        if (error !is Exception && error !is LinkageError) throw error
                        output.forEach { (uri, _) -> deleteSavedUri(uri) }
                        throw error
                    }
                    output
                }
            val (uri, mime) = saved.first()
            history.edit { putString(historyKey, uri.toString()) }
            getSharedPreferences("download_files", MODE_PRIVATE)
                .edit {
                    saved.forEach { (itemUri, _) -> putString(itemUri.toString(), url) }
                }
            transferStats.snapshot().firstByteMillis?.let { timer.record(DownloadStage.FIRST_BYTE, it) }
            val durations = timer.finish()
            DiagnosticsStore.finish(
                this,
                provider,
                job,
                DiagnosticStatus.FINISHED,
                durations,
                transfer = transferStats.snapshot(),
                vpnActive = vpnActive(),
            )
            updateQueueComplete(id, uri.toString(), mediaTitle ?: "Готово")
            val toastContext = applicationContext
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(toastContext, "Готово · файл сохранён", Toast.LENGTH_SHORT).show()
            }
            val thumbnail = readyThumbnail(thumbnailTask) ?: thumbnailFromFile(uri, mime)
            val resultMessage =
                if (mediaTitle?.startsWith("Плейлист") ==
                    true
                ) {
                    "Все файлы добавлены в галерею"
                } else {
                    "Готово · нажмите, чтобы открыть"
                }
            notifySafely(
                id,
                resultNotification(mediaTitle ?: "Готово", resultMessage, uri, mime, url, id, settings.quality, fileName, thumbnail),
            )
        } catch (error: Throwable) {
            if (error !is Exception && error !is LinkageError) throw error
            if (control.isCancelled()) {
                updateQueueStatus(id, DownloadQueueStatus.CANCELLED)
                notificationCenter.discard(id)
                return
            }
            if (stoppedBySystemLimit) keepPartialFiles = true
            if (!stoppedBySystemLimit && error !is WifiOnlyRequiredException && error !is NetworkUnavailableException &&
                NetworkRequirement.isNetworkFailure(error)
            ) {
                // Partial files stay for the automatic retry below or for the user's "Повторить".
                keepPartialFiles = true
                wifiWatch?.close()
                if (networkRetries < MAX_NETWORK_RETRIES &&
                    awaitNetwork(id, url, settings, fileName, control, RETRY_NETWORK_WAIT_MS, retryAttempt = networkRetries + 1)
                ) {
                    Log.w("SkachayDownload", "Связь прервалась, продолжаю ${provider.label}: ${diagnosticTechnicalSummary(error)}")
                    DiagnosticsStore.finish(
                        this,
                        provider,
                        job,
                        DiagnosticStatus.FAILED,
                        timer.finish(),
                        "Связь прервалась. Загрузка продолжилась после восстановления сети.",
                        transfer = transferStats.snapshot(),
                        vpnActive = vpnActive(),
                    )
                    throw RetryAfterNetwork(error)
                }
            }
            activeUrls.remove(historyKey, control)
            controls.remove(id, control)
            val technicalDetails = diagnosticTechnicalSummary(error)
            Log.w("SkachayDownload", "Загрузка ${provider.label}, формат=${formatId ?: "авто"}: $technicalDetails")
            transferStats.snapshot().firstByteMillis?.let { timer.record(DownloadStage.FIRST_BYTE, it) }
            val friendlyError =
                if (stoppedBySystemLimit) {
                    SYSTEM_LIMIT_MESSAGE
                } else if (error is WifiOnlyRequiredException) {
                    "Не дождались Wi-Fi. Подключитесь к Wi-Fi и нажмите «Повторить»."
                } else if (error is NetworkUnavailableException) {
                    "Нет подключения к интернету. Подключитесь и нажмите «Повторить»."
                } else {
                    diagnosticError(
                        provider,
                        error,
                    )
                }
            DiagnosticsStore.finish(
                this,
                provider,
                job,
                DiagnosticStatus.FAILED,
                timer.finish(),
                friendlyError,
                transfer = transferStats.snapshot(),
                vpnActive = vpnActive(),
            )
            DiagnosticsStore.recordTechnicalFailure(this, provider, technicalDetails)
            updateQueueStatus(id, DownloadQueueStatus.FAILED, friendlyError)
            notifySafely(
                id,
                errorNotification(
                    url,
                    id,
                    settings.quality,
                    usePreview,
                    formatId,
                    videoOnly,
                    socialPreviewId,
                    selectedItems,
                    fileName,
                    error is SocialPreviewUnavailable,
                    audioExport,
                    audioBitrate,
                    subtitleLanguage,
                    subtitleAutomatic,
                    embedSubtitles,
                    embedThumbnail,
                    allowPlaylist,
                    playlistAudioOnly,
                    reason = if (error is SocialPreviewUnavailable) null else friendlyError,
                ),
            )
        } finally {
            wifiWatch?.close()
            thumbnailTask?.cancel(true)
            if (!keepPartialFiles || control.isCancelled()) directory?.deleteRecursively()
            activeUrls.remove(historyKey, control)
        }
    }

    private fun saveResolvedItems(
        sourceUrl: String,
        items: List<ResolvedMedia>,
        directory: File,
        connections: Int,
        retries: Int,
        onStage: (DownloadStage) -> Unit,
        report: (Int?) -> Unit,
        detailedReport: (YtDlpProgress) -> Unit,
        fileName: String?,
        transferStats: TransferStats,
        folderUri: Uri?,
    ): List<Pair<Uri, String>> {
        val sourceDownloader =
            MediaDownloadClient.forSource(sourceUrl)
                ?: throw IOException("Unsupported media source")
        val files =
            items.mapIndexed { index, item ->
                if (index > 0) transferStats.nextStream(previousComplete = true)

                fun direct(candidate: ResolvedMedia): File {
                    if (!ResolvedMediaNetworkPolicy.isAllowed(sourceUrl, candidate.url)) throw IOException("Unsafe media address")
                    return sourceDownloader.download(
                        candidate.url,
                        File(directory, "item-$index.tmp"),
                        connections = connections,
                        headers = candidate.headers,
                        retries = retries,
                    ) { received, total ->
                        transferStats.update(received, total)
                        val itemPercent = total?.takeIf { it > 0 }?.let { (received * 100 / it).coerceIn(0, 100).toInt() }
                        report(itemPercent?.let { (index * 100 + it) / items.size })
                    }
                }

                val file =
                    if (items.size == 1 && item.type == ResolvedMedia.Kind.VIDEO && TikTokLink.supports(sourceUrl) &&
                        SocialFallbackPolicy.ytDlpEnabled(sourceUrl, RecipeRegistry.current)
                    ) {
                        TikTokVideoTransfer.download(
                            original = item,
                            direct = ::direct,
                            refresh = {
                                transferStats.start()
                                report(null)
                                tiktok.resolve(sourceUrl).singleOrNull()
                            },
                            alternate = {
                                transferStats.start()
                                YtDlpRuntime.download(
                                    context = this,
                                    url = sourceUrl,
                                    directory = directory,
                                    onProgress = report,
                                    onStage = onStage,
                                    retries = retries,
                                    onDetailedProgress = detailedReport,
                                    onNewStream = { transferStats.nextStream() },
                                )
                            },
                        )
                    } else {
                        direct(item)
                    }
                val mime =
                    detect(file, item.url, audioOnly = item.type == ResolvedMedia.Kind.AUDIO)
                        ?: throw IOException("Not a supported media file")
                val expected =
                    when (item.type) {
                        ResolvedMedia.Kind.IMAGE -> "image/"
                        ResolvedMedia.Kind.VIDEO -> "video/"
                        ResolvedMedia.Kind.AUDIO -> "audio/"
                    }
                if (!mime.startsWith(expected)) throw IOException("Unexpected media type")
                file to mime
            }
        val saved = mutableListOf<Pair<Uri, String>>()
        try {
            onStage(DownloadStage.SAVING)
            files.forEachIndexed { index, (file, mime) ->
                saved += MediaStoreWriter(this).save(file, mime, fileName, if (files.size > 1) index + 1 else null, folderUri) to mime
            }
        } catch (error: Exception) {
            saved.forEach { (uri, _) -> deleteSavedUri(uri) }
            throw error
        }
        return saved
    }

    private fun detect(
        file: File,
        url: String,
        audioOnly: Boolean = false,
    ): String? {
        val header = ByteArray(32)
        val length = file.inputStream().use { it.read(header).coerceAtLeast(0) }
        return MediaType.detect(header.copyOf(length), url, audioOnly)
    }

    private fun resolveDownloadFolder(
        intentUri: String?,
        settingsUri: String?,
    ): Uri? {
        val value = intentUri ?: settingsUri ?: return null
        val uri =
            try {
                value.toUri()
            } catch (_: Exception) {
                throw IOException("Invalid save folder")
            }
        if (uri.scheme != "content") throw IOException("Invalid save folder")
        val hasWritePermission = contentResolver.persistedUriPermissions.any { grant -> grant.uri == uri && grant.isWritePermission }
        if (!hasWritePermission) throw IOException("Selected save folder permission expired")
        return uri
    }

    private fun deleteSavedUri(uri: Uri) {
        try {
            if (android.provider.DocumentsContract.isDocumentUri(this, uri)) {
                android.provider.DocumentsContract.deleteDocument(contentResolver, uri)
            } else {
                contentResolver.delete(uri, null, null)
            }
        } catch (_: Exception) {
        }
    }

    private fun exists(uri: Uri): Boolean =
        try {
            contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: java.io.FileNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }

    private fun progressNotification(
        percent: Int?,
        url: String,
        id: Int,
        quality: Quality?,
        fileName: String?,
        transfer: TransferSnapshot? = null,
        title: String? = null,
        thumbnail: Bitmap? = null,
        stage: DownloadStage? = null,
        note: String? = null,
    ): Notification {
        val text = note ?: progressText(percent, transfer, stage)
        val builder =
            Notification
                .Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_download)
                .setLargeIcon(thumbnail ?: notificationLargeIcon)
                .setContentTitle(title ?: url.toUri().host?.removePrefix("www.") ?: "Скачай")
                .setContentText(text.ifBlank { "Подключаюсь к источнику…" })
                .setGroup(GROUP_KEY)
                .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, percent ?: 0, percent == null && note == null)
                .setColor(0xFF534AB7.toInt())
        builder.addAction(Notification.Action.Builder(null, "Пауза", queueActionPendingIntent(id, ACTION_PAUSE)).build())
        builder.addAction(Notification.Action.Builder(null, "Отмена", queueActionPendingIntent(id, ACTION_CANCEL)).build())
        addChoiceAction(builder, url, id, quality, fileName)
        return builder.build()
    }

    private fun progressText(
        percent: Int?,
        transfer: TransferSnapshot?,
        stage: DownloadStage?,
    ): String =
        when (stage) {
            DownloadStage.MERGE -> {
                "Объединяю видео и звук…"
            }

            DownloadStage.SAVING -> {
                "Сохраняю файл…"
            }

            else -> {
                buildList {
                    percent?.let { add("$it%") }
                    transfer?.averageBytesPerSecond?.takeIf { it > 0 }?.let { add(formatSpeed(it)) }
                    if (transfer?.bytesReceived != null && transfer.totalBytes != null) {
                        add("${formatBytes(transfer.bytesReceived)} из ${formatBytes(transfer.totalBytes)}")
                    }
                    transfer?.remainingMillis?.let { add("ещё ${formatDuration(it)}") }
                }.joinToString(" · ")
            }
        }

    private fun pausedNotification(entry: DownloadQueueEntry): Notification =
        Notification
            .Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setLargeIcon(notificationLargeIcon)
            .setContentTitle(entry.title)
            .setContentText("На паузе${entry.percent?.let { " · $it%" }.orEmpty()}")
            .setGroup(GROUP_KEY)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
            .setColor(0xFF534AB7.toInt())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, entry.percent ?: 0, entry.percent == null)
            .addAction(Notification.Action.Builder(null, "Продолжить", queueActionPendingIntent(entry.id, ACTION_RESUME)).build())
            .addAction(Notification.Action.Builder(null, "Отмена", queueActionPendingIntent(entry.id, ACTION_CANCEL)).build())
            .build()

    private fun queueActionPendingIntent(
        id: Int,
        action: String,
    ): PendingIntent {
        val control =
            Intent(this, DownloadService::class.java)
                .setAction(action)
                .putExtra(EXTRA_NOTIFICATION_ID, id)
        return PendingIntent.getForegroundService(
            this,
            id xor action.hashCode(),
            control,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun resultNotification(
        title: String,
        message: String,
        uri: Uri?,
        mime: String?,
        url: String,
        id: Int,
        quality: Quality?,
        fileName: String?,
        thumbnail: Bitmap? = null,
        alertOnCompletion: Boolean = true,
    ): Notification {
        val builder =
            Notification
                .Builder(this, if (alertOnCompletion) COMPLETED_CHANNEL else CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_download)
                .setLargeIcon(thumbnail ?: notificationLargeIcon)
                .setContentTitle(title)
                .setContentText(message)
                .setColor(0xFF534AB7.toInt())
                .setAutoCancel(true)
        thumbnail?.let { builder.setDownloadArtwork(it) }
        if (uri != null && mime != null) {
            val open =
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            val pending =
                PendingIntent.getActivity(
                    this,
                    uri.hashCode(),
                    open,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            builder.setContentIntent(pending)
            builder.addAction(Notification.Action.Builder(null, "Открыть", pending).build())
            val share = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            share.clipData = android.content.ClipData.newUri(contentResolver, "Скачай", uri)
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            val chooser = Intent.createChooser(share, "Поделиться файлом").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val sharePending =
                PendingIntent.getActivity(
                    this,
                    id + SHARE_REQUEST_OFFSET,
                    chooser,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            builder.addAction(Notification.Action.Builder(null, "Поделиться", sharePending).build())
        }
        addChoiceAction(builder, url, id, quality, fileName)
        return builder.build()
    }

    private fun choicePendingIntent(
        url: String,
        id: Int,
        quality: Quality?,
        fileName: String?,
    ): PendingIntent {
        val choice = Intent(this, ChoiceActivity::class.java).putExtra(EXTRA_URL, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        quality?.let { choice.putExtra(EXTRA_QUALITY, it.name) }
        fileName?.let { choice.putExtra(EXTRA_FILE_NAME, it) }
        return PendingIntent.getActivity(this, id, choice, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun addChoiceAction(
        builder: Notification.Builder,
        url: String,
        id: Int,
        quality: Quality?,
        fileName: String?,
    ) {
        val label =
            when {
                SourceType.isYouTube(url) -> "Выбрать качество"
                InstagramLink.supports(url) || TikTokLink.supports(url) -> "Выбрать файлы"
                else -> return
            }
        builder.addAction(Notification.Action.Builder(null, label, choicePendingIntent(url, id, quality, fileName)).build())
    }

    private fun errorNotification(
        url: String,
        id: Int,
        quality: Quality?,
        usePreview: Boolean,
        formatId: String?,
        videoOnly: Boolean,
        socialPreviewId: String?,
        selectedItems: IntArray?,
        fileName: String?,
        chooseAgain: Boolean = false,
        audioExport: AudioExport = AudioExport.SOURCE,
        audioBitrate: AudioBitrate = AudioBitrate.K192,
        subtitleLanguage: String? = null,
        subtitleAutomatic: Boolean = false,
        embedSubtitles: Boolean = false,
        embedThumbnail: Boolean = false,
        allowPlaylist: Boolean = false,
        playlistAudioOnly: Boolean = false,
        reason: String? = null,
    ): Notification {
        val retry =
            Intent(this, DownloadService::class.java)
                .setAction(ACTION_RETRY)
                .putExtra(EXTRA_NOTIFICATION_ID, id)
        val pending =
            if (chooseAgain) {
                choicePendingIntent(url, id, quality, fileName)
            } else {
                PendingIntent.getForegroundService(this, id, retry, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
        val message =
            reason ?: when {
                chooseAgain -> "Сведения о выбранных файлах устарели. Откройте выбор и отметьте нужные файлы заново."
                InstagramLink.supports(url) -> "Публикация может быть закрыта или удалена. Проверьте ссылку; возможно, Instagram изменился."
                TikTokLink.supports(url) -> "Публикация может быть закрыта или недоступна. Проверьте ссылку и попробуйте ещё раз."
                else -> "Не получилось скачать. Проверьте, что файл доступен, и попробуйте ещё раз."
            }
        val builder =
            Notification
                .Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_download)
                .setLargeIcon(notificationLargeIcon)
                .setContentTitle("Не получилось скачать")
                .setContentText(message)
                .setStyle(Notification.BigTextStyle().bigText(message))
                .setGroup(GROUP_KEY)
                .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
                .setColor(0xFF534AB7.toInt())
                .addAction(Notification.Action.Builder(null, if (chooseAgain) "Выбрать заново" else "Повторить", pending).build())
                .setAutoCancel(true)
        if (!chooseAgain) addChoiceAction(builder, url, id, quality, fileName)
        return builder.build()
    }

    private fun notifySafely(
        id: Int,
        notification: Notification,
        speedBytesPerSecond: Long? = null,
    ) {
        notificationCenter.publish(id, notification, speedBytesPerSecond)
    }

    private fun notificationIdFor(
        intent: Intent?,
        url: String,
    ): Int {
        intent?.getIntExtra(EXTRA_NOTIFICATION_ID, 0)?.takeIf { it != 0 }?.let { return it }
        val identity =
            buildString {
                append(url.length).append(':').append(url)
                intent?.extras?.let { extras ->
                    extras.keySet().sorted().forEach { key ->
                        val value =
                            when (val extra = extras.get(key)) {
                                is IntArray -> extra.joinToString(",")
                                is LongArray -> extra.joinToString(",")
                                is BooleanArray -> extra.joinToString(",")
                                else -> extra.toString()
                            }
                        append('|')
                            .append(key.length)
                            .append(':')
                            .append(key)
                            .append(value.length)
                            .append(':')
                            .append(value)
                    }
                }
            }
        return DownloadNotificationId.from(identity)
    }

    private fun groupSummaryNotification(
        activeCount: Int,
        totalCount: Int,
        speedBytesPerSecond: Long,
    ): Notification =
        Notification
            .Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setLargeIcon(notificationLargeIcon)
            .setContentTitle("Скачай")
            .setContentText(
                buildString {
                    append("Скачивание: $activeCount из $totalCount")
                    if (speedBytesPerSecond > 0) append(" · ").append(formatSpeed(speedBytesPerSecond))
                },
            ).setGroup(GROUP_KEY)
            .setGroupSummary(true)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
            .setColor(0xFF534AB7.toInt())
            .setOnlyAlertOnce(true)
            .build()

    private fun readyThumbnail(task: Future<Bitmap?>?): Bitmap? =
        task?.takeIf { it.isDone && !it.isCancelled }?.let { runCatching { it.get() }.getOrNull() }

    private fun thumbnailFromFile(
        uri: Uri,
        mime: String,
    ): Bitmap? {
        if (Build.VERSION.SDK_INT < 27 || !mime.startsWith("video/")) return null
        return try {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(this, uri)
                retriever.getScaledFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 384, 384)
            } finally {
                retriever.release()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun loadNotificationThumbnail(url: String): Bitmap? {
        return try {
            val request =
                Request
                    .Builder()
                    .url(url)
                    .header("User-Agent", "Skachay/Android")
                    .build()
            thumbnailClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful || response.body.contentLength() > 2_000_000) return null
                val source = response.body.source()
                if (source.request(2_000_001)) return null
                val bytes = source.readByteArray()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth !in 1..4096 || bounds.outHeight !in 1..4096) return null
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 384) sample *= 2
                BitmapFactory.decodeByteArray(
                    bytes,
                    0,
                    bytes.size,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    },
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun vpnActive(): Boolean = networkGate.vpnActive()

    private fun jobDirectoryName(
        id: Int,
        requestKey: String,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(requestKey.toByteArray(Charsets.UTF_8))
        return JOB_DIRECTORY_PREFIX + id + "-" + digest.take(6).joinToString("") { "%02x".format(it) }
    }

    /** Waits while the connection the request needs is missing, showing why in the queue and the notification. */
    private fun awaitNetwork(
        id: Int,
        url: String,
        settings: AppSettings,
        fileName: String?,
        control: DownloadControl,
        maxWaitMillis: Long,
        retryAttempt: Int? = null,
    ): Boolean {
        var waited = false
        val ready =
            networkGate.await(settings.wifiOnly, control, maxWaitMillis) { missing ->
                waited = true
                showNetworkWait(id, url, settings, fileName, waitingNote(missing))
            }
        if (retryAttempt != null && !waited) {
            // The connection may already be back; give the server a moment before the next attempt.
            showNetworkWait(id, url, settings, fileName, "Связь прервалась — повтор $retryAttempt из $MAX_NETWORK_RETRIES")
            try {
                Thread.sleep(NETWORK_RETRY_PAUSE_MS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        if (ready && (waited || retryAttempt != null)) updateQueueStatus(id, DownloadQueueStatus.RUNNING)
        return ready
    }

    private fun showNetworkWait(
        id: Int,
        url: String,
        settings: AppSettings,
        fileName: String?,
        note: String,
    ) {
        updateQueueStatus(id, DownloadQueueStatus.WAITING, note)
        val entry = runCatching { runBlocking(Dispatchers.IO) { queueDao.get(id) } }.getOrNull()
        notifySafely(id, progressNotification(entry?.percent, url, id, settings.quality, fileName, title = entry?.title, note = note))
    }

    private fun waitingNote(missing: NetworkWait): String =
        when (missing) {
            NetworkWait.WIFI -> "Ждёт Wi-Fi — продолжу, когда подключитесь"
            else -> "Нет сети — продолжу, когда связь вернётся"
        }

    /** With "Только Wi-Fi", stops the transfer while the phone is off Wi-Fi instead of switching to mobile data. */
    private inner class WifiOnlyWatch(
        private val id: Int,
        private val url: String,
        private val settings: AppSettings,
        private val fileName: String?,
        private val control: DownloadControl,
    ) : AutoCloseable {
        @Volatile private var running = true
        private val thread = Thread(::watch, "skachay-wifi-watch-$id").apply { isDaemon = true }

        fun start() = thread.start()

        private fun watch() {
            var held = false
            while (running && !control.isCancelled()) {
                val missing = networkGate.missing(wifiOnly = true)
                if (missing != NetworkWait.NONE && !held) {
                    held = true
                    control.holdForNetwork()
                    showNetworkWait(id, url, settings, fileName, waitingNote(missing))
                } else if (missing == NetworkWait.NONE && held) {
                    held = false
                    control.releaseNetworkHold()
                    updateQueueStatus(id, DownloadQueueStatus.RUNNING)
                }
                try {
                    Thread.sleep(WIFI_WATCH_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }

        override fun close() {
            running = false
            thread.interrupt()
            control.releaseNetworkHold()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        thumbnailExecutor.shutdownNow()
        scheduler.shutdownNow()
        executor.shutdownNow()
        super.onDestroy()
    }

    /**
     * Android 15+ gives a dataSync service about six hours a day. The service must stop within seconds, so the jobs
     * are interrupted, but their partial files stay and «Повторить» continues from them.
     */
    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        stoppedBySystemLimit = true
        scheduler.shutdownNow()
        executor.shutdownNow()
        stopSelf(startId)
    }

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
        const val ACTION_PAUSE = "ru.skachay.app.action.PAUSE"
        const val ACTION_RESUME = "ru.skachay.app.action.RESUME"
        const val ACTION_CANCEL = "ru.skachay.app.action.CANCEL"
        const val ACTION_RETRY = "ru.skachay.app.action.RETRY"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_USE_PREVIEW = "use_preview"
        const val EXTRA_FORMAT_ID = "format_id"
        const val EXTRA_VIDEO_ONLY = "video_only"
        const val EXTRA_SOCIAL_PREVIEW_ID = "social_preview_id"
        const val EXTRA_SELECTED_ITEMS = "selected_items"
        const val EXTRA_FILE_NAME = "file_name"
        const val EXTRA_AUDIO_EXPORT = "audio_export"
        const val EXTRA_AUDIO_BITRATE = "audio_bitrate"
        const val EXTRA_SUBTITLE_LANGUAGE = "subtitle_language"
        const val EXTRA_SUBTITLE_AUTOMATIC = "subtitle_automatic"
        const val EXTRA_EMBED_SUBTITLES = "embed_subtitles"
        const val EXTRA_EMBED_THUMBNAIL = "embed_thumbnail"
        const val EXTRA_ALLOW_PLAYLIST = "allow_playlist"
        const val EXTRA_PLAYLIST_AUDIO_ONLY = "playlist_audio_only"
        const val EXTRA_DOWNLOAD_FOLDER_URI = "download_folder_uri"
        const val EXTRA_PLAYLIST_QUEUE = "playlist_queue"
        const val EXTRA_OVERRIDE_DOWNLOAD_FOLDER = "override_download_folder"
        const val EXTRA_FOLDER_GRANT_LEASED = "folder_grant_leased"
        private const val CHANNEL = "downloads"
        internal const val COMPLETED_CHANNEL = "downloads-completed"
        private const val GROUP_SUMMARY_ID = Int.MAX_VALUE
        private const val GROUP_KEY = "ru.skachay.app.DOWNLOADS"
        private const val SHARE_REQUEST_OFFSET = 10_000
        internal const val JOB_DIRECTORY_PREFIX = "job-"
        private const val START_NETWORK_WAIT_MS = 30 * 60 * 1000L
        private const val RETRY_NETWORK_WAIT_MS = 15 * 60 * 1000L
        private const val MAX_NETWORK_RETRIES = 8
        private const val NETWORK_RETRY_PAUSE_MS = 2_000L
        private const val WIFI_WATCH_INTERVAL_MS = 2_000L
        private const val SYSTEM_LIMIT_MESSAGE =
            "Android остановил долгую фоновую загрузку. Нажмите «Повторить», чтобы продолжить."
    }
}

private class DownloadNotificationCenter(
    private val service: Service,
    private val manager: NotificationManager,
    private val summary: (Int, Int, Long) -> Notification,
    private val summaryId: Int,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val state = DownloadNotificationState<Notification>()
    private val speeds = mutableMapOf<Int, Long>()
    private var lastSummaryAt = Long.MIN_VALUE / 2
    private var lastSummaryCount = -1

    @Synchronized
    fun start(
        id: Int,
        notification: Notification,
    ): Boolean {
        val snapshot = state.startIfAbsent(id, notification) ?: return false
        speeds[id] = 0
        // A retry replaces the result of the previous attempt.
        cancelSafely(DownloadNotificationId.finalFor(id))
        render(snapshot)
        return true
    }

    @Synchronized
    fun publish(
        id: Int,
        notification: Notification,
        speedBytesPerSecond: Long? = null,
    ) {
        val ongoing = notification.flags and Notification.FLAG_ONGOING_EVENT != 0
        if (!state.contains(id)) {
            if (ongoing) {
                notifySafely(id, notification)
            } else {
                cancelSafely(id)
                postFinal(id, notification)
            }
        } else if (ongoing) {
            if (speedBytesPerSecond != null) speeds[id] = speedBytesPerSecond
            render(state.update(id, notification))
        } else {
            speeds.remove(id)
            render(state.complete(id, notification))
        }
    }

    @Synchronized
    fun discard(id: Int) {
        speeds.remove(id)
        render(state.discard(id))
        cancelSafely(id)
        cancelSafely(DownloadNotificationId.finalFor(id))
    }

    private fun render(snapshot: DownloadNotificationSnapshot<Notification>) {
        snapshot.released?.let { id ->
            when {
                // The app posted this row itself, so cancelling it is ordered after its earlier updates.
                !snapshot.foregroundReleased -> cancelSafely(id)

                // The system posts the foreground row; let it withdraw the row after any post it still has queued.
                snapshot.foregroundId == null -> service.stopForeground(Service.STOP_FOREGROUND_REMOVE)

                // Otherwise startForeground() below moves the service to another row and the system removes this one.
                else -> Unit
            }
        }
        snapshot.completed?.let { (id, notification) -> postFinal(id, notification) }
        val changed = snapshot.changed
        snapshot.foregroundId?.let { id ->
            if (changed == null || changed == id) {
                snapshot.active[id]?.let { notification ->
                    try {
                        service.startForeground(id, notification)
                    } catch (_: SecurityException) {
                        notifySafely(id, notification)
                    }
                }
            }
        }
        snapshot.active.forEach { (id, notification) ->
            if (id != snapshot.foregroundId && (changed == null || changed == id)) notifySafely(id, notification)
        }
        renderSummary(snapshot)
    }

    private fun renderSummary(snapshot: DownloadNotificationSnapshot<Notification>) {
        try {
            if (!snapshot.showSummary) {
                if (lastSummaryCount != snapshot.active.size) manager.cancel(summaryId)
                lastSummaryCount = snapshot.active.size
                return
            }
            val now = clock()
            // Android drops updates from apps that post too often; speed in the summary only needs a slow refresh.
            if (snapshot.active.size == lastSummaryCount && now - lastSummaryAt < SUMMARY_INTERVAL_MS) return
            lastSummaryAt = now
            lastSummaryCount = snapshot.active.size
            val totalSpeed = snapshot.active.keys.sumOf { speeds[it] ?: 0L }
            manager.notify(summaryId, summary(snapshot.active.size, snapshot.totalCount, totalSpeed))
        } catch (_: SecurityException) {
            // Android can hide notifications if the user declined permission.
        }
    }

    private fun postFinal(
        id: Int,
        notification: Notification,
    ) {
        val finalId = DownloadNotificationId.finalFor(id)
        if (notification.channelId == DownloadService.COMPLETED_CHANNEL) cancelSafely(finalId)
        notifySafely(finalId, notification)
    }

    private fun notifySafely(
        id: Int,
        notification: Notification,
    ) {
        try {
            manager.notify(id, notification)
        } catch (_: SecurityException) {
            // Android can hide notifications if the user declined permission.
        }
    }

    private fun cancelSafely(id: Int) {
        try {
            manager.cancel(id)
        } catch (_: SecurityException) {
            // Android can hide notifications if the user declined permission.
        }
    }

    private companion object {
        const val SUMMARY_INTERVAL_MS = 1_000L
    }
}
