package io.github.shaonialife.carptocar.carlife

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaQualityPromptTest {
    private val source = Any()
    private val prompt = MediaQualityPrompt()

    private fun output(rate: Int?) = CarLifeHuClient.OutputStatus(
        videoSize = null,
        fps = null,
        media = rate?.let { CarLifeHuClient.OutputAudioFormat(it, 2, 16) },
        navigation = CarLifeHuClient.OutputAudioFormat(16_000, 1, 16),
    )

    @Test
    fun onlyDeclaredLowRateMediaOnActiveSourceQualifies() {
        for (rate in listOf(8_000, 16_000, 22_050, 32_000, 44_100, 47_999)) {
            assertEquals(rate, prompt.offer(source, output(rate), false)?.rate)
        }
        for (rate in listOf(null, 0, 48_000, 96_000)) {
            assertNull(prompt.offer(source, output(rate), false))
        }
        assertNull(prompt.offer(source, null, false))
        assertNull(prompt.offer(null, output(44_100), false))
        assertNull(prompt.offer(source, output(44_100), true))
    }

    @Test
    fun confirmationIsConsumedOnceAndDoesNotPromptAgainAfterReconnect() {
        val shown = requireNotNull(prompt.offer(source, output(44_100), false))
        assertTrue(prompt.answer(shown, shown, reconnect = true))
        assertFalse(prompt.answer(shown, shown, reconnect = true))
        assertTrue(prompt.requestedFor(source))
        assertFalse(prompt.takeReconnect(Any()))
        assertTrue(prompt.takeReconnect(source))
        assertFalse(prompt.takeReconnect(source))
        assertFalse(prompt.requestedFor(source))
        assertNull(prompt.offer(Any(), output(44_100), false))
    }

    @Test
    fun staleDialogCannotDisconnectNewOrAlreadyUpgradedSource() {
        val shown = requireNotNull(prompt.offer(source, output(32_000), false))
        val next = Any()
        assertFalse(prompt.answer(shown, prompt.offer(next, output(32_000), false), true))
        assertFalse(prompt.answer(shown, prompt.offer(source, output(48_000), false), true))
        assertFalse(prompt.takeReconnect(source))
        assertFalse(prompt.takeReconnect(next))
    }

    @Test
    fun dismissalLeavesSourceRunningAndMuteSurvivesFreshSession() {
        val shown = requireNotNull(prompt.offer(source, output(44_100), false))
        assertTrue(prompt.answer(shown, shown, reconnect = false))
        assertFalse(prompt.takeReconnect(source))
        assertNull(prompt.offer(source, output(44_100), false))
        val fresh = MediaQualityPrompt()
        assertNull(fresh.offer(Any(), output(44_100), muted = true))
        assertEquals(44_100, fresh.offer(Any(), output(44_100), muted = false)?.rate)
    }
}
