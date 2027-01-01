package io.github.shaonialife.carptocar.bt

import org.junit.Assert.*
import org.junit.Test

class BtDialPolicyTest {
    @Test fun missingSelectionBlocksInboundOutboundAndRecovery() {
        for (target in listOf(null, "", " ")) {
            assertFalse(BtDialPolicy.matchesTarget(target, "car"))
            assertFalse(BtDialPolicy.allows(target, "car", false, false, null))
            assertFalse(BtDialPolicy.allows(target, "car", false, true, "car"))
        }
    }

    @Test fun inboundRequiresTheSelectedPeer() {
        assertFalse(BtDialPolicy.matchesTarget("new-car", "previous-car"))
        assertFalse(BtDialPolicy.matchesTarget("car", null))
        assertTrue(BtDialPolicy.matchesTarget("CAR", "car"))
    }

    @Test fun explicitTargetNeverBroadensAfterFailuresOrDuringRecovery() {
        repeat(8) {
            assertFalse(BtDialPolicy.allows("car", "headset", false, false, null))
            assertFalse(BtDialPolicy.allows("car", "other-car", false, true, "other-car"))
        }
        assertTrue(BtDialPolicy.allows("CAR", "car", false, false, null))
    }
    @Test fun newInboundOrProjectionStopsDialingExceptForTargetRecovery() {
        assertTrue(BtDialPolicy.allows("car", "car", false, false, null))
        assertFalse(BtDialPolicy.allows("car", "car", true, false, null))
        assertFalse(BtDialPolicy.allows("car", "car", false, true, null))
        assertTrue(BtDialPolicy.allows("car", "car", false, true, "car"))
        assertFalse(BtDialPolicy.allows(null, "headset", false, true, "car"))
    }
}
