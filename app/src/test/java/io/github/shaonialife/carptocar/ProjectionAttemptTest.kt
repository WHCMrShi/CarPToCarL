package io.github.shaonialife.carptocar

import io.github.shaonialife.carptocar.airplay.AirPlayClient.RecordResult
import io.github.shaonialife.carptocar.ProjectionAttempt.CarLifeAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class ProjectionAttemptTest {
    @Test fun carLifeNeedsPublishedProjectionAndRecordedRunningMainAudio() {
        val attempt = ProjectionAttempt()
        assertEquals(CarLifeAction.SKIP, attempt.carLifeAction(true, true, true))
        assertTrue(attempt.publish(true, true))
        assertEquals(CarLifeAction.REPORT_AUDIO_FAILURE, attempt.carLifeAction(true, false, true))
        assertEquals(CarLifeAction.REPORT_AUDIO_FAILURE, attempt.carLifeAction(true, true, false))
        assertEquals(CarLifeAction.ATTACH, attempt.carLifeAction(true, true, true))
        assertTrue(attempt.terminate("control-eof"))
        assertEquals(CarLifeAction.SKIP, attempt.carLifeAction(true, true, true))
    }

    @Test fun firstScreenLostDuringAudioSetupDefersCarLifeUntilReplacementRuns() {
        val attempt = ProjectionAttempt()
        var replacing = false
        attempt.screenFailed { replacing = it }
        assertTrue(attempt.publish(true, true))
        assertTrue(replacing)
        assertEquals(CarLifeAction.SKIP, attempt.carLifeAction(false, true, true))
        assertEquals(CarLifeAction.ATTACH, attempt.carLifeAction(true, true, true))
    }

    @Test fun audioFailureDoesNotTellTheUserToWaitForAnUnstartedSource() {
        val text = ConnectionText.resolve(true, false, true, ConnectionText.AUDIO_FAILED)
        assertEquals(R.string.connection_status_paused, text.title)
        assertEquals(ConnectionText.AUDIO_FAILED, text.detail)
        assertEquals(ConnectionText.WAIT_VIDEO, ConnectionText.resolve(true, false, true, null).detail)
    }

    @Test fun screenLossDuringAudioSetupWaitsForPublicationAndDoesNotConsumeControlEof() {
        val attempt = ProjectionAttempt()
        val renewals = mutableListOf<Boolean>()
        attempt.screenFailed { renewals.add(it) }
        assertTrue(renewals.isEmpty())
        assertTrue(attempt.publish(true, true))
        assertEquals(listOf(true), renewals)
        attempt.screenFailed { renewals.add(it) }
        assertEquals(listOf(true, false), renewals)
        attempt.sourceWritten()
        attempt.screenFailed { renewals.add(it) }
        assertEquals(listOf(true, false, true), renewals)
        assertTrue(attempt.terminate("control"))
        attempt.screenFailed { throw AssertionError("retired projection") }
    }

    @Test fun terminalControlFailureDiscardsQueuedScreenRecovery() {
        val attempt = ProjectionAttempt()
        attempt.screenFailed { throw AssertionError("retired projection") }
        assertFalse(attempt.terminate("control"))
        assertFalse(attempt.publish(true, true))
    }

    @Test fun terminatedSetupStaysWithPairingWorker() {
        val attempt = ProjectionAttempt()
        assertFalse(attempt.terminate("screen"))
        assertFalse(attempt.publish(true, true))
        assertFalse(attempt.terminate("control"))
        assertEquals("screen", attempt.failure)
        assertFalse(ProjectionAttempt().publish(false, true))
        assertFalse(ProjectionAttempt().publish(true, false))
    }

    @Test fun onlyOneTransportCanRetireAPublishedSession() {
        val attempt = ProjectionAttempt()
        assertTrue(attempt.publish(true, true))
        val start = CountDownLatch(1)
        val retirements = AtomicInteger()
        val callbacks = listOf("screen", "control").map { reason ->
            thread {
                start.await()
                if (attempt.terminate(reason)) retirements.incrementAndGet()
            }
        }
        start.countDown()
        callbacks.forEach { it.join() }
        assertEquals(1, retirements.get())
        assertFalse(attempt.publish(true, true))
    }

    @Test fun readyControlNeedsOnlyTheInitialRecord() {
        for (ok in listOf(false, true)) {
            val accepted = activateScreen(
                controlReadyAtStart = true,
                record = { stage -> assertEquals("initial", stage); if (ok) RecordResult.ACCEPTED else RecordResult.REJECTED },
                awaitControl = { error("already ready") },
                assertModes = { error("already declared") },
                declareInput = { error("already declared") },
            )
            assertEquals(ok, accepted)
        }
    }

    @Test fun noNewControlReadinessPreservesTheInitialResult() {
        for (ok in listOf(false, true)) {
            val accepted = activateScreen(
                controlReadyAtStart = false,
                record = { stage -> assertEquals("initial", stage); if (ok) RecordResult.ACCEPTED else RecordResult.REJECTED },
                awaitControl = { false },
                assertModes = { error("not ready") },
                declareInput = { error("not ready") },
            )
            assertEquals(ok, accepted)
        }
    }

    @Test fun controlArrivingDuringInitialRecordRefreshesDeclarationsWithoutReactivation() {
        var ready = false
        val steps = mutableListOf<String>()
        assertTrue(activateScreen(
            controlReadyAtStart = ready,
            record = { stage -> steps.add(stage); ready = true; RecordResult.ACCEPTED },
            awaitControl = { ready },
            assertModes = { steps.add("modes") },
            declareInput = { steps.add("input") },
        ))
        assertEquals(listOf("initial", "modes", "input"), steps)
    }

    @Test fun onlyRejectedActivationGetsOneAttemptWhenControlArrives() {
        for (ok in listOf(false, true)) {
            val steps = mutableListOf<String>()
            val accepted = activateScreen(
                controlReadyAtStart = false,
                record = { stage ->
                    steps.add(stage)
                    if (stage == "iap2-ready" && ok) RecordResult.ACCEPTED else RecordResult.REJECTED
                },
                awaitControl = { true },
                assertModes = { steps.add("modes") },
                declareInput = { steps.add("input") },
            )
            assertEquals(ok, accepted)
            assertEquals(listOf("initial", "modes", "iap2-ready", "input"), steps)
        }
    }

    @Test fun stallOnlyRetriesAnIdleCurrentAttemptWithAnEndpoint() {
        assertEquals(StallAction.KEEP, recoveryAfterStall(true, true, false, false, true))
        assertEquals(StallAction.WAIT_FOR_SETUP, recoveryAfterStall(false, true, true, false, true))
        assertEquals(StallAction.WAIT_FOR_SETUP, recoveryAfterStall(false, false, false, false, true))
        assertEquals(StallAction.WAIT_FOR_NETWORK, recoveryAfterStall(false, true, false, true, true))
        assertEquals(StallAction.WAIT_FOR_BLUETOOTH, recoveryAfterStall(false, true, false, false, false))
        assertEquals(StallAction.RETRY, recoveryAfterStall(false, true, false, false, true))
    }

    @Test fun rapidNetworkLossWaitsOnlyTheRemainingRebindInterval() {
        assertEquals(0L, rebindDelayMillis(0, 400, 15_000))
        assertEquals(1L, rebindDelayMillis(100, 15_099, 15_000))
        assertEquals(0L, rebindDelayMillis(100, 15_100, 15_000))
        assertEquals(0L, rebindDelayMillis(100, 17_000, 15_000))
    }
}
