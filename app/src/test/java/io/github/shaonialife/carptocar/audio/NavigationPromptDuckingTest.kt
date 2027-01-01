package io.github.shaonialife.carptocar.audio

import io.github.shaonialife.carptocar.Q4HeadUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class NavigationPromptDuckingTest {
    @Test
    fun q4RestoreUsesOnlyTheRemainingTimeAfterTheLastWrittenPacket() {
        val frameNs = AudioSender.SAMPLES_PER_PACKET * 1_000_000_000L / 48_000
        val idleNs = 60_000_000L
        NavigationPromptDucking(Q4HeadUnit.PCM_PREBUFFER_MS) { true }.use { ducking ->
            // 整包已在空闲前写出，或刚在空闲分段时才写出补齐的末包。
            assertEquals(20_000_000L + frameNs, ducking.restoreDelayNs(frameNs, idleNs))
            assertEquals(80_000_000L + frameNs, ducking.restoreDelayNs(idleNs + frameNs, idleNs))
            assertEquals(0L, ducking.restoreDelayNs(frameNs, 100_000_000L))
        }
    }

    @Test
    fun continuousSpeechSendsOneDuckAndRestoresOnClose() {
        val commands = LinkedBlockingQueue<Boolean>()
        NavigationPromptDucking(Q4HeadUnit.PCM_PREBUFFER_MS) { commands.add(it); true }.use { ducking ->
            ducking.begin()
            assertEquals(true, commands.poll(2, TimeUnit.SECONDS))
            ducking.end(System.nanoTime() + TimeUnit.SECONDS.toNanos(5))
            ducking.begin()
            assertNull(commands.poll())
        }
        assertEquals(false, commands.poll(2, TimeUnit.SECONDS))
        assertNull(commands.poll())
    }

    @Test
    fun missingAcknowledgementStillGetsOneRestore() {
        val commands = LinkedBlockingQueue<Boolean>()
        NavigationPromptDucking(Q4HeadUnit.PCM_PREBUFFER_MS) { commands.add(it); if (it) null else true }.use { ducking ->
            ducking.begin()
            assertEquals(true, commands.poll(2, TimeUnit.SECONDS))
            ducking.end(null)
            assertEquals(false, commands.poll(2, TimeUnit.SECONDS))
        }
        assertNull(commands.poll())
    }
}
