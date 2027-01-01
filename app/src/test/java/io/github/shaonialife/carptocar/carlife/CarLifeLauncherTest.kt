package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.carlife.CarLifeHijack.RecoveryHint
import io.github.shaonialife.carptocar.carlife.CarLifeLaunchGate.Attempt
import io.github.shaonialife.carptocar.carlife.CarLifeLauncher.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeLauncherTest {
    private val gate = CarLifeLaunchGate { true }

    private fun CarLifeLaunchGate.refused(ready: Boolean = true) =
        shouldQueue(refused = true, foregroundUnlocked = ready)

    private fun CarLifeLaunchGate.launch(ready: Boolean = true) {
        assertTrue(refused(ready))
        assertEquals(Attempt.FIRST, takeQueued(ready))
    }

    private var now = 0L

    private fun CarLifeLaunchGate.retry(result: Result = Result.SUBMITTED) {
        launch()
        recordResult(Result.SUBMITTED)
        repeat(7) { assertFalse(refused()) }
        assertTrue(refused())
        assertEquals(Attempt.RETRY, takeQueued(true))
        recordResult(result)
    }

    @Test
    fun passiveMissingAndRejectedEntriesGuideWithoutOfferingManualLaunch() {
        val passive = CarLifeLaunchGate(autoOpen = { false }) { true }
        assertFalse(passive.refused())
        assertEquals(RecoveryHint.AUTO_OPEN_OFF, passive.recoveryHint())
        assertFalse(passive.requestManualLaunch())
        passive.connected()
        assertNull(passive.recoveryHint())

        gate.launch()
        gate.recordResult(Result.MISSING)
        repeat(12) { assertFalse(gate.refused()) }
        assertEquals(RecoveryHint.OPEN_MANUALLY, gate.recoveryHint())
        assertFalse(gate.requestManualLaunch())

        val denied = CarLifeLaunchGate { true }
        denied.retry(Result.REJECTED)
        repeat(12) { assertFalse(denied.refused()) }
        assertEquals(RecoveryHint.OPEN_MANUALLY, denied.recoveryHint())
        assertFalse(denied.requestManualLaunch())
    }

    @Test
    fun mixedTimeoutOnlyShowsWaitingAndLockedRefusalsAskToReturn() {
        val auto = CarLifeLaunchGate(nowMs = { now }) { true }
        auto.launch(ready = false)
        repeat(7) { assertFalse(auto.refused()) }
        now = 11_999
        assertFalse(auto.shouldQueue(false, true))
        assertNull(auto.recoveryHint())
        now++
        assertFalse(auto.shouldQueue(false, true))
        assertEquals(RecoveryHint.STILL_WAITING, auto.recoveryHint())
        assertFalse(auto.requestManualLaunch())
        repeat(8) { assertFalse(auto.refused(ready = false)) }
        assertEquals(RecoveryHint.RETURN_TO_APP, auto.recoveryHint())
        assertTrue(auto.refused())
        assertNull(auto.recoveryHint())
        assertEquals(Attempt.RETRY, auto.takeQueued(true))
        assertNull(auto.recoveryHint())
    }

    @Test
    fun manualLaunchNeedsFreshFailedDialAfterSubmittedRetryAndNeverRepeats() {
        val auto = CarLifeLaunchGate(nowMs = { now }) { true }
        auto.retry()
        now = 1_499
        assertFalse(auto.refused())
        now++
        assertNull(auto.recoveryHint())
        assertFalse(auto.requestManualLaunch())
        assertFalse(auto.refused())
        assertEquals(RecoveryHint.RETRY_AVAILABLE, auto.recoveryHint())
        assertTrue(auto.requestManualLaunch())
        assertFalse(auto.requestManualLaunch())
        assertNull(auto.takeQueued(true))
        assertTrue(auto.refused())
        assertFalse(auto.requestManualLaunch())
        assertNull(auto.recoveryHint())
        assertEquals(Attempt.MANUAL, auto.takeQueued(true))
        auto.recordResult(Result.SUBMITTED)
        now += 1_500
        repeat(15) { assertFalse(auto.refused()) }
        assertEquals(RecoveryHint.OPEN_MANUALLY, auto.recoveryHint())
        assertFalse(auto.requestManualLaunch())
        auto.connected()
        assertNull(auto.recoveryHint())
    }

    @Test
    fun withdrawingOrLockingInvalidatesTheUserRequestWithoutLatentDelivery() {
        var enabled = true
        val auto = CarLifeLaunchGate(autoOpen = { enabled }, nowMs = { now }) { true }
        auto.retry()
        now = 1_500
        assertFalse(auto.refused())
        assertTrue(auto.requestManualLaunch())
        assertTrue(auto.refused())
        val old = requireNotNull(auto.queuedTicket)
        auto.withdrawQueued()
        assertNull(auto.takeQueued(true))
        assertFalse(auto.refused())
        assertTrue(auto.requestManualLaunch())
        assertTrue(auto.refused())
        assertNotSame(old, requireNotNull(auto.queuedTicket))
        assertNull(auto.takeQueued(false))
        assertFalse(auto.refused())
        assertTrue(auto.requestManualLaunch())
        assertTrue(auto.refused())
        enabled = false
        assertNull(auto.takeQueued(true))
        assertEquals(RecoveryHint.AUTO_OPEN_OFF, auto.recoveryHint())
        enabled = true
        assertFalse(auto.refused())
        assertTrue(auto.requestManualLaunch())
        assertFalse(auto.refused(ready = false))
        assertFalse(auto.refused())
        auto.close()
        assertNull(auto.recoveryHint())
        assertFalse(auto.requestManualLaunch())
    }

    @Test
    fun leavingAndReturningCannotResurrectAManualClickOrCancelFirstLaunch() {
        assertTrue(gate.refused())
        assertFalse(gate.withdrawManual())
        assertEquals(Attempt.FIRST, gate.takeQueued(false))

        val auto = CarLifeLaunchGate(nowMs = { now }) { true }
        auto.retry()
        now = 1_500
        assertFalse(auto.refused())
        assertTrue(auto.requestManualLaunch())
        assertTrue(auto.withdrawManual()) // onPause and onResume between dials
        assertFalse(auto.refused())
        assertTrue(auto.requestManualLaunch())
        assertTrue(auto.refused()) // dial queued the click, main executor hasn't run yet
        assertFalse(auto.refused(ready = false))
        assertNull(auto.queuedTicket)
        assertNull(auto.takeQueued(true))
        assertFalse(auto.refused())
        assertEquals(RecoveryHint.RETRY_AVAILABLE, auto.recoveryHint())
    }

    @Test
    fun controlConnectionDuringFinalManualCheckWinsOverUserRequest() {
        var checking = false
        lateinit var auto: CarLifeLaunchGate
        auto = CarLifeLaunchGate(nowMs = { now }) {
            if (checking) auto.connected()
            true
        }
        auto.retry()
        now = 1_500
        assertFalse(auto.refused())
        assertTrue(auto.requestManualLaunch())
        assertTrue(auto.refused())
        checking = true
        assertNull(auto.takeQueued(true))
        assertNull(auto.recoveryHint())
        assertFalse(auto.requestManualLaunch())
    }

    @Test
    fun passiveModeAlsoBlocksQueuedAndManualMediaLaunches() {
        var enabled = false
        val auto = CarLifeLaunchGate { enabled }
        repeat(12) { assertFalse(auto.refused()) }
        enabled = true
        assertTrue(auto.refused())
        enabled = false
        assertNull(auto.takeQueued(true))
        auto.connected()
        val manual = auto.forManualReconnect()
        repeat(12) { assertFalse(manual.refused()) }
        enabled = true
        manual.launch()
    }

    @Test
    fun backgroundUiRecoveryNeedsAnInteractiveUnlockedScreen() {
        val background = CarLifeLauncher.Presence(visible = false, locked = false, interactive = true)
        assertTrue(background.unlocked)
        assertFalse(background.foregroundUnlocked)
        assertFalse(background.copy(locked = true).unlocked)
        assertFalse(background.copy(interactive = false).unlocked)
    }

    @Test
    fun retryRequiresVisibleInteractiveAndUnlockedTogetherInEitherOrder() {
        for (resumeFirst in listOf(false, true)) {
            val auto = CarLifeLaunchGate { true }
            auto.launch(ready = false)
            val partial = CarLifeLauncher.Presence(visible = resumeFirst, locked = resumeFirst, interactive = true)
            repeat(40) { assertFalse(auto.refused(partial.foregroundUnlocked)) }
            assertFalse(auto.refused(CarLifeLauncher.Presence(true, false, false).foregroundUnlocked))
            val ready = CarLifeLauncher.Presence(true, false, true)
            assertTrue(auto.refused(ready.foregroundUnlocked))
            assertEquals(Attempt.RETRY, auto.takeQueued(ready.foregroundUnlocked))
        }
    }

    @Test
    fun countOnlyConsecutiveRefusalsAfterDispatchAndNeverRetryTwice() {
        assertTrue(gate.refused())
        repeat(10) { assertFalse(gate.refused()) }
        assertEquals(Attempt.FIRST, gate.takeQueued(true))
        assertNull(gate.takeQueued(true))
        repeat(7) { assertFalse(gate.refused()) }
        assertFalse(gate.shouldQueue(refused = false, foregroundUnlocked = true))
        repeat(7) { assertFalse(gate.refused()) }
        assertTrue(gate.refused())
        assertFalse(gate.refused())
        assertEquals(Attempt.RETRY, gate.takeQueued(true))
        repeat(30) { assertFalse(gate.refused()) }
    }

    @Test
    fun lockedStartupWaitsForForegroundAndUnlockAndRechecksBeforeDispatch() {
        gate.launch(ready = false)
        repeat(40) { assertFalse(gate.refused(ready = false)) }
        assertTrue(gate.refused())
        assertNull(gate.takeQueued(foregroundUnlocked = false))
        assertTrue(gate.refused())
        assertEquals(Attempt.RETRY, gate.takeQueued(true))
    }

    @Test
    fun losingScreenOrRefusalEvidenceWhileQueuedDoesNotSpendTheAttempt() {
        assertTrue(gate.refused())
        gate.withdrawQueued()
        assertNull(gate.takeQueued(true))
        gate.launch()
        repeat(7) { assertFalse(gate.refused()) }
        assertTrue(gate.refused())
        assertFalse(gate.shouldQueue(refused = false, foregroundUnlocked = true))
        assertNull(gate.takeQueued(true))
        repeat(7) { assertFalse(gate.refused()) }
        assertTrue(gate.refused())
        gate.withdrawQueued()
        assertTrue(gate.refused())
        assertEquals(Attempt.RETRY, gate.takeQueued(true))
    }

    @Test
    fun controlConnectionDuringFinalScreenCheckCancelsDispatch() {
        var checking = false
        lateinit var auto: CarLifeLaunchGate
        auto = CarLifeLaunchGate {
            if (checking) auto.connected()
            true
        }
        assertTrue(auto.refused())
        checking = true
        assertNull(auto.takeQueued(true))
        repeat(10) { assertFalse(auto.refused()) }
    }

    @Test
    fun realControlConnectionSuppressesInitialAndQueuedLaunchesEvenBeforeHandshake() {
        for (phase in 0..2) {
            val owner = CarLifeLaunchGate { true }
            if (phase == 1) assertTrue(owner.refused())
            if (phase == 2) {
                owner.launch()
                repeat(7) { assertFalse(owner.refused()) }
                assertTrue(owner.refused())
            }
            owner.connected()
            assertNull(owner.takeQueued(true))
            repeat(10) { assertFalse(owner.refused()) }
        }
    }

    @Test
    fun retiredProjectionCannotOpenTheEngineAfterRebuild() {
        val old = io.github.shaonialife.carptocar.util.ConnectionResources()
        val previous = CarLifeLaunchGate { !old.isClosed }
        assertTrue(previous.refused())
        old.close()
        assertNull(previous.takeQueued(true))
        assertFalse(previous.refused())
        gate.launch()
    }

    @Test
    fun missingEntryEndsAutomaticRequests() {
        gate.launch()
        gate.close()
        repeat(10) { assertFalse(gate.refused()) }
    }

    @Test
    fun mediaReconnectAllowsOneNewRequestWithoutRestoringAutomaticRetry() {
        assertTrue(gate.refused())
        val manual = gate.forManualReconnect()
        assertTrue(manual.refused())
        assertNull(gate.takeQueued(true))
        assertEquals(Attempt.FIRST, manual.takeQueued(true))
        repeat(10) { assertFalse(manual.refused()) }
        assertNull(manual.recoveryHint())
        assertFalse(manual.requestManualLaunch())
    }

    @Test
    fun oplusAndXiaomiUseDedicatedCarLifeActivities() {
        for (brand in listOf("OPPO", "OnePlus", "realme")) {
            val entry = CarLifeLauncher.entries(brand, "").single()
            assertEquals("com.oplus.ocar", entry.pkg)
            assertEquals("com.oplus.ocar.CarlifeActivity", entry.activity)
            assertNull(entry.action)
        }
        for (brand in listOf("Xiaomi", "Redmi", "POCO")) {
            val entry = CarLifeLauncher.entries(brand, "").single()
            assertEquals("com.miui.carlink", entry.pkg)
            assertEquals("com.miui.carlink.castfwk.usb.CarlifeAdbActivity", entry.activity)
            assertNull(entry.action)
        }
    }

    @Test
    fun vivoRequiresWlanActionAndHonorHasTwoOrderedEntries() {
        for (brand in listOf("vivo", "iQOO")) {
            val entry = CarLifeLauncher.entries(brand, "").single()
            assertEquals("com.vivo.carlauncher", entry.pkg)
            assertEquals("com.vivo.connectguide.activity.connect.CarLifeWlanConnectActivity", entry.activity)
            assertEquals("vivo.carlauncher.intent.action.CARLIFE_WLAN", entry.action)
        }
        val honor = CarLifeLauncher.entries("HONOR", "")
        assertEquals(
            listOf("com.hihonor.auto.settings.ManagerActivity", "com.hihonor.auto.SupportCarListActivity"),
            honor.map { it.activity },
        )
        assertTrue(honor.all { it.pkg == "com.hihonor.auto" && it.action == null })
    }

    @Test
    fun usesManufacturerOnlyForUnknownBrandAndNeverDefaultsToOppo() {
        assertEquals("com.vivo.carlauncher", CarLifeLauncher.entries("iQOO", "OPPO").single().pkg)
        assertEquals("com.miui.carlink", CarLifeLauncher.entries("unknown", "Xiaomi").single().pkg)
        assertTrue(CarLifeLauncher.entries("other", "unknown").isEmpty())
    }
}
