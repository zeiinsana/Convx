package com.convx.music.client.desktop

import com.convx.music.playback.AudioStreamResolver
import com.convx.music.playback.PlaybackAudioStream
import com.convx.music.playback.PlaybackPhase
import com.convx.music.playback.PlaybackRepeatMode
import com.convx.music.playback.PlaybackRequestTrack
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopPlaybackControllerTest {
    private val failingResolver = object : AudioStreamResolver {
        override suspend fun resolve(track: PlaybackRequestTrack): Result<PlaybackAudioStream> =
            Result.failure(IllegalStateException("no network in tests"))
    }

    private fun track(id: String) = PlaybackRequestTrack(
        providerId = "youtube_music",
        id = id,
        title = "Song $id",
        artists = listOf("Artist"),
    )

    /** ffmpegPath = null keeps these tests from ever opening an audio device or spawning a process. */
    private fun controller() = DesktopPlaybackController(failingResolver, ffmpegPath = null)

    private fun DesktopPlaybackController.ids() = queueSnapshot.value.entries.map { it.id }

    @Test
    fun updateQueueAndAppendKeepOrder() {
        val c = controller()
        c.updateQueue(listOf(track("a"), track("b")))
        c.appendQueue(listOf(track("c")))
        assertEquals(listOf("a", "b", "c"), c.ids())
        assertEquals(-1, c.queueSnapshot.value.currentIndex)
        c.release()
    }

    @Test
    fun moveQueueItemReordersEntries() {
        val c = controller()
        c.updateQueue(listOf(track("a"), track("b"), track("c")))
        c.moveQueueItem(fromIndex = 0, toIndex = 2)
        assertEquals(listOf("b", "c", "a"), c.ids())
        c.release()
    }

    @Test
    fun removeQueueItemDropsEntry() {
        val c = controller()
        c.updateQueue(listOf(track("a"), track("b"), track("c")))
        c.removeQueueItem(1)
        assertEquals(listOf("a", "c"), c.ids())
        c.removeQueueItem(99) // out of range is ignored
        assertEquals(listOf("a", "c"), c.ids())
        c.release()
    }

    @Test
    fun repeatAndShuffleArePublished() {
        val c = controller()
        c.setRepeatMode(PlaybackRepeatMode.ALL)
        c.setShuffleEnabled(true)
        assertEquals(PlaybackRepeatMode.ALL, c.playbackSnapshot.value.repeatMode)
        assertTrue(c.playbackSnapshot.value.shuffleEnabled)
        c.release()
    }

    @Test
    fun missingFfmpegSurfacesAnErrorInsteadOfHanging() = runBlocking {
        val c = controller()
        c.playTrack(track("a"))
        val snapshot = withTimeout(5_000) { c.playbackSnapshot.first { it.errorMessage != null } }
        assertTrue(snapshot.errorMessage!!.contains("ffmpeg"))
        assertFalse(snapshot.isPlaying)
        assertEquals(PlaybackPhase.IDLE, snapshot.phase)
        assertNotNull(snapshot.track)
        c.release()
    }

    @Test
    fun resolverFailureSurfacesItsMessage() = runBlocking {
        // A (fake) ffmpeg path gets past the lookup, so the resolver's failure is what the user sees.
        val c = DesktopPlaybackController(failingResolver, ffmpegPath = "ffmpeg-not-actually-run")
        c.playTrack(track("a"))
        val snapshot = withTimeout(5_000) { c.playbackSnapshot.first { it.errorMessage != null } }
        assertEquals("no network in tests", snapshot.errorMessage)
        c.release()
    }
}
