package io.github.shaonialife.carptocar.carlife

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build

/** 每轮接管只判定一次。由 CarLifeHijack 在同一把锁内调用。 */
internal class CarLifeLaunchGate {
    private enum class State { PASSIVE, WAITING, DONE }

    private var state = State.PASSIVE

    fun request(alreadyConnected: Boolean) {
        if (state == State.PASSIVE) state = if (alreadyConnected) State.DONE else State.WAITING
    }

    fun takeIfNeeded(controlConnected: Boolean): Boolean {
        if (state != State.WAITING) return false
        state = State.DONE
        return !controlConnected
    }
}

/** 只打开手机厂商提供的车联入口。用户是否还需点连接，由车联应用决定。 */
internal object CarLifeLauncher {
    internal data class Entry(val pkg: String, val activity: String, val action: String? = null)

    private fun entriesFor(name: String): List<Entry> =
        when (name.lowercase()) {
            "oppo", "oneplus", "realme" -> listOf(Entry("com.oplus.ocar", "com.oplus.ocar.CarlifeActivity"))
            "xiaomi", "redmi", "poco" -> listOf(Entry("com.miui.carlink", "com.miui.carlink.castfwk.usb.CarlifeAdbActivity"))
            "vivo", "iqoo" ->
                listOf(
                    Entry(
                        "com.vivo.carlauncher",
                        "com.vivo.connectguide.activity.connect.CarLifeWlanConnectActivity",
                        "vivo.carlauncher.intent.action.CARLIFE_WLAN",
                    ),
                )
            "honor" ->
                listOf(
                    Entry("com.hihonor.auto", "com.hihonor.auto.settings.ManagerActivity"),
                    Entry("com.hihonor.auto", "com.hihonor.auto.SupportCarListActivity"),
                )
            else -> emptyList()
        }

    internal fun entries(brand: String, manufacturer: String): List<Entry> =
        entriesFor(brand).ifEmpty { entriesFor(manufacturer) }

    fun open(context: Context, log: (String) -> Unit) {
        for (entry in entries(Build.BRAND, Build.MANUFACTURER)) {
            val intent = Intent(entry.action)
                .setClassName(entry.pkg, entry.activity)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                log("CARLIFE: 已请求打开 ${entry.activity}，等待本机引擎")
                return
            } catch (_: ActivityNotFoundException) {
                log("CARLIFE: 车联入口不存在 ${entry.activity}")
            } catch (_: SecurityException) {
                log("CARLIFE: 系统拒绝打开 ${entry.activity}")
            }
        }
    }
}
