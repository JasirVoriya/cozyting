package com.cozyting.app.capture.shell

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.cozyting.app.capture.AudioCaptureBackend
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioPolicyReflectorReleaseOrderTest {

    private fun buildTestAudioRecord(): AudioRecord =
        AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(48_000)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build(),
            )
            .setBufferSizeInBytes(4096)
            .build()

    @Test
    fun captureHandleRelease_unregistersPolicyBeforeStoppingRecordAndClearingFocusBridge() {
        val events = mutableListOf<String>()
        val record = buildTestAudioRecord()
        val handle = AudioPolicyReflector.CaptureHandle(
            record = record,
            muteHandling = AudioCaptureBackend.LocalMuteHandling.ISOLATED_APP_LOOPBACK,
            statusLine = "test",
            onUnregisterPolicy = { events += "unregisterPolicy" },
            onClearFocusBridge = { events += "clearFocusBridge" },
            onQuitPolicyThread = { events += "quitPolicyThread" },
            stopRecordAction = { events += "stopRecord" },
            releaseRecordAction = { events += "releaseRecord" },
        )

        handle.release()
        // Idempotent second call must not invoke any step twice
        handle.release()

        assertEquals(
            listOf(
                "unregisterPolicy",
                "stopRecord",
                "releaseRecord",
                "clearFocusBridge",
                "quitPolicyThread",
            ),
            events,
        )
    }

    @Test
    fun releaseCaptureResources_continuesCleanupInExactOrderEvenWhenEarlierStepThrows() {
        val events = mutableListOf<String>()

        AudioPolicyReflector.releaseCaptureResources(
            unregisterPolicy = {
                events += "unregisterPolicy"
                throw IllegalStateException("simulated unregister failure")
            },
            stopRecord = {
                events += "stopRecord"
                throw IllegalStateException("simulated stop failure")
            },
            releaseRecord = { events += "releaseRecord" },
            clearFocusBridge = {
                events += "clearFocusBridge"
                throw IllegalStateException("simulated bridge clear failure")
            },
            quitPolicyThread = { events += "quitPolicyThread" },
        )

        assertEquals(
            listOf(
                "unregisterPolicy",
                "stopRecord",
                "releaseRecord",
                "clearFocusBridge",
                "quitPolicyThread",
            ),
            events,
        )
    }
}
