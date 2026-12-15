package io.github.shaonialife.carptocar.airplay

import org.junit.Assert.*
import org.junit.Test

class ResourceModesTest {
    @Test fun nativePhoneTakesPriorityAndReleasesWithoutChangingNavigationOrScreen() {
        val m = ResourceModes()
        fun native(active: Boolean) = mapOf("appStates" to listOf(mapOf("appStateID" to 2, "state" to active)))
        fun owner() = (m.snapshot().params["appStates"] as List<*>).filterIsInstance<Map<*, *>>()
            .single { it["appStateID"] == 2L }["entity"]
        m.initializeAppStates(native(true), true)
        assertFalse(m.updatePhone(true))
        assertEquals(2L, owner())
        m.change(native(false))
        assertEquals(1L, owner())
        assertFalse(m.updatePhone(true))
        m.change(native(true))
        assertFalse(m.updatePhone(false))
        assertEquals(2L, owner())
        m.change(native(false))
        assertEquals(0L, owner())
        assertTrue(m.updatePhone(true))
        assertEquals(1L, owner())
        assertEquals(1L, navigation(m))
        assertTrue(m.canRecoverScreen())
        assertTrue(m.updatePhone(false))
        assertEquals(0L, owner())
    }

    @Test fun onlyFirstSourceIdrMarksEachSession() {
        val modes = ResourceModes()
        assertTrue(modes.markSourceStarted())
        assertFalse(modes.markSourceStarted())
        assertTrue(ResourceModes().markSourceStarted())
    }

    private fun change(m: ResourceModes, id: Int, type: Int, borrow: String? = null, reason: String = "test") {
        val resource = mutableMapOf<String, Any>("resourceID" to id, "transferType" to type)
        borrow?.let { resource["borrowID"] = it }
        m.change(mapOf("reasonStr" to reason, "resources" to listOf(resource)))
    }
    private fun resource(m: ResourceModes, id: Long) =
        (m.snapshot().params["resources"] as List<*>).map { it as Map<*, *> }.single { it["resourceID"] == id }
    private fun navigation(m: ResourceModes) =
        (m.snapshot().params["appStates"] as List<*>).filterIsInstance<Map<*, *>>().single { it["appStateID"] == 3L }["entity"]

    @Test fun carLifeTakesNativeGuidanceAndReleasesWithoutReactivatingTheOldRoute() {
        val m = ResourceModes()
        m.initializeAppStates(mapOf(
            "appStates" to listOf(mapOf("appStateID" to 3L, "state" to true)),
            "resources" to listOf(mapOf("resourceID" to 1L, "transferType" to 3L, "borrowID" to "uiNotification")),
        ), active = false)
        assertFalse(m.updateNavigation(false))
        assertEquals(2L, navigation(m))
        assertEquals(1L, resource(m, 1)["entity"])
        change(m, 1, 3, "backupCamera")
        change(m, 2, 3, "phoneCall")
        val before = m.snapshot().params["resources"]
        assertTrue(m.updateNavigation(true))
        assertEquals(1L, navigation(m))
        val active = m.snapshot()
        m.change(mapOf("appStates" to listOf(mapOf("appStateID" to 3, "state" to false))))
        assertFalse(m.updateNavigation(true))
        assertEquals(active, m.snapshot())
        assertTrue(m.updateNavigation(false))
        assertEquals(0L, navigation(m))
        assertEquals(before, m.snapshot().params["resources"])
    }

    @Test fun reconnectDoesNotTurnAnExistingCarLifeRouteIntoANewClaim() {
        val m = ResourceModes()
        m.initializeAppStates(null, active = true)
        assertEquals(1L, navigation(m))
        val native = mapOf("appStates" to listOf(mapOf("appStateID" to 3L, "state" to true)))
        m.initializeAppStates(native, active = true)
        assertFalse(m.updateNavigation(true))
        assertFalse(m.updateNavigation(false))
        assertEquals(2L, navigation(m))
        assertTrue(m.updateNavigation(true))
        assertEquals(1L, navigation(m))
    }

