package ru.skachay.app.notifications

import java.nio.ByteBuffer
import java.security.MessageDigest

internal data class DownloadNotificationSnapshot<T>(
    val foregroundId: Int?,
    val active: Map<Int, T>,
    val totalCount: Int,
    /** The row that left the active set; its progress notification must be withdrawn. */
    val released: Int? = null,
    /** The released row was the one the system posts for the foreground service. */
    val foregroundReleased: Boolean = false,
    val completed: Pair<Int, T>? = null,
    /** Only this row changed; other rows need not be posted again. */
    val changed: Int? = null,
) {
    val showSummary: Boolean get() = active.size > 1
}

/** Keeps the foreground row and per-download rows on the same stable notification IDs. */
internal class DownloadNotificationState<T> {
    private val active = linkedMapOf<Int, T>()
    private var foregroundId: Int? = null
    private var totalCount = 0

    @Synchronized
    fun start(
        id: Int,
        notification: T,
    ): DownloadNotificationSnapshot<T> = startIfAbsent(id, notification) ?: currentSnapshot()

    @Synchronized
    fun startIfAbsent(
        id: Int,
        notification: T,
    ): DownloadNotificationSnapshot<T>? {
        if (id in active) return null
        active[id] = notification
        totalCount++
        if (foregroundId == null) foregroundId = id
        return currentSnapshot()
    }

    @Synchronized
    fun update(
        id: Int,
        notification: T,
    ): DownloadNotificationSnapshot<T> {
        if (id !in active) return currentSnapshot()
        active[id] = notification
        return currentSnapshot(changed = id)
    }

    @Synchronized
    fun complete(
        id: Int,
        notification: T,
    ): DownloadNotificationSnapshot<T> {
        if (active.remove(id) == null) return currentSnapshot(completed = id to notification)
        val wasForeground = foregroundId == id
        if (wasForeground) foregroundId = active.keys.firstOrNull()
        return currentSnapshot(released = id, foregroundReleased = wasForeground, completed = id to notification)
    }

    @Synchronized
    fun discard(id: Int): DownloadNotificationSnapshot<T> {
        if (active.remove(id) == null) return currentSnapshot()
        val wasForeground = foregroundId == id
        if (wasForeground) foregroundId = active.keys.firstOrNull()
        return currentSnapshot(released = id, foregroundReleased = wasForeground)
    }

    @Synchronized
    fun contains(id: Int): Boolean = id in active

    @Synchronized
    fun currentSnapshot(
        released: Int? = null,
        foregroundReleased: Boolean = false,
        completed: Pair<Int, T>? = null,
        changed: Int? = null,
    ): DownloadNotificationSnapshot<T> =
        DownloadNotificationSnapshot(
            foregroundId = foregroundId,
            active = active.toMap(),
            totalCount = totalCount,
            released = released,
            foregroundReleased = foregroundReleased,
            completed = completed,
            changed = changed,
        )
}

internal object DownloadNotificationId {
    const val MAX_DOWNLOAD_ID = 0x3FFF_FFFF
    private const val FINAL_BASE = 0x4000_0000

    fun from(identity: String): Int {
        val bytes = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        val candidate = ByteBuffer.wrap(bytes, 0, Int.SIZE_BYTES).int and MAX_DOWNLOAD_ID
        return candidate.coerceAtLeast(2)
    }

    /**
     * The finished, failed or "already saved" row of a request. It never shares an ID with the progress row, because
     * Android posts the foreground service's progress row asynchronously and a late post would overwrite the result.
     */
    fun finalFor(id: Int): Int = FINAL_BASE + id.coerceIn(2, MAX_DOWNLOAD_ID) - 1
}
