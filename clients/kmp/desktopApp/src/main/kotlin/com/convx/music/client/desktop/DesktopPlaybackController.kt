package com.convx.music.client.desktop

import com.convx.music.playback.AudioStreamResolver
import com.convx.music.playback.PlaybackAudioStream
import com.convx.music.playback.PlaybackController
import com.convx.music.playback.PlaybackPhase
import com.convx.music.playback.PlaybackQueueEntry
import com.convx.music.playback.PlaybackQueuePolicy
import com.convx.music.playback.PlaybackQueueSnapshot
import com.convx.music.playback.PlaybackRepeatMode
import com.convx.music.playback.PlaybackRequestTrack
import com.convx.music.playback.PlaybackSnapshot
import com.convx.music.playback.PlaybackTrackSnapshot
import com.convx.music.playback.shouldPauseOnToggle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine

/**
 * Windows playback adapter.
 *
 * Provider streams (Opus/WebM or fragmented AAC) are decoded by an ffmpeg child process into raw
 * 16-bit stereo PCM, which is written to the system mixer through javax.sound. That avoids the
 * codecs JavaFX Media refuses, needs no temporary files, and starts sound as soon as the first
 * bytes arrive. Seeking restarts ffmpeg at the requested offset.
 *
 * Not implemented in this alpha: crossfade, AutoMix, equalizer, sleep timer, volume.
 */
