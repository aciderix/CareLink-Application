package com.example.audio

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.tanh

/**
 * Software PCM mixer for continuous multi-room monitoring.
 *
 * Each unmuted room pushes 16 kHz / 16-bit mono PCM chunks into its own bounded jitter queue so a
 * lagging Wi-Fi link never stalls other rooms. Unmuted streams are summed at unity gain (keeping
 * individual room volumes unchanged) with soft limiting only when combined peaks exceed 16-bit
 * headroom.
 */
class MultiRoomAudioMixer(
    private val context: Context,
    private val playerFactory: () -> AudioPlayerEngine = { AudioPlayerEngine(context, speaker = false, continuous = true) },
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    companion object {
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 512 // 32 ms at 16 kHz
        const val MAX_BUFFERED_SAMPLES = 6144 // 384 ms max jitter buffer per room

        /** Decodes little-endian 16-bit PCM bytes into signed samples. */
        fun decodePcm16(bytes: ByteArray): ShortArray {
            val count = bytes.size / 2
            return ShortArray(count) { i ->
                val lo = bytes[i * 2].toInt() and 0xFF
                val hi = bytes[i * 2 + 1].toInt()
                ((hi shl 8) or lo).toShort()
            }
        }

        /**
         * Sums [frames] at unity gain (`1.0x`) and encodes little-endian 16-bit PCM.
         * Single-room signals stay bit-exact; multi-room peaks above 28,000 are softly compressed
         * to avoid harsh digital wrap-around.
         */
        fun mixPcm16(frames: List<ShortArray>, sampleCount: Int): ByteArray {
            val out = ByteArray(sampleCount * 2)
            for (i in 0 until sampleCount) {
                var sum = 0
                for (frame in frames) {
                    if (i < frame.size) sum += frame[i].toInt()
                }
                val limited = softLimit(sum)
                out[i * 2] = (limited and 0xFF).toByte()
                out[i * 2 + 1] = ((limited shr 8) and 0xFF).toByte()
            }
            return out
        }

        internal fun softLimit(sample: Int): Int {
            val threshold = 28000
            val absVal = abs(sample)
            if (absVal <= threshold) return sample
            val headroom = Short.MAX_VALUE - threshold // 4767
            val excess = (absVal - threshold).toDouble() / headroom.toDouble()
            val compressed = threshold + (headroom * tanh(excess)).toInt()
            return if (sample >= 0) compressed.coerceAtMost(Short.MAX_VALUE.toInt())
            else (-compressed).coerceAtLeast(Short.MIN_VALUE.toInt())
        }
    }

    private class RoomBuffer {
        private val queue = ArrayDeque<Short>(MAX_BUFFERED_SAMPLES)

        @Synchronized
        fun push(samples: ShortArray) {
            if (samples.isEmpty()) return
            if (samples.size >= MAX_BUFFERED_SAMPLES) {
                queue.clear()
                val start = samples.size - MAX_BUFFERED_SAMPLES
                for (i in start until samples.size) queue.addLast(samples[i])
                return
            }
            while (queue.size + samples.size > MAX_BUFFERED_SAMPLES) {
                queue.removeFirst()
            }
            for (s in samples) queue.addLast(s)
        }

        @Synchronized
        fun drain(maxSamples: Int): ShortArray? {
            if (queue.isEmpty()) return null
            val n = minOf(maxSamples, queue.size)
            return ShortArray(n) { queue.removeFirst() }
        }

        @Synchronized
        fun size(): Int = queue.size

        @Synchronized
        fun clear() = queue.clear()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val buffers = ConcurrentHashMap<String, RoomBuffer>()
    private var mixerJob: Job? = null
    @Volatile private var paused = false
    @Volatile private var activePlayer: AudioPlayerEngine? = null
    var onStatusChanged: ((Boolean, String?) -> Unit)? = null

    @Synchronized
    fun start() {
        if (mixerJob?.isActive == true) return
        mixerJob = scope.launch {
            var player: AudioPlayerEngine? = null
            var lastTickMs = clockMs()
            var nextRetryMs = 0L
            try {
                while (isActive) {
                    if (paused || buffers.isEmpty()) {
                        if (player != null) {
                            runCatching { player.close() }
                            player = null
                            activePlayer = null
                            onStatusChanged?.invoke(false, null)
                        }
                        delay(40)
                        lastTickMs = clockMs()
                        continue
                    }

                    val hasAudio = buffers.values.any { it.size() > 0 }
                    if (!hasAudio) {
                        delay(16)
                        lastTickMs = clockMs()
                        continue
                    }

                    if (player == null) {
                        val now = clockMs()
                        if (now < nextRetryMs) {
                            delay(50)
                            continue
                        }
                        try {
                            val candidate = playerFactory()
                            candidate.onError = { msg ->
                                onStatusChanged?.invoke(false, msg)
                            }
                            candidate.start()
                            player = candidate
                            activePlayer = candidate
                            onStatusChanged?.invoke(true, null)
                        } catch (e: Exception) {
                            nextRetryMs = now + 2000L
                            onStatusChanged?.invoke(false, e.message ?: "Sortie audio indisponible")
                            delay(100)
                            continue
                        }
                    }

                    val frames = mutableListOf<ShortArray>()
                    var maxSamples = 0
                    for (buf in buffers.values) {
                        val drained = buf.drain(FRAME_SAMPLES)
                        if (drained != null && drained.isNotEmpty()) {
                            frames.add(drained)
                            if (drained.size > maxSamples) maxSamples = drained.size
                        }
                    }

                    if (maxSamples > 0) {
                        val mixed = mixPcm16(frames, maxSamples)
                        try {
                            player.writeAudio(mixed)
                        } catch (e: Exception) {
                            runCatching { player.close() }
                            player = null
                            activePlayer = null
                            nextRetryMs = clockMs() + 1500L
                            onStatusChanged?.invoke(false, e.message ?: "Lecture audio interrompue")
                        }
                    }

                    val frameDurationMs = (maxSamples * 1000L / SAMPLE_RATE).coerceIn(10L, 32L)
                    val elapsed = clockMs() - lastTickMs
                    val sleepMs = (frameDurationMs - elapsed).coerceAtLeast(4L)
                    delay(sleepMs)
                    lastTickMs = clockMs()
                }
            } finally {
                runCatching { player?.close() }
                activePlayer = null
                onStatusChanged?.invoke(false, null)
            }
        }
    }

    fun pushPacket(roomId: String, pcmBytes: ByteArray) {
        if (paused || pcmBytes.size < 2) return
        val samples = decodePcm16(pcmBytes)
        buffers.getOrPut(roomId) { RoomBuffer() }.push(samples)
    }

    fun removeRoom(roomId: String) {
        buffers.remove(roomId)?.clear()
    }

    fun setPaused(pause: Boolean) {
        paused = pause
        if (pause) {
            buffers.values.forEach { it.clear() }
            runCatching { activePlayer?.close() }
            activePlayer = null
        }
    }

    fun stop() {
        mixerJob?.cancel()
        mixerJob = null
        buffers.values.forEach { it.clear() }
        buffers.clear()
        runCatching { activePlayer?.close() }
        activePlayer = null
    }

    fun release() {
        stop()
        scope.cancel()
    }
}
