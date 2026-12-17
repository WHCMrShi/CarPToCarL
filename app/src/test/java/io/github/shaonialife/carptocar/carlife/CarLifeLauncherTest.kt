package io.github.shaonialife.carptocar.carlife

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeLauncherTest {
    @Test
    fun unavailableLocalEngineOpensOnlyOnceDuringRetries() {
        val gate = CarLifeLaunchGate { true }
        assertTrue(gate.shouldQueue(controlConnected = false))
        assertFalse(gate.shouldQueue(controlConnected = false))
        assertTrue(gate.takeQueued())
        assertFalse(gate.takeQueued())
        assertFalse(gate.shouldQueue(controlConnected = false))
    }

    @Test
    fun realControlConnectionSuppressesEvenAnAlreadyQueuedLaunch() {
        for (alreadyQueued in listOf(false, true)) {
            val gate = CarLifeLaunchGate { true }
            if (alreadyQueued) assertTrue(gate.shouldQueue(controlConnected = false))
            assertFalse(gate.shouldQueue(controlConnected = true))
            assertFalse(gate.takeQueued())
            assertFalse(gate.shouldQueue(controlConnected = false))
        }
    }

    @Test
    fun retiredProjectionCannotOpenTheEngineAfterRebuild() {
        val old = io.github.shaonialife.carptocar.util.ConnectionResources()
        val gate = CarLifeLaunchGate { !old.isClosed }
        assertTrue(gate.shouldQueue(controlConnected = false))
        old.close()
        val rebuilt = CarLifeLaunchGate { true }
        assertTrue(rebuilt.shouldQueue(controlConnected = false))
        assertFalse(gate.takeQueued())
        assertTrue(rebuilt.takeQueued())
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