    @Test fun nativeGuidanceStartedLaterSurvivesRepeatedCarLifeStatusAndStop() {
        val m = ResourceModes()
        assertTrue(m.updateNavigation(true))
        m.change(mapOf("appStates" to listOf(mapOf("appStateID" to 3L, "state" to true))))
        val native = m.snapshot()
        assertEquals(2L, navigation(m))
        assertFalse(m.updateNavigation(true))
        assertFalse(m.updateNavigation(false))
        assertEquals(native, m.snapshot())
        m.change(mapOf("appStates" to listOf(mapOf("appStateID" to 3L, "state" to false))))
        assertEquals(0L, navigation(m))
        assertTrue(m.updateNavigation(true))
        assertEquals(1L, navigation(m))
    }

    @Test fun excessBorrowersCannotAccidentallyReturnTheScreen() {
        val m = ResourceModes()
        repeat(17) { change(m, 1, 3, "borrow-$it") }
        repeat(17) { change(m, 1, 4, "borrow-$it") }
        m.requestUi()
        assertFalse(m.canRecoverScreen())
        assertEquals(2L, resource(m, 1)["entity"])
    }
    @Test fun defaultStartupKeepsControllerScreenAndAudio() {
        val m = ResourceModes()
        assertEquals(1L, resource(m, 1)["entity"])
        assertEquals(1L, resource(m, 2)["permanentEntity"])
        assertTrue(m.canRecoverScreen())
    }
    @Test fun cameraBorrowDoesNotStealAudioAndReturnsToPreviousOwner() {
        val m = ResourceModes()
        change(m, 1, 3, "backupCamera")
        assertEquals(2L, resource(m, 1)["entity"])
        assertEquals(1L, resource(m, 1)["permanentEntity"])
        assertEquals(1L, resource(m, 2)["entity"])
        assertFalse(m.prepareScreenRecovery())
        change(m, 1, 4, "backupCamera")
        assertTrue(m.canRecoverScreen())
    }
    @Test fun nestedAndDuplicateBorrowingNeedsMatchingReleases() {
        val m = ResourceModes()
        change(m, 1, 3, "phoneCall")
        val version = m.snapshot().version
        change(m, 1, 3, "phoneCall")
        assertEquals(version, m.snapshot().version)
        change(m, 1, 3, "backupCamera")
        change(m, 1, 4, "phoneCall")
        change(m, 1, 4, "phoneCall")
        assertFalse(m.canRecoverScreen())
        change(m, 1, 4, "unknown")
        assertFalse(m.canRecoverScreen())
        change(m, 1, 4, "backupCamera")
        assertTrue(m.canRecoverScreen())
    }
    @Test fun nativeTakeAfterStartupSurvivesTemporaryBorrowAndRequiresReturnIntent() {
        val m = ResourceModes()
        m.markSourceStarted()
        change(m, 1, 1, reason = "screen native")
        change(m, 1, 3, "phoneCall")
        change(m, 1, 4, "phoneCall")
        assertEquals(2L, resource(m, 1)["permanentEntity"])
        assertFalse(m.prepareScreenRecovery())
        m.requestUi()
        assertTrue(m.prepareScreenRecovery())
    }
    @Test fun earlyNativeTakeRetainsOneLateSourceRecoveryButNeverOverridesBorrow() {
        val m = ResourceModes()
        change(m, 1, 1, reason = "screen native")
        m.markSourceStarted()
        change(m, 1, 3, "phoneCall")
        assertFalse(m.prepareScreenRecovery())
        change(m, 1, 4, "phoneCall")
        assertTrue(m.prepareScreenRecovery())
        assertEquals(1L, resource(m, 1)["entity"])
        change(m, 1, 1, reason = "screen native")
        assertFalse(m.prepareScreenRecovery())
    }
    @Test fun requestUiDoesNotCancelActiveCameraOrAudioBorrow() {
        val m = ResourceModes()
        change(m, 1, 3, "backupCamera"); change(m, 2, 3, "phoneCall")
        m.requestUi()
        assertFalse(m.canRecoverScreen())
        change(m, 1, 4, "backupCamera")
        assertTrue(m.prepareScreenRecovery())
        assertEquals(2L, resource(m, 2)["entity"])
    }
    @Test fun malformedAndUnknownEntriesDoNotChangeKnownState() {
        val m = ResourceModes(); val before = m.snapshot()
        m.change(mapOf("resources" to listOf(null, mapOf("resourceID" to 1, "transferType" to 3), mapOf("resourceID" to 99, "transferType" to 1))))
        assertEquals(before, m.snapshot())
        change(m, 1, 99)
        assertEquals(before, m.snapshot())
    }
    @Test fun phoneAndSpeechStateAreIndependentOfMediaResource() {
        val m = ResourceModes()
        m.change(mapOf("appStates" to listOf(mapOf("appStateID" to 2, "state" to true), mapOf("appStateID" to 1, "speechMode" to 1))))
        val apps = (m.snapshot().params["appStates"] as List<*>).map { it as Map<*, *> }
        assertEquals(2L, apps.single { it["appStateID"] == 2L }["entity"])
        assertEquals(1L, apps.single { it["appStateID"] == 1L }["speechMode"])
        assertEquals(1L, resource(m, 2)["entity"])
    }

