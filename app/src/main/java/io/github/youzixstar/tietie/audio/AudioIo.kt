package io.github.youzixstar.tietie.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.youzixstar.tietie.Logs
import io.github.youzixstar.tietie.quietly

/** Thin wrappers around the platform audio APIs used by the acoustic link. */
internal object AudioOutput {
    private const val TAG = "AUDIO"
    private const val SAMPLE_RATE = AudioModem.SAMPLE_RATE

    /**
     * Plays [samples] monotonically and blocks until they have been rendered
     * (or [cancelled] becomes true). Returns true when playback finished.
     */
    fun play(
        samples: ShortArray,
        onProgress: ((Float) -> Unit)? = null,
        cancelled: () -> Boolean,
    ): Boolean {
        if (samples.isEmpty() || cancelled()) return false
        val minBuffer = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            Logs.e(TAG, "AudioTrack min buffer invalid: $minBuffer")
            return false
        }
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuffer * 2, 8192))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Logs.e(TAG, "AudioTrack create failed", e)
            return false
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            Logs.e(TAG, "AudioTrack not initialized (state=${track.state})")
            track.release()
            return false
        }
        try {
            track.play()
            var offset = 0
            val chunk = 4096
            while (offset < samples.size && !cancelled()) {
                val written = track.write(samples, offset, minOf(chunk, samples.size - offset))
                if (written <= 0) {
                    Logs.e(TAG, "AudioTrack.write returned $written at $offset/${samples.size}")
                    break
                }
                offset += written
                onProgress?.invoke(offset.toFloat() / samples.size)
            }
            if (offset < samples.size) return false
            val deadline = SystemClock.elapsedRealtime() +
                samples.size * 1000L / SAMPLE_RATE + 1500L
            while (!cancelled() && SystemClock.elapsedRealtime() < deadline) {
                if (track.playbackHeadPosition >= samples.size) return true
                Thread.sleep(5)
            }
            return !cancelled()
        } catch (e: Exception) {
            Logs.e(TAG, "AudioTrack playback failed", e)
            return false
        } finally {
            quietly { track.pause() }
            quietly { track.flush() }
            quietly { track.release() }
        }
    }

    /** Plays normalized [-1, 1] 48 kHz mono samples, reporting playback progress. */
    fun playNormalized(
        samples: DoubleArray,
        cancelled: () -> Boolean,
        onProgress: (Float) -> Unit,
    ): Boolean {
        val pcm = ShortArray(samples.size)
        for (i in samples.indices) {
            val v = samples[i].coerceIn(-1.0, 1.0)
            pcm[i] = Math.round(v * 32767.0).toInt().toShort()
        }
        return play(pcm, onProgress, cancelled)
    }
}

internal object AudioInput {
    private const val TAG = "AUDIO"
    private const val SAMPLE_RATE = AudioModem.SAMPLE_RATE

    /** Opens a mono 48 kHz PCM16 microphone capture, or null when permission/hardware is unavailable. */
    fun open(context: Context): AudioRecord? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Logs.w(TAG, "AudioRecord denied: RECORD_AUDIO not granted")
            return null
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            Logs.e(TAG, "AudioRecord min buffer invalid: $minBuffer")
            return null
        }
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer * 2, 8192),
            )
        } catch (e: Exception) {
            Logs.e(TAG, "AudioRecord create failed", e)
            return null
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Logs.e(TAG, "AudioRecord not initialized (state=${record.state})")
            quietly { record.release() }
            return null
        }
        return record
    }
}
