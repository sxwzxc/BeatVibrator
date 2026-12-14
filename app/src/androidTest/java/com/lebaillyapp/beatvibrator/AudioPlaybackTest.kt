package com.lebaillyapp.beatvibrator

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lebaillyapp.beatvibrator.data.service.AudioPlaybackService
import com.lebaillyapp.beatvibrator.data.service.PlayerState
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudioPlaybackTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun localFilePlaysPausesResumesAndReplays() {
        val context = instrumentation.targetContext
        val file = File.createTempFile("playback-", ".wav", context.cacheDir)
        val service = AudioPlaybackService(context)
        try {
            writeTestAudio(file)
            instrumentation.runOnMainSync { service.play(Uri.fromFile(file)) }
            awaitState(service, PlayerState.Playing)
            assertEquals(8_000L, service.durationMs.value)
            await { service.currentPositionMs.first { it >= 250 } }

            instrumentation.runOnMainSync { service.pause() }
            awaitState(service, PlayerState.Paused)
            val pausedPosition = service.currentPositionMs.value
            assertTrue(pausedPosition in 250L..7_000L)

            assertTrue(service.seekable.value)
            instrumentation.runOnMainSync { service.seekTo(4_000L) }
            await { service.currentPositionMs.first { it in 3_980L..4_020L } }
            awaitState(service, PlayerState.Paused)

            instrumentation.runOnMainSync { service.resume() }
            awaitState(service, PlayerState.Playing)
            await { service.currentPositionMs.first { it > 4_150L } }

            instrumentation.runOnMainSync { service.seekTo(7_900L) }
            awaitState(service, PlayerState.Stopped)
            instrumentation.runOnMainSync { service.resume() }
            awaitState(service, PlayerState.Playing)
            assertTrue(service.currentPositionMs.value < 2_000L)
        } finally {
            instrumentation.runOnMainSync { service.release() }
            file.delete()
        }
    }

    private fun awaitState(service: AudioPlaybackService, expected: PlayerState) {
        await { service.playerState.first { it == expected } }
    }

    private fun <T> await(block: suspend () -> T): T = runBlocking {
        withTimeout(12_000) { block() }
    }

    private fun writeTestAudio(file: File) {
        val sampleRate = 44_100
        val byteRate = sampleRate * 2
        val pcmSize = byteRate * 8
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII)); putInt(36 + pcmSize)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII)); putInt(16)
            putShort(1); putShort(1); putInt(sampleRate); putInt(byteRate)
            putShort(2); putShort(16)
            put("data".toByteArray(Charsets.US_ASCII)); putInt(pcmSize)
        }
        file.outputStream().use {
            it.write(header.array())
            it.write(ByteArray(pcmSize))
        }
    }
}
