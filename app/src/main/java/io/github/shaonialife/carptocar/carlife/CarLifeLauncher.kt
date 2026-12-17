package io.github.shaonialife.carptocar.carlife

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build

/** 同轮只排队一次。主线程执行前若已连上 7240 或投屏失效，取消拉起。由接管方串行调用。 */
internal class CarLifeLaunchGate(private val current: () -> Boolean) {
    private enum class State { FIRST, QUEUED, DONE }

    private var state = State.FIRST

    fun shouldQueue(controlConnected: Boolean): Boolean {
        if (controlConnected) state = State.DONE
        if (state != State.FIRST) return false
        state = State.QUEUED
        return true
    }

    fun takeQueued(): Boolean {
        if (state != State.QUEUED) return false
        state = State.DONE
        return current()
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
