package io.github.shaonialife.carptocar.carlife

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeLauncherTest {
    @Test
    fun startupOnlyWaitsAndConnectionOpensOnceEvenWithRepeatedSetup() {
        val gate = CarLifeLaunchGate()
        assertFalse(gate.takeIfNeeded(controlConnected = false))
        gate.request(alreadyConnected = false)
        assertTrue(gate.takeIfNeeded(controlConnected = false))
        gate.request(alreadyConnected = false)
        assertFalse(gate.takeIfNeeded(controlConnected = false))
    }

    @Test
    fun existingSourceAndControlSuccessBothSuppressLaunch() {
        val warm = CarLifeLaunchGate()
        warm.request(alreadyConnected = true)
        assertFalse(warm.takeIfNeeded(controlConnected = false))

        val cold = CarLifeLaunchGate()
        cold.request(alreadyConnected = false)
        assertFalse(cold.takeIfNeeded(controlConnected = true))
        cold.request(alreadyConnected = false)
        assertFalse(cold.takeIfNeeded(controlConnected = false))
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
