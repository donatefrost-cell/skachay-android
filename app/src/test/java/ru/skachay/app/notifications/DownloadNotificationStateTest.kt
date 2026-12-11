package ru.skachay.app.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadNotificationStateTest {
    @Test
    fun firstActiveDownloadOwnsTheForegroundNotification() {
        val state = DownloadNotificationState<String>()

        val snapshot = state.start(101, "first")

        assertEquals(101, snapshot.foregroundId)
        assertEquals(mapOf(101 to "first"), snapshot.active)
        assertEquals(1, snapshot.totalCount)
        assertFalse(snapshot.showSummary)
    }

    @Test
    fun duplicateActiveRequestDoesNotReplaceItsNotification() {
        val state = DownloadNotificationState<String>()
        state.start(101, "first request")

        val duplicate = state.startIfAbsent(101, "duplicate request")

        assertNull(duplicate)
        assertEquals("first request", state.currentSnapshot().active[101])
    }

    @Test
    fun parallelDownloadsKeepOneForegroundAndNeedOneSummary() {
        val state = DownloadNotificationState<String>()
        state.start(101, "first")

        val snapshot = state.start(202, "second")

        assertEquals(101, snapshot.foregroundId)
        assertEquals(mapOf(101 to "first", 202 to "second"), snapshot.active)
        assertEquals(2, snapshot.totalCount)
        assertTrue(snapshot.showSummary)
    }

    @Test
    fun progressReplacesTheCurrentPayloadWithoutChangingItsId() {
        val state = DownloadNotificationState<String>()
        state.start(101, "0%")

        val snapshot = state.update(101, "64%")

        assertEquals(101, snapshot.foregroundId)
        assertEquals("64%", snapshot.active[101])
    }

    @Test
    fun completingForegroundPromotesAnotherActiveDownloadAndKeepsFinalPayload() {
        val state = DownloadNotificationState<String>()
        state.start(101, "first progress")
        state.start(202, "second progress")

        val snapshot = state.complete(101, "first done")

        assertTrue(snapshot.foregroundReleased)
        assertEquals(101, snapshot.released)
        assertEquals(202, snapshot.foregroundId)
        assertEquals("first done", snapshot.completed?.second)
        assertEquals(mapOf(202 to "second progress"), snapshot.active)
        assertEquals(2, snapshot.totalCount)
        assertFalse(snapshot.showSummary)
    }

    @Test
    fun completingLastDownloadDetachesForegroundAndLeavesFinalNotification() {
        val state = DownloadNotificationState<String>()
        state.start(101, "progress")

        val snapshot = state.complete(101, "done")

        assertTrue(snapshot.foregroundReleased)
        assertEquals(101, snapshot.released)
        assertNull(snapshot.foregroundId)
        assertEquals("done", snapshot.completed?.second)
        assertTrue(snapshot.active.isEmpty())
        assertFalse(snapshot.showSummary)
    }

    @Test
    fun discardedDuplicateDoesNotLeaveACompletionNotification() {
        val state = DownloadNotificationState<String>()
        state.start(101, "first")
        state.start(202, "duplicate")

        val snapshot = state.discard(202)

        assertFalse(snapshot.foregroundReleased)
        assertEquals(202, snapshot.released)
        assertEquals(101, snapshot.foregroundId)
        assertEquals(mapOf(101 to "first"), snapshot.active)
        assertNull(snapshot.completed)
        assertFalse(snapshot.showSummary)
    }

    @Test
    fun completingABackgroundRowReleasesOnlyThatRow() {
        val state = DownloadNotificationState<String>()
        state.start(101, "first")
        state.start(202, "second")

        val snapshot = state.complete(202, "second done")

        assertFalse(snapshot.foregroundReleased)
        assertEquals(202, snapshot.released)
        assertEquals(101, snapshot.foregroundId)
        assertEquals(202 to "second done", snapshot.completed)
    }

    @Test
    fun progressUpdatesDoNotReleaseAnyRow() {
        val state = DownloadNotificationState<String>()
        state.start(101, "0%")

        val snapshot = state.update(101, "50%")

        assertNull(snapshot.released)
        assertFalse(snapshot.foregroundReleased)
        assertEquals(101, snapshot.changed)
    }

    @Test
    fun finalRowsUseTheirOwnIdsSoTheSystemCannotOverwriteThem() {
        val ids = (0 until 2_000).map { DownloadNotificationId.from("request-$it") }
        val finals = ids.map(DownloadNotificationId::finalFor)

        ids.zip(finals).forEach { (id, final) ->
            assertNotEquals(id, final)
            assertEquals(final, DownloadNotificationId.finalFor(id))
            assertTrue(final > DownloadNotificationId.MAX_DOWNLOAD_ID)
            assertNotEquals(Int.MAX_VALUE, final)
        }
        assertTrue(finals.none { it in ids })
        assertNotEquals(Int.MAX_VALUE, DownloadNotificationId.finalFor(DownloadNotificationId.MAX_DOWNLOAD_ID))
    }

    @Test
    fun stableIdsDependOnRequestAndAvoidSummaryId() {
        val first = DownloadNotificationId.from("youtube|video-1|720p")

        assertEquals(first, DownloadNotificationId.from("youtube|video-1|720p"))
        assertNotEquals(first, DownloadNotificationId.from("youtube|video-1|1080p"))
        assertTrue(first > 1)
        assertTrue(first < DownloadNotificationId.MAX_DOWNLOAD_ID)
    }
}
