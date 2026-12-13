package ru.skachay.app.download

import android.annotation.SuppressLint
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors

internal class IncompleteRangeTransferException(
    cause: IOException,
) : IOException("Range transfer failed after retries", cause)

class DirectDownloader(
    private val client: OkHttpClient = OkHttpClient(),
    private val retryDelay: (Long) -> Unit = { Thread.sleep(it) },
) {
    fun download(
        url: String,
        destination: File,
        connections: Int = 8,
        headers: Map<String, String> = emptyMap(),
        retries: Int = 2,
        onFirstByte: () -> Unit = {},
        onProgress: (Long, Long?) -> Unit = { _, _ -> },
    ): File {
        require(connections in 1..16)
        require(retries in 0..5)
        val parent = requireNotNull(destination.absoluteFile.parentFile)
        require(parent.isDirectory)
        // Fixed names next to the destination let a later attempt continue the finished ranges.
        val temporary = File(parent, destination.name + PART_SUFFIX)
        val journal = File(parent, destination.name + JOURNAL_SUFFIX)
        var keepPartial = false
        try {
            val progress = Progress(onProgress, onFirstByte)
            val probe =
                request(url, headers)
                    .header("Range", "bytes=0-0")
                    .header("Accept-Encoding", "identity")
                    .build()
            val info =
                retry(retries) {
                    client.newCall(probe).execute().use { response ->
                        if (response.code in setOf(400, 403, 405, 416, 501)) return@use null
                        if (!response.isSuccessful) throw HttpStatusException(response.code)
                        if (response.code == 206) {
                            val match = Regex("bytes 0-0/(\\d+)").matchEntire(response.header("Content-Range").orEmpty())
                            val size = match?.groupValues?.get(1)?.toLongOrNull()
                            val etag = response.header("ETag")?.takeUnless { it.startsWith("W/", true) }
                            size?.let { DirectDownloaderProbe(it, etag ?: response.header("Last-Modified"), etag) }
                        } else {
                            null
                        }
                    }
                }
            if (info != null) {
                ensureSpace(parent, info.size, copies = 1, existingBytesToReplace = temporary.length().coerceIn(0, info.size))
            }
            if (info == null || info.size < 2 || connections == 1) {
                journal.delete()
                downloadWhole(url, temporary, headers, progress, retries)
            } else {
                try {
                    // Without a validator a later attempt cannot prove the parts belong to the same file.
                    keepPartial = info.validator != null
                    downloadRanges(url, temporary, journal, info, connections, headers, progress, retries)
                } catch (error: IOException) {
                    if (Thread.currentThread().isInterrupted) throw error
                    if (error.cause !is UnusableRangeException) {
                        val status = (error.cause as? HttpStatusException)?.code
                        if (status != null && status in setOf(401, 403, 404, 410)) {
                            keepPartial = false
                            throw error
                        }
                        throw IncompleteRangeTransferException(error)
                    }
                    keepPartial = false
                    journal.delete()
                    downloadWhole(url, temporary, headers, progress, retries)
                }
            }
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            keepPartial = false
            return destination
        } finally {
            if (!keepPartial) {
                temporary.delete()
                journal.delete()
            }
        }
    }

    private fun request(
        url: String,
        headers: Map<String, String>,
    ): Request.Builder =
        Request
            .Builder()
            .url(url)
            .header("User-Agent", "Skachay/0.1 (Android; https://github.com/donatefrost-cell/skachay-android)")
            .apply { headers.forEach { (name, value) -> header(name, value) } }

    private fun downloadWhole(
        url: String,
        destination: File,
        headers: Map<String, String>,
        progress: Progress,
        retries: Int,
    ) {
        val request = request(url, headers).header("Accept-Encoding", "identity").build()
        retry(retries) {
            client.newCall(request).execute().use { response ->
                if (response.code != 200) throw HttpStatusException(response.code)
                val body = response.body
                val expected = body.contentLength()
                if (expected >= 0) ensureSpace(destination.parentFile, expected, copies = 1, existingBytesToReplace = destination.length())
                progress.reset(expected.takeIf { it >= 0 })
                destination.outputStream().use { copy(body.byteStream(), it, progress) }
                if (expected >= 0 && destination.length() != expected) throw IOException("Incomplete response")
            }
        }
    }

    private fun downloadRanges(
        url: String,
        destination: File,
        journalFile: File,
        info: DirectDownloaderProbe,
        connections: Int,
        headers: Map<String, String>,
        progress: Progress,
        retries: Int,
    ) {
        val size = info.size
        val resumed = RangeJournal.read(journalFile, info).takeIf { destination.length() == size }
        val journal = resumed ?: RangeJournal.create(journalFile, info, connections)
        if (resumed == null) RandomAccessFile(destination, "rw").use { it.setLength(size) }
        val segments = rangeSegments(size, journal.connections)
        val pending = segments.indices.filter { it !in journal.completed }
        val executor = Executors.newFixedThreadPool(minOf(connections, pending.size).coerceAtLeast(1))
        try {
            progress.reset(size, alreadyDone = journal.completed.sumOf { segments[it].last - segments[it].first + 1 })
            val tasks =
                pending.map { index ->
                    val start = segments[index].first
                    val end = segments[index].last
                    Callable {
                        var offset = start
                        retry(retries) {
                            if (offset > start && info.validator == null) {
                                throw IOException("Cannot safely resume this range")
                            }
                            if (offset > end) throw UnusableRangeException("Range framing did not complete")
                            val request =
                                request(url, headers)
                                    .header("Range", "bytes=$offset-$end")
                                    .header("Accept-Encoding", "identity")
                                    .apply { info.validator?.let { header("If-Range", it) } }
                                    .build()
                            client.newCall(request).execute().use { response ->
                                if (response.code >= 400) throw HttpStatusException(response.code)
                                val expectedRange = "bytes $offset-$end/$size"
                                if (response.code != 206 || response.header("Content-Range") != expectedRange) {
                                    throw UnusableRangeException("Invalid range response")
                                }
                                val receivedEtag = response.header("ETag")
                                if (info.etag != null && receivedEtag != null && info.etag != receivedEtag) {
                                    throw UnusableRangeException("Resource changed")
                                }
                                val body = response.body
                                val declaredLength = body.contentLength()
                                if (declaredLength >= 0 && declaredLength != end - offset + 1) {
                                    throw UnusableRangeException("Invalid range length")
                                }
                                val input = body.byteStream()
                                val buffer = ByteArray(32 * 1024)
                                RandomAccessFile(destination, "rw").use { output ->
                                    output.seek(offset)
                                    while (offset <= end) {
                                        val read = input.read(buffer, 0, minOf(buffer.size.toLong(), end - offset + 1).toInt())
                                        if (read < 0) throw IOException("Incomplete range")
                                        output.write(buffer, 0, read)
                                        offset += read
                                        progress.advance(read)
                                    }
                                    if (declaredLength < 0 && input.read() != -1) throw UnusableRangeException("Unexpected range data")
                                    output.channel.force(false)
                                }
                            }
                        }
                        journal.markDone(index)
                    }
                }
            val results = executor.invokeAll(tasks)
            for (result in results) {
                try {
                    result.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw IOException("Range request failed", e.cause)
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    internal class HttpStatusException(
        val code: Int,
    ) : IOException("HTTP $code")

    private class UnusableRangeException(
        message: String,
    ) : IOException(message)

    private fun <T> retry(
        retries: Int,
        operation: () -> T,
    ): T {
        var attempt = 0
        while (true) {
            try {
                return operation()
            } catch (error: IOException) {
                val retryableStatus = error !is HttpStatusException || error.code == 408 || error.code == 429 || error.code in 500..599
                if (attempt >= retries || error is UnusableRangeException || !retryableStatus ||
                    Thread.currentThread().isInterrupted
                ) {
                    throw error
                }
                try {
                    retryDelay(250L shl attempt)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Download interrupted").apply { initCause(interrupted) }
                }
                attempt++
            }
        }
    }

    private fun copy(
        input: InputStream,
        output: OutputStream,
        progress: Progress,
    ) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            progress.advance(read)
        }
    }

    private class Progress(
        private val listener: (Long, Long?) -> Unit,
        private val firstByte: () -> Unit,
    ) {
        private var current = 0L
        private var reported = 0L
        private var total: Long? = null
        private var sawFirstByte = false

        /** Starts counting again; a retry or fallback must not freeze the bar at the old high mark. */
        @Synchronized
        fun reset(
            size: Long?,
            alreadyDone: Long = 0,
        ) {
            current = alreadyDone
            reported = alreadyDone
            total = size
            sawFirstByte = false
            if (alreadyDone > 0) listener(current, total)
        }

        @Synchronized
        fun advance(bytes: Int) {
            current += bytes
            if (!sawFirstByte) {
                sawFirstByte = true
                firstByte()
            }
            if (current >= reported) {
                reported = current
                listener(current, total)
            }
        }
    }
}

/**
 * Records which ranges of a `.part` file are complete, so another attempt fetches only the rest. It is trusted only
 * while the server reports the same size and validator.
 */
private class RangeJournal private constructor(
    private val file: File?,
    val connections: Int,
    val completed: Set<Int>,
) {
    @Synchronized
    fun markDone(index: Int) {
        file?.appendText("$index\n")
    }

    companion object {
        private const val VERSION = "v1"

        fun create(
            file: File,
            info: DirectDownloaderProbe,
            connections: Int,
        ): RangeJournal {
            // Many CDNs (Instagram among them) send no ETag or Last-Modified. Ranges still work, but without a
            // validator a later attempt cannot prove the parts belong to the same file, so nothing is written down.
            val validator = info.validator
            if (validator == null) {
                file.delete()
                return RangeJournal(null, connections, emptySet())
            }
            file.writeText("$VERSION ${info.size} $connections ${encode(validator)}\n")
            return RangeJournal(file, connections, emptySet())
        }

        fun read(
            file: File,
            info: DirectDownloaderProbe,
        ): RangeJournal? {
            val validator = info.validator ?: return null
            val lines = runCatching { file.readLines() }.getOrNull() ?: return null
            val header = lines.firstOrNull()?.split(' ') ?: return null
            if (header.size != 4 || header[0] != VERSION) return null
            if (header[1].toLongOrNull() != info.size || header[3] != encode(validator)) return null
            val connections = header[2].toIntOrNull()?.takeIf { it in 1..16 } ?: return null
            val count = rangeSegments(info.size, connections).size
            val completed =
                lines
                    .drop(1)
                    .mapNotNull { it.trim().toIntOrNull() }
                    .filter { it in 0 until count }
                    .toSet()
            return RangeJournal(file, connections, completed)
        }

        private fun encode(value: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
    }
}

internal object DownloadSpacePolicy {
    // Use the currently available space; do not clear other apps' caches for a download.
    @SuppressLint("UsableSpace")
    fun availableBytes(directory: File): Long = directory.usableSpace

    fun hasEnough(
        availableBytes: Long,
        expectedBytes: Long,
        copies: Int,
        existingBytesToReplace: Long = 0,
    ): Boolean {
        if (availableBytes < 0 || expectedBytes < 0 || copies < 1 || copies > 2 || existingBytesToReplace < 0) return false
        if (expectedBytes > Long.MAX_VALUE / copies) return false
        val required = expectedBytes * copies
        val usable = availableBytes.coerceAtLeast(0)
        val capacity = if (Long.MAX_VALUE - usable < existingBytesToReplace) Long.MAX_VALUE else usable + existingBytesToReplace
        return required <= capacity
    }
}

private fun ensureSpace(
    directory: File?,
    expectedBytes: Long,
    copies: Int,
    existingBytesToReplace: Long,
) {
    val available = directory?.let(DownloadSpacePolicy::availableBytes) ?: 0L
    if (!DownloadSpacePolicy.hasEnough(available, expectedBytes, copies, existingBytesToReplace)) {
        throw IOException("Not enough free storage for download")
    }
}

internal fun rangeSegments(
    size: Long,
    connections: Int,
    targetChunkBytes: Long = 8L * 1024 * 1024,
): List<LongRange> {
    require(size > 0)
    require(connections in 1..16)
    require(targetChunkBytes in 4L * 1024 * 1024..10L * 1024 * 1024)
    val count =
        if (size <= targetChunkBytes) {
            minOf(size, connections.toLong()).toInt()
        } else {
            (((size - 1) / targetChunkBytes + 1).coerceAtMost(MAX_RANGE_PARTS.toLong())).toInt()
        }
    val quotient = size / count
    val remainder = size % count

    fun boundary(index: Int): Long = quotient * index + remainder * index / count
    return List(count) { index ->
        val first = boundary(index)
        val exclusiveEnd = boundary(index + 1)
        first until exclusiveEnd
    }
}

private const val MAX_RANGE_PARTS = 4_096
internal const val PART_SUFFIX = ".part"
internal const val JOURNAL_SUFFIX = ".ranges"

internal data class DirectDownloaderProbe(
    val size: Long,
    val validator: String?,
    val etag: String?,
)
