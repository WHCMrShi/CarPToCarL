package io.github.shaonialife.carptocar.permissions

import org.junit.Assert.*
import org.junit.Test

class PermissionGuidePlanTest {
    private val fine = "android.permission.ACCESS_FINE_LOCATION"
    private val coarse = "android.permission.ACCESS_COARSE_LOCATION"
    private val nearby = "android.permission.BLUETOOTH_CONNECT"
    private val notification = "android.permission.POST_NOTIFICATIONS"

    @Test fun approximateLocationCanBeUpgradedWithPairedRequest() {
        // Coarse was granted before; precise is still missing. Android requires the pair.
        assertEquals(listOf(fine, coarse), PermissionGuidePlan.runtimeRequest(listOf(fine), setOf(coarse)))
    }

    @Test fun deniedPermissionsStayQuietAcrossLaterRequests() {
        val attempted = setOf(fine, coarse, notification)
        assertEquals(listOf(nearby), PermissionGuidePlan.runtimeRequest(listOf(nearby, fine, notification), attempted))
        assertTrue(PermissionGuidePlan.runtimeRequest(listOf(fine, coarse, notification), attempted).isEmpty())
    }

    @Test fun revokedPermissionDoesNotCauseAutomaticReprompt() {
        assertTrue(PermissionGuidePlan.runtimeRequest(listOf(nearby), setOf(nearby)).isEmpty())
    }

    @Test fun fullyGrantedSetupRequiresNoRuntimeRequest() {
        assertTrue(PermissionGuidePlan.missingRuntime { true }.isEmpty())
    }

    @Test fun phonePermissionsJoinTheFirstRuntimeRequest() {
        val state = "android.permission.READ_PHONE_STATE"
        val answer = "android.permission.ANSWER_PHONE_CALLS"
        val missing = PermissionGuidePlan.missingRuntime { false }
        val request = PermissionGuidePlan.runtimeRequest(missing, emptySet())
        assertTrue(request.containsAll(listOf(nearby, fine, state, answer)))
        val partial = PermissionGuidePlan.missingRuntime { it != answer }
        assertEquals(listOf(answer), partial)
        assertTrue(PermissionGuidePlan.runtimeRequest(partial, setOf(answer)).isEmpty())
        assertEquals(PermissionGuidePlan.DONE, PermissionGuidePlan.next(PermissionGuidePlan.MEDIA))
    }

    @Test fun approachChecksConnectionPermissionsWithoutPhoneOrDiscovery() {
        val missing = PermissionGuidePlan.missingRuntime(approach = true) { false }
        assertTrue(missing.containsAll(listOf(nearby, coarse, fine)))
        assertFalse("android.permission.BLUETOOTH_SCAN" in missing)
        assertFalse("android.permission.READ_PHONE_STATE" in missing)
        assertFalse("android.permission.ANSWER_PHONE_CALLS" in missing)
    }

    @Test fun onlyApproachChecksVendorSettingsEvenWhenStandardPermissionsAreGranted() {
        with(PermissionGuidePlan) {
            assertEquals(MEDIA, next(BATTERY))
            assertEquals(APP_START, next(BATTERY, approach = true))
            assertEquals(DONE, next(APP_START, approach = true))
        }
    }

    @Test fun upgradingACompletedGuideDoesNotPromptForPhoneAccess() {
        assertEquals(5, PermissionGuidePlan.DONE)
        assertEquals(PermissionGuidePlan.DONE, PermissionGuidePlan.next(5))
    }
}
