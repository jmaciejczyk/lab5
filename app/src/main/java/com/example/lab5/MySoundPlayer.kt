package com.example.lab5

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.media.SoundPool
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/* Low-latency audio player for pilka.mp3 (trimmed PCM + AudioTrack) and pre-prepared radosc.mp3 */

class MySoundPlayer(context: Context) {
    companion object {
        private const val HIT_TRACK_POOL_SIZE = 2
        private const val SILENCE_THRESHOLD_PCM16 = 450
        private const val PRE_ROLL_MS = 2
        private const val CODEC_TIMEOUT_US = 10_000L
    }

    private val appContext = context.applicationContext
    private val loaderExecutor = Executors.newSingleThreadExecutor()
    private val released = AtomicBoolean(false)

    private val audioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_GAME)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    // Fallback SoundPool ready immediately while low-latency trimmed PCM tracks prepare
    private val soundPool: SoundPool = SoundPool.Builder()
        .setMaxStreams(2)
        .setAudioAttributes(audioAttributes)
        .build()

    private var hitSoundId: Int = 0

    @Volatile
    private var isHitSoundLoaded = false

    private val hitTracksLock = Any()
    private var hitTracks: Array<AudioTrack>? = null
    private var nextHitTrackIndex = 0

    private val celebrationLock = Any()
    private var celebrationPlayer: MediaPlayer? = null
    private val celebrationPlaying = AtomicBoolean(false)

    init {
        soundPool.setOnLoadCompleteListener { _, sampleId, status ->
            if ((status == 0) && (sampleId == hitSoundId)) {
                isHitSoundLoaded = true
            }
        }
        hitSoundId = soundPool.load(appContext, R.raw.pilka, 1)

        loaderExecutor.execute {
            if (!released.get()) {
                prepareLowLatencyHitTracks()
            }
            if (!released.get()) {
                prepareCelebrationPlayer()
            }
        }
    }

    fun isCelebrationPlaying(): Boolean {
        return celebrationPlaying.get()
    }

    fun playHit(intensity: Float = 1.0f) {
        if (released.get() || celebrationPlaying.get()) return

        val volume = intensity.coerceIn(0.45f, 1.0f)

        val playedWithTrack = synchronized(hitTracksLock) {
            val tracks = hitTracks ?: return@synchronized false
            val track = tracks[nextHitTrackIndex % tracks.size]
            nextHitTrackIndex = (nextHitTrackIndex + 1) % tracks.size
            runCatching {
                track.stop()
                track.reloadStaticData()
                track.setVolume(volume)
                track.play()
                true
            }.getOrDefault(false)
        }

        if (!playedWithTrack && isHitSoundLoaded) {
            soundPool.play(hitSoundId, volume, volume, 1, 0, 1.0f)
        }
    }

    fun playCelebration() {
        if (released.get()) return

        stopHitTracks()

        synchronized(celebrationLock) {
            val player = celebrationPlayer ?: createPreparedCelebrationPlayer().also {
                celebrationPlayer = it
            } ?: return

            runCatching {
                if (player.isPlaying) {
                    player.pause()
                }
                player.seekTo(0)
                celebrationPlaying.set(true)
                player.start()
            }.onFailure {
                celebrationPlaying.set(false)
            }
        }
    }

    fun pause() {
        stopHitTracks()
        synchronized(celebrationLock) {
            celebrationPlayer?.let { player ->
                runCatching {
                    if (player.isPlaying) {
                        player.pause()
                        player.seekTo(0)
                    }
                }
            }
            celebrationPlaying.set(false)
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return

        loaderExecutor.shutdownNow()
        soundPool.release()

        synchronized(hitTracksLock) {
            hitTracks?.forEach { track ->
                runCatching {
                    track.stop()
                    track.release()
                }
            }
            hitTracks = null
        }

        synchronized(celebrationLock) {
            celebrationPlaying.set(false)
            celebrationPlayer?.let { player ->
                runCatching {
                    if (player.isPlaying) {
                        player.stop()
                    }
                    player.release()
                }
            }
            celebrationPlayer = null
        }
    }

    private fun stopHitTracks() {
        synchronized(hitTracksLock) {
            hitTracks?.forEach { track ->
                runCatching { track.stop() }
            }
        }
    }

    private fun prepareCelebrationPlayer() {
        synchronized(celebrationLock) {
            if (released.get() || celebrationPlayer != null) return
            celebrationPlayer = createPreparedCelebrationPlayer()
        }
    }

    private fun createPreparedCelebrationPlayer(): MediaPlayer? {
        val afd = runCatching { appContext.resources.openRawResourceFd(R.raw.radosc) }.getOrNull()
            ?: return null
        return try {
            MediaPlayer().apply {
                setAudioAttributes(audioAttributes)
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                setOnCompletionListener {
                    celebrationPlaying.set(false)
                }
                prepare()
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { afd.close() }
        }
    }

    private fun prepareLowLatencyHitTracks() {
        val decoded = decodeRawAudioToTrimmedPcm(R.raw.pilka) ?: return
        if (released.get() || decoded.pcmBytes.isEmpty()) return

        val channelMask = if (decoded.channelCount == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(decoded.sampleRate)
            .setChannelMask(channelMask)
            .build()

        val created = ArrayList<AudioTrack>(HIT_TRACK_POOL_SIZE)
        try {
            repeat(HIT_TRACK_POOL_SIZE) {
                val track = AudioTrack.Builder()
                    .setAudioAttributes(audioAttributes)
                    .setAudioFormat(audioFormat)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(decoded.pcmBytes.size)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()

                val written = track.write(decoded.pcmBytes, 0, decoded.pcmBytes.size)
                if (written <= 0) {
                    track.release()
                    throw IllegalStateException("Failed to write static PCM data")
                }
                created.add(track)
            }

            synchronized(hitTracksLock) {
                if (released.get()) {
                    created.forEach { it.release() }
                } else {
                    hitTracks = created.toTypedArray()
                }
            }
        } catch (_: Exception) {
            created.forEach { runCatching { it.release() } }
        }
    }

    private class DecodedPcm(
        val pcmBytes: ByteArray,
        val sampleRate: Int,
        val channelCount: Int,
    )

    private fun decodeRawAudioToTrimmedPcm(resId: Int): DecodedPcm? {
        val afd = runCatching { appContext.resources.openRawResourceFd(resId) }.getOrNull()
            ?: return null

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        return try {
            extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)

            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = format
                    break
                }
            }
            if (audioTrackIndex < 0 || inputFormat == null) return null

            extractor.selectTrack(audioTrackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()

            val pcmOut = ByteArrayOutputStream()
            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false

            while (!sawOutputEos && !released.get()) {
                if (!sawInputEos) {
                    val inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex) ?: continue
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(
                                inputIndex,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            sawInputEos = true
                        } else {
                            codec.queueInputBuffer(
                                inputIndex,
                                0,
                                sampleSize,
                                extractor.sampleTime,
                                0,
                            )
                            extractor.advance()
                        }
                    }
                }

                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outputIndex >= 0 -> {
                        val outputBuffer = codec.getOutputBuffer(outputIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            val chunk = ByteArray(bufferInfo.size)
                            outputBuffer.get(chunk)
                            pcmOut.write(chunk)
                        }
                        codec.releaseOutputBuffer(outputIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEos = true
                        }
                    }

                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            }

            val rawPcm = pcmOut.toByteArray()
            val trimmed = trimLeadingSilence(rawPcm, sampleRate, channelCount)
            DecodedPcm(trimmed, sampleRate, channelCount)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { afd.close() }
        }
    }

    private fun trimLeadingSilence(
        pcmBytes: ByteArray,
        sampleRate: Int,
        channelCount: Int,
    ): ByteArray {
        val frameSize = max(1, channelCount) * 2
        val totalFrames = pcmBytes.size / frameSize
        if (totalFrames <= 0) return pcmBytes

        val shortBuffer = ByteBuffer.wrap(pcmBytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()

        var firstAudibleFrame = 0
        for (frame in 0 until totalFrames) {
            var loud = false
            val baseSampleIndex = frame * channelCount
            for (ch in 0 until channelCount) {
                val sample = shortBuffer.get(baseSampleIndex + ch).toInt()
                if (abs(sample) >= SILENCE_THRESHOLD_PCM16) {
                    loud = true
                    break
                }
            }
            if (loud) {
                firstAudibleFrame = frame
                break
            }
        }

        val preRollFrames = (sampleRate * PRE_ROLL_MS) / 1000
        val startFrame = max(0, firstAudibleFrame - preRollFrames)
        val startByte = startFrame * frameSize
        val alignedEndByte = totalFrames * frameSize
        return if (startByte < alignedEndByte) {
            pcmBytes.copyOfRange(startByte, alignedEndByte)
        } else {
            pcmBytes.copyOfRange(0, alignedEndByte)
        }
    }
}
