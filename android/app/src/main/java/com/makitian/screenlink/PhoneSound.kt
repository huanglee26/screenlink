package com.makitian.screenlink

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer

/**
 * WebRTC can only send microphone audio, so this swaps every microphone buffer for the phone's own sound.
 * The buffer is wiped first: the microphone is never sent, even if capturing the phone's sound fails.
 */
class PhoneSound(private val projection: MediaProjection) : JavaAudioDeviceModule.AudioBufferCallback {
    private var record: AudioRecord? = null
    private var failed = false
    private var stopped = false
    private var silence = ByteArray(0)

    @Synchronized
    override fun onBuffer(buffer: ByteBuffer, audioFormat: Int, channelCount: Int, sampleRate: Int, bytesRead: Int, captureTimeNs: Long): Long {
        if (silence.size != buffer.capacity()) silence = ByteArray(buffer.capacity())
        buffer.duplicate().apply { clear() }.put(silence)
        if (stopped) return captureTimeNs
        if (record == null && !failed) open(audioFormat, channelCount, sampleRate)
        record?.read(buffer, bytesRead, AudioRecord.READ_NON_BLOCKING)
        return captureTimeNs
    }

    @SuppressLint("MissingPermission")
    private fun open(encoding: Int, channels: Int, rate: Int) {
        try {
            val mask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val sources = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            record = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(sources)
                .setAudioFormat(AudioFormat.Builder().setEncoding(encoding).setSampleRate(rate).setChannelMask(mask).build())
                .setBufferSizeInBytes(AudioRecord.getMinBufferSize(rate, mask, encoding))
                .build()
                .apply { startRecording() }
        } catch (e: Exception) {
            Log.e("ScreenLink", "Phone sound isn't available", e)
            failed = true
        }
    }

    @Synchronized
    fun stop() {
        stopped = true
        record?.release()
        record = null
    }
}