    private fun speech(mode: Any?) = mapOf(
        "appStates" to listOf(mapOf("appStateID" to 1L, "speechMode" to mode)),
    )

    @Test fun initialSpeechMatchesLiveModeWithoutReplayingStartupResourceRequests() {
        for (mode in listOf(1L, 2L)) {
            val m = ResourceModes()
            val initial = speech(mode) + mapOf("resources" to listOf(
                mapOf("resourceID" to 1L, "transferType" to 3L, "borrowID" to "uiNotification"),
                mapOf("resourceID" to 2L, "transferType" to 3L, "borrowID" to "nativeVR"),
            ))
            m.initializeAppStates(initial, active = false)
            val first = m.snapshot()
            val apps = (first.params["appStates"] as List<*>).filterIsInstance<Map<*, *>>()
            val voice = apps.single { it["appStateID"] == 1L }
            assertEquals(2L, voice["entity"])
            assertEquals(mode, voice["speechMode"])
            assertEquals(1L, resource(m, 2)["entity"])
            assertTrue(m.canRecoverScreen())
            m.change(speech(mode))
            assertEquals(first, m.snapshot())
            m.change(speech(-1L))
            assertEquals(ResourceModes().snapshot().params, m.snapshot().params)
        }
    }

    @Test fun missingOrInvalidSpeechDoesNotStartOrEndRecognition() {
        for (mode in listOf(null, 0L, 3L, 1.5, "1")) {
            val m = ResourceModes()
            val idle = m.snapshot()
            m.initializeAppStates(speech(mode), active = false)
            assertEquals(idle, m.snapshot())
            m.change(speech(2))
            val recognizing = m.snapshot()
            m.change(speech(mode))
            assertEquals(recognizing, m.snapshot())
        }
    }

    @Test fun audioBorrowsReleaseIndependentlyOfScreenAndReturnToPermanentSource() {
        val m = ResourceModes()
        change(m, 2, 1)
        change(m, 1, 3, "phoneCall")
        change(m, 2, 3, "phoneCall")
        change(m, 2, 3, "nativeVR")
        val held = m.snapshot()
        change(m, 2, 3, "nativeVR")
        change(m, 2, 4, "unknown")
        assertEquals(held, m.snapshot())
        change(m, 2, 4, "phoneCall")
        assertFalse(m.canRecoverScreen())
        change(m, 2, 4, "nativeVR")
        assertEquals(2L, resource(m, 2)["entity"])
        assertEquals(2L, resource(m, 2)["permanentEntity"])
        change(m, 2, 3, "audioOff")
        change(m, 2, 3, "phoneCall")
        m.change(speech(2))
        change(m, 2, 2)
        change(m, 2, 4, "phoneCall")
        change(m, 1, 4, "phoneCall")
        m.change(speech(-1))
        assertTrue(m.canRecoverScreen())
        assertEquals(1L, resource(m, 2)["permanentEntity"])
        assertEquals(2L, resource(m, 2)["entity"])
        change(m, 2, 4, "audioOff")
        assertEquals(1L, resource(m, 2)["entity"])
    }
}
