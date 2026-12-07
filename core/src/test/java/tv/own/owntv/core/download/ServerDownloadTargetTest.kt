package tv.own.owntv.core.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerDownloadTargetTest {
    @Test
    fun roundTripRetainsDestinationAndTransferIdentity() {
        val original = ServerDownloadTarget("server-id", listOf("Library", "Shows", "Show", "Season 1"), "S01E03 - Pilot.mp4", "Series/Show/Season 1")
        val stored = original.store()
        assertTrue(isServerDownload(stored))
        assertEquals(original, ServerDownloadTarget.read(stored))
        assertFalse(isServerDownload("/storage/Films/Film.mp4"))
    }

    @Test
    fun serverErrorsNameTheirCause() {
        assertEquals(tv.own.owntv.core.R.string.download_server_auth_failed,
            DownloadDestination.messageOf(DownloadServer.Failure(tv.own.owntv.core.model.DownloadReason.HTTP_ERROR, 401)))
        assertEquals(tv.own.owntv.core.R.string.download_server_no_permission,
            DownloadDestination.messageOf(DownloadServer.Failure(tv.own.owntv.core.model.DownloadReason.FOLDER_UNAVAILABLE, 403)))
        assertEquals(tv.own.owntv.core.R.string.download_server_full,
            DownloadDestination.messageOf(DownloadServer.Failure(tv.own.owntv.core.model.DownloadReason.NO_SPACE, 507)))
        assertEquals(tv.own.owntv.core.R.string.sync_error_unreachable,
            DownloadDestination.messageOf(DownloadServer.Failure(tv.own.owntv.core.model.DownloadReason.CONNECTION_LOST)))
    }

    @Test
    fun rejectsDestinationsThatEscapeTheConfiguredRoot() {
        val original = ServerDownloadTarget("server-id", listOf(".."), "Film.mp4", "Movies")
        assertNull(ServerDownloadTarget.read(original.store()))
        assertNull(ServerDownloadTarget.read(original.copy(folders = emptyList(), fileName = "sub/Film.mp4").store()))
    }
}
