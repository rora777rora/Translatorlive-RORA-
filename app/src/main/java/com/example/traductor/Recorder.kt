package com.example.traductor

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection

class Recorder(
    private val projection: MediaProjection,
    private val isRunning: () -> Boolean,
    private val maxSamples: () -> Int,
    private val onChunk: (FloatArray) -> Unit
) {

    companion object {
        const val RATE = 16000
        const val MAX_CHUNK = RATE * 12
        const val MIN_CHUNK = RATE * 6
        private const val MIN_SAMPLES = RATE / 2
        private const val SILENCE_FRAMES = 4
        private const val SPEECH_RMS = 0.012
    }

    @SuppressLint("MissingPermission")
    fun run() {
        var rec: AudioRecord? = null
        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            rec = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(minBuf * 4)
                .build()
            rec.startRecording()

            val shorts = ShortArray(2048)
            val frame = FloatArray(2048)
            var prev = FloatArray(0)
            val acc = FloatArray(MAX_CHUNK + 8192)
            var count = 0
            var silent = 0
            var speech = false
            while (isRunning()) {
                val n = rec.read(shorts, 0, shorts.size)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) {
                    val f = shorts[i] / 32768f
                    frame[i] = f
                    sum += (f * f).toDouble()
                }
                val loud = Math.sqrt(sum / n) > SPEECH_RMS
                if (loud) {
                    if (!speech) {
                        speech = true
                        System.arraycopy(prev, 0, acc, count, prev.size)
                        count += prev.size
                    }
                    silent = 0
                } else if (speech) {
                    silent++
                }
                if (speech) {
                    System.arraycopy(frame, 0, acc, count, n)
                    count += n
                }
                prev = frame.copyOf(n)
                if (speech && (silent >= SILENCE_FRAMES || count >= maxSamples())) {
                    if (count >= MIN_SAMPLES) onChunk(acc.copyOf(count))
                    count = 0
                    speech = false
                    silent = 0
                }
            }
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
        }
    }
}