class DesktopPlaybackController(
    private val streamResolver: AudioStreamResolver,
    private val ffmpegPath: String? = FfmpegLocator.find(),
) : PlaybackController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Guards every field below; audio threads and the UI thread both mutate them. */
    private val lock = Any()
    private var tracks: List<PlaybackRequestTrack> = emptyList()
    private var index = -1
    private var repeatMode = PlaybackRepeatMode.OFF
    private var shuffleEnabled = false
    private var playWhenReady = false
    private var session: Session? = null
    private var lastError: String? = null

    private val snapshotFlow = MutableStateFlow(PlaybackSnapshot.EMPTY)
    private val queueFlow = MutableStateFlow(PlaybackQueueSnapshot.EMPTY)

    override val playbackSnapshot: StateFlow<PlaybackSnapshot> = snapshotFlow.asStateFlow()
    override val queueSnapshot: StateFlow<PlaybackQueueSnapshot> = queueFlow.asStateFlow()

    // ---- transport -----------------------------------------------------------------------------

    override fun togglePlayPause() {
        synchronized(lock) {
            if (snapshotFlow.value.shouldPauseOnToggle()) pauseLocked() else playLocked()
        }
    }

    override fun play() {
        synchronized(lock) { playLocked() }
    }

    override fun pause() {
        synchronized(lock) { pauseLocked() }
    }

    override fun seekTo(positionMs: Long) {
        synchronized(lock) {
            val current = session ?: return
            val duration = current.durationMs
            val target = if (duration != null && duration > 0) {
                positionMs.coerceIn(0L, duration)
            } else {
                positionMs.coerceAtLeast(0L)
            }
            startLocked(target)
        }
    }

    override fun requestSkip(forward: Boolean) {
        synchronized(lock) {
            if (index !in tracks.indices) return
            if (!forward && (session?.positionMs ?: 0L) > RESTART_THRESHOLD_MS) {
                startLocked(0L)
                return
            }
            val next = PlaybackQueuePolicy.nextIndex(index, tracks.size, forward, repeatMode, shuffleEnabled)
                ?: return
            index = next
            playWhenReady = true
            startLocked(0L)
        }
    }

    override fun setRepeatMode(mode: PlaybackRepeatMode) {
        synchronized(lock) {
            repeatMode = mode
            publishLocked()
        }
    }

    override fun setShuffleEnabled(enabled: Boolean) {
        synchronized(lock) {
            shuffleEnabled = enabled
            publishLocked()
        }
    }

    // ---- queue ---------------------------------------------------------------------------------

    override fun updateQueue(tracks: List<PlaybackRequestTrack>) {
        synchronized(lock) {
            val current = this.tracks.getOrNull(index)
            this.tracks = tracks
            val newIndex = current?.let { c ->
                tracks.indexOfFirst { it.id == c.id && it.providerId == c.providerId }
            } ?: -1
            if (newIndex < 0) {
                stopLocked()
            } else {
                index = newIndex
            }
            publishQueueLocked()
            publishLocked()
        }
    }

    override fun appendQueue(tracks: List<PlaybackRequestTrack>) {
        synchronized(lock) {
            this.tracks = this.tracks + tracks
            publishQueueLocked()
            publishLocked()
        }
    }

    override fun playTrack(track: PlaybackRequestTrack) {
        synchronized(lock) {
            tracks = listOf(track)
            index = 0
            playWhenReady = true
            publishQueueLocked()
            startLocked(0L)
        }
    }

    override fun playQueueItem(index: Int) {
        synchronized(lock) {
            if (index !in tracks.indices) return
            this.index = index
            playWhenReady = true
            publishQueueLocked()
            startLocked(0L)
        }
    }

    override fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        synchronized(lock) {
            if (fromIndex !in tracks.indices || toIndex !in tracks.indices || fromIndex == toIndex) return
            val reordered = tracks.toMutableList()
            reordered.add(toIndex, reordered.removeAt(fromIndex))
            tracks = reordered
            index = when {
                index == fromIndex -> toIndex
                fromIndex < index && toIndex >= index -> index - 1
                fromIndex > index && toIndex <= index -> index + 1
                else -> index
            }
            publishQueueLocked()
            publishLocked()
        }
    }

    override fun removeQueueItem(index: Int) {
        synchronized(lock) {
            if (index !in tracks.indices) return
            val removed = tracks.toMutableList().apply { removeAt(index) }
            tracks = removed
            when {
                index == this.index && removed.isEmpty() -> stopLocked()
                index == this.index -> {
                    // The next song slides into the removed slot and takes over playback.
                    this.index = index.coerceAtMost(removed.lastIndex)
                    startLocked(0L)
                }
                index < this.index -> this.index -= 1
            }
            publishQueueLocked()
            publishLocked()
        }
    }

    override fun removeQueueItemsAfterCurrent() {
        synchronized(lock) {
            if (index !in tracks.indices) return
            tracks = tracks.take(index + 1)
            publishQueueLocked()
            publishLocked()
        }
    }

    override fun release() {
        synchronized(lock) {
            session?.close()
            session = null
        }
        scope.cancel()
    }

    // ---- internals (call with `lock` held unless noted) ------------------------------------

    private fun playLocked() {
        playWhenReady = true
        val current = session
        if (current == null || current.closed || current.ended) {
            if (index in tracks.indices) startLocked(0L)
            return
        }
        current.paused = false
        current.line?.start()
        publishLocked()
    }

    private fun pauseLocked() {
        playWhenReady = false
        session?.let {
            it.paused = true
            it.line?.stop()
        }
        publishLocked()
    }

    private fun stopLocked() {
        session?.close()
        session = null
        index = -1
        playWhenReady = false
        lastError = null
        publishLocked()
    }

    /** Replaces the running session with one for the current index, starting at [startMs]. */
    private fun startLocked(startMs: Long) {
        val previous = session
        previous?.close()

        val track = tracks.getOrNull(index)
        if (track == null) {
            session = null
            publishLocked()
            return
        }

        lastError = null
        // Re-seeking inside the same track reuses the resolved URL instead of asking the provider again.
        val reusableStream = previous?.takeIf { it.track == track }?.stream
        val next = Session(track, startMs, reusableStream, startPaused = !playWhenReady)
        session = next
        publishLocked()
        next.job = scope.launch(Dispatchers.IO) {
            try {
                runSession(next)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                fail(next, error.message ?: error::class.simpleName ?: "Playback failed.")
            } finally {
                next.close()
            }
        }
    }

    private fun publishQueueLocked() {
        queueFlow.value = PlaybackQueueSnapshot(
            entries = tracks.map {
                PlaybackQueueEntry(
                    id = it.id,
                    title = it.title,
                    artists = it.artists,
                    artworkUrl = it.artworkUrl,
                    providerId = it.providerId,
                    durationMs = it.durationMs,
                    origin = it.queueOrigin,
                )
            },
            currentIndex = index,
        )
    }

    private fun publishLocked() {
        val current = session
        val track = tracks.getOrNull(index)
        val phase = when {
            track == null || current == null -> PlaybackPhase.IDLE
            current.ended -> PlaybackPhase.ENDED
            current.closed -> PlaybackPhase.IDLE
            current.ready -> PlaybackPhase.READY
            else -> PlaybackPhase.BUFFERING
        }
        val hasNext = index in tracks.indices &&
            (index < tracks.lastIndex || repeatMode == PlaybackRepeatMode.ALL || (shuffleEnabled && tracks.size > 1))
        val hasPrevious = index > 0 || repeatMode == PlaybackRepeatMode.ALL
        snapshotFlow.value = PlaybackSnapshot(
            track = track?.let {
                PlaybackTrackSnapshot(
                    id = it.id,
                    title = it.title,
                    artists = it.artists,
                    providerId = it.providerId,
                    artworkUrl = it.artworkUrl,
                )
            },
            phase = phase,
            playWhenReady = playWhenReady,
            isPlaying = current != null && phase == PlaybackPhase.READY && !current.paused,
            positionMs = current?.positionMs ?: 0L,
            durationMs = current?.durationMs ?: track?.durationMs,
            mediaItemIndex = index,
            mediaItemCount = tracks.size,
            repeatMode = repeatMode,
            shuffleEnabled = shuffleEnabled,
            canSkipPrevious = hasPrevious,
            canSkipNext = hasNext,
            errorMessage = lastError,
        )
    }

    private fun fail(failed: Session, message: String) {
        synchronized(lock) {
            if (session !== failed) return
            failed.close()
            playWhenReady = false
            lastError = message
            publishLocked()
        }
    }

    private fun onTrackEnded(finished: Session) {
        synchronized(lock) {
            if (session !== finished) return
            if (repeatMode == PlaybackRepeatMode.ONE) {
                startLocked(0L)
                return
            }
            val next = PlaybackQueuePolicy.nextIndex(index, tracks.size, true, repeatMode, shuffleEnabled)
            if (next == null) {
                finished.ended = true
                playWhenReady = false
                publishLocked()
            } else {
                index = next
                startLocked(0L)
            }
        }
    }

    private fun onProgress(current: Session) {
        synchronized(lock) {
            if (session === current) publishLocked()
        }
    }

    /** Runs on an IO thread for the lifetime of one track; every blocking call here is interruptible by close(). */
    private suspend fun runSession(current: Session) {
        val ffmpeg = ffmpegPath ?: return fail(
            current,
            "ffmpeg was not found. Put ffmpeg.exe next to Convx, set CONVX_FFMPEG, or add it to PATH.",
        )

        val stream = current.stream
            ?: streamResolver.resolve(current.track).getOrElse { error ->
                return fail(current, error.message ?: "Unable to resolve a playable stream for this track.")
            }
        current.stream = stream
        current.durationMs = current.track.durationMs ?: stream.durationMs
        if (current.closed) return

        val command = buildList {
            add(ffmpeg)
            addAll(listOf("-hide_banner", "-nostdin", "-loglevel", "error"))
            addAll(listOf("-user_agent", USER_AGENT))
            addAll(listOf("-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "5"))
            if (current.startMs > 0L) {
                addAll(listOf("-ss", String.format(Locale.ROOT, "%.3f", current.startMs / 1000.0)))
            }
            addAll(listOf("-i", stream.url))
            addAll(listOf("-vn", "-sn", "-f", "s16le", "-acodec", "pcm_s16le"))
            addAll(listOf("-ac", CHANNELS.toString(), "-ar", SAMPLE_RATE.toString(), "pipe:1"))
        }
        val process = ProcessBuilder(command).start()
        current.process = process

        // ffmpeg's own diagnostics are the only useful error text; keep the first few lines.
        val diagnostics = ConcurrentLinkedQueue<String>()
        Thread {
            runCatching {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { if (diagnostics.size < MAX_DIAGNOSTIC_LINES) diagnostics.add(it) }
                }
            }
        }.apply {
            isDaemon = true
            name = "convx-ffmpeg-stderr"
            start()
        }

        val format = AudioFormat(SAMPLE_RATE.toFloat(), 16, CHANNELS, true, false)
        val line = AudioSystem.getSourceDataLine(format)
        line.open(format, BYTES_PER_SECOND / 2)
        current.line = line
        if (current.closed) return
        if (!current.paused) line.start()

        val buffer = ByteArray(CHUNK_BYTES)
        var totalBytes = 0L
        var lastPublishNanos = 0L
        val input = process.inputStream

        while (!current.closed) {
            val read = input.read(buffer)
            if (read < 0) break
            totalBytes += read

            var offset = 0
            while (offset < read && !current.closed) {
                while (current.paused && !current.closed) delay(PAUSE_POLL_MS)
                if (current.closed) break
                offset += line.write(buffer, offset, read - offset)
            }

            if (!current.ready) current.ready = true
            current.positionMs = current.startMs + line.longFramePosition * 1000L / SAMPLE_RATE
            val now = System.nanoTime()
            if (now - lastPublishNanos > PUBLISH_INTERVAL_NANOS) {
                lastPublishNanos = now
                onProgress(current)
            }
        }
        if (current.closed) return

        if (totalBytes == 0L) {
            return fail(current, diagnostics.firstOrNull() ?: "ffmpeg produced no audio for this stream.")
        }

        // Let the mixer finish what is already buffered. line.drain() would hang if paused, so poll instead.
        val writtenFrames = totalBytes / (CHANNELS * 2)
        var lastFrame = -1L
        var stalledSinceNanos = System.nanoTime()
        while (!current.closed && line.longFramePosition < writtenFrames) {
            current.positionMs = current.startMs + line.longFramePosition * 1000L / SAMPLE_RATE
            onProgress(current)
            if (line.longFramePosition != lastFrame || current.paused) {
                lastFrame = line.longFramePosition
                stalledSinceNanos = System.nanoTime()
            } else if (System.nanoTime() - stalledSinceNanos > DRAIN_STALL_NANOS) {
                break
            }
            delay(DRAIN_POLL_MS)
        }
        if (!current.closed) {
            current.positionMs = current.durationMs ?: current.positionMs
            onTrackEnded(current)
        }
    }

    /** One track's playback: the resolved stream, the ffmpeg process and the audio line. */
    private class Session(
        val track: PlaybackRequestTrack,
        val startMs: Long,
        @Volatile var stream: PlaybackAudioStream?,
        startPaused: Boolean,
    ) {
        @Volatile var paused: Boolean = startPaused
        @Volatile var closed: Boolean = false
        @Volatile var ended: Boolean = false
        @Volatile var ready: Boolean = false
        @Volatile var positionMs: Long = startMs
        @Volatile var durationMs: Long? = track.durationMs
        @Volatile var process: Process? = null
        @Volatile var line: SourceDataLine? = null
        @Volatile var job: Job? = null

        /** Safe to call from any thread, any number of times; also unblocks a write stuck on a stopped line. */
        fun close() {
            closed = true
            job?.cancel()
            runCatching { process?.destroy() }
            line?.let { audioLine ->
                runCatching {
                    audioLine.stop()
                    audioLine.flush()
                    audioLine.close()
                }
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE = 44_100
        const val CHANNELS = 2
        const val BYTES_PER_SECOND = SAMPLE_RATE * CHANNELS * 2
        const val CHUNK_BYTES = 8_192
        const val RESTART_THRESHOLD_MS = 3_000L
        const val PAUSE_POLL_MS = 40L
        const val DRAIN_POLL_MS = 100L
        const val DRAIN_STALL_NANOS = 3_000_000_000L
        const val PUBLISH_INTERVAL_NANOS = 200_000_000L
        const val MAX_DIAGNOSTIC_LINES = 5
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    }
}
