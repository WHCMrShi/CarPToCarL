package io.github.shaonialife.carptocar.carlife

import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import io.github.shaonialife.carptocar.bt.AppUiPresence
import java.util.concurrent.atomic.AtomicReference

/** 同轮首次请求后连续八次 7240 拒连才允许前台补拉一次。除控制端口接通外，由接管方串行调用。 */
internal class CarLifeLaunchGate(private val current: () -> Boolean) {
    enum class Attempt { FIRST, RETRY }

    private val next = AtomicReference<Attempt?>(Attempt.FIRST)
    private var allowRetry = true
    private var queued = false
    var refusals = 0
        private set

    private fun eligible(foregroundUnlocked: Boolean): Attempt? {
        val attempt = next.get() ?: return null
        if (attempt == Attempt.RETRY && (refusals < 8 || !foregroundUnlocked)) return null
        return attempt.takeIf { current() }
    }

    fun shouldQueue(refused: Boolean, foregroundUnlocked: Boolean): Boolean {
        if (next.get() == Attempt.RETRY) refusals = if (refused) refusals + 1 else 0
        if (queued || eligible(foregroundUnlocked) == null) return false
        queued = true
        return true
    }

    fun takeQueued(foregroundUnlocked: Boolean): Attempt? {
        if (!queued) return null
        queued = false
        val attempt = eligible(foregroundUnlocked) ?: return null
        val following = if (attempt == Attempt.FIRST && allowRetry) Attempt.RETRY else null
        return attempt.takeIf { next.compareAndSet(attempt, following) }
    }

    fun withdrawQueued() {
        queued = false
    }

    /** 真实控制连接一旦建立，后续通道故障、握手失败或换屏均不得再自动拉起。 */
    fun connected() = next.set(null)

    fun close() {
        next.set(null)
        queued = false
    }

    /** 用户同意重连媒体时只允许一次新请求。迟到的主线程任务仍握有旧实例。 */
    fun forManualReconnect(): CarLifeLaunchGate {
        close()
        return CarLifeLaunchGate(current).also { it.allowRetry = false }
    }
}

/** 只打开手机厂商提供的车联入口。用户是否还需点连接，由车联应用决定。 */
internal object CarLifeLauncher {
    const val AUTO_OPEN = "carlife_auto_open"
    enum class Result { SUBMITTED, REJECTED, MISSING }

    /** 每轮拨号和主线程提交前都重新采样，兼容 onResume 先于解锁。 */
    data class Presence(val visible: Boolean, val locked: Boolean, val interactive: Boolean) {
        val foregroundUnlocked get() = visible && !locked && interactive
    }

    fun presence(context: Context): Presence {
        val lock = context.getSystemService(KeyguardManager::class.java)
        return Presence(
            AppUiPresence.isVisible,
            lock == null || lock.isKeyguardLocked || lock.isDeviceLocked,
            context.getSystemService(PowerManager::class.java)?.isInteractive == true,
        )
    }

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

    fun open(context: Context, log: (String) -> Unit): Result {
        var result = Result.MISSING
        for (entry in entries(Build.BRAND, Build.MANUFACTURER)) {
            val intent = Intent(entry.action)
                .setClassName(entry.pkg, entry.activity)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                log("CARLIFE: 已请求打开 ${entry.activity}，等待本机引擎")
                return Result.SUBMITTED
            } catch (_: ActivityNotFoundException) {
                log("CARLIFE: 车联入口不存在 ${entry.activity}")
            } catch (_: SecurityException) {
                result = Result.REJECTED
                log("CARLIFE: 系统拒绝打开 ${entry.activity}")
            }
        }
        return result
    }
}
