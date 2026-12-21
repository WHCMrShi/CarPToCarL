package io.github.shaonialife.carptocar.carlife

import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import io.github.shaonialife.carptocar.bt.AppUiPresence
import io.github.shaonialife.carptocar.carlife.CarLifeHijack.RecoveryHint
import java.util.concurrent.atomic.AtomicReference

/** 同轮首次请求后连续八次 7240 拒连才允许前台补拉一次。除控制端口接通外，由接管方串行调用。 */
internal class CarLifeLaunchGate(
    private val autoOpen: () -> Boolean = { true },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val current: () -> Boolean,
) {
    enum class Attempt { FIRST, RETRY, MANUAL }

    private enum class Step(val attempt: Attempt? = null) {
        FIRST(Attempt.FIRST), RETRY(Attempt.RETRY), RETRIED, MANUAL(Attempt.MANUAL), COMPLETE,
    }

    private val next = AtomicReference<Step?>(Step.FIRST)
    private var allowRetry = true
    private var lastResult: CarLifeLauncher.Result? = null
    private var sentAt = 0L
    private var failedAt: Long? = null
    private var foreground = false
    var queuedTicket: Any? = null
        private set
    var refusals = 0
        private set

    /** 仅用实际拨号结果推进提示。混合超时只提示，不计作连续拒连。 */
    fun recoveryHint(): RecoveryHint? {
        val step = next.get() ?: return null
        if (!allowRetry || !current() || queuedTicket != null || step == Step.MANUAL) return null
        if (!autoOpen()) return RecoveryHint.AUTO_OPEN_OFF
        if (lastResult == CarLifeLauncher.Result.MISSING || lastResult == CarLifeLauncher.Result.REJECTED) {
            return RecoveryHint.OPEN_MANUALLY
        }
        val waited = (failedAt ?: return null) - sentAt
        return when {
            step == Step.RETRY && refusals >= 8 && !foreground -> RecoveryHint.RETURN_TO_APP
            step == Step.RETRY && waited >= 12_000 -> RecoveryHint.STILL_WAITING
            step == Step.RETRIED && waited >= 1_500 && lastResult == CarLifeLauncher.Result.SUBMITTED ->
                RecoveryHint.RETRY_AVAILABLE
            step == Step.COMPLETE && waited >= 1_500 -> RecoveryHint.OPEN_MANUALLY
            else -> null
        }
    }

    /** 同一拨号循环再直连一次，仍不可用才允许主线程处理用户请求。 */
    fun requestManualLaunch(): Boolean =
        recoveryHint() == RecoveryHint.RETRY_AVAILABLE && next.compareAndSet(Step.RETRIED, Step.MANUAL)

    private fun eligible(foregroundUnlocked: Boolean): Step? {
        val step = next.get() ?: return null
        if (step.attempt == null || lastResult == CarLifeLauncher.Result.MISSING) return null
        if (step != Step.FIRST && !foregroundUnlocked) return null
        if (step == Step.RETRY && refusals < 8) return null
        return step.takeIf { current() && autoOpen() }
    }

    fun shouldQueue(refused: Boolean, foregroundUnlocked: Boolean): Boolean {
        foreground = foregroundUnlocked
        failedAt = nowMs()
        if (!foregroundUnlocked) withdrawManual()
        if (next.get() == Step.RETRY) refusals = if (refused) refusals + 1 else 0
        if (queuedTicket != null) return false
        if (eligible(foregroundUnlocked) == null) {
            withdrawQueued()
            return false
        }
        queuedTicket = Any()
        return true
    }

    fun takeQueued(foregroundUnlocked: Boolean): Attempt? {
        if (queuedTicket == null) return null
        queuedTicket = null
        foreground = foregroundUnlocked
        val step = eligible(foregroundUnlocked) ?: run {
            withdrawQueued()
            return null
        }
        val following = when (step) {
            Step.FIRST -> if (allowRetry) Step.RETRY else null
            Step.RETRY -> Step.RETRIED
            Step.MANUAL -> Step.COMPLETE
            else -> return null
        }
        if (!next.compareAndSet(step, following)) return null
        sentAt = nowMs()
        failedAt = null
        lastResult = null
        return step.attempt
    }

    fun recordResult(result: CarLifeLauncher.Result) {
        lastResult = result
    }

    /** 离开前台即撤回这一点击，回到前台也不能恢复它。首次自动请求仍按原策略执行。 */
    fun withdrawManual(): Boolean {
        if (next.get() != Step.MANUAL) return false
        withdrawQueued()
        return true
    }

    fun withdrawQueued() {
        queuedTicket = null
        next.compareAndSet(Step.MANUAL, Step.RETRIED)
    }

    /** 真实控制连接一旦建立，后续通道故障、握手失败或换屏均不得再自动拉起。 */
    fun connected() = next.set(null)

    fun close() {
        next.set(null)
        queuedTicket = null
    }

    /** 用户同意重连媒体时只允许一次新请求。迟到的主线程任务仍握有旧实例。 */
    fun forManualReconnect(): CarLifeLaunchGate {
        close()
        return CarLifeLaunchGate(autoOpen, nowMs, current).also { it.allowRetry = false }
    }
}

/** 只打开手机厂商提供的车联入口。用户是否还需点连接，由车联应用决定。 */
internal object CarLifeLauncher {
    const val AUTO_OPEN = "carlife_auto_open"
    enum class Result { SUBMITTED, REJECTED, MISSING }

    /** 每轮拨号和主线程提交前都重新采样，兼容 onResume 先于解锁。 */
    data class Presence(val visible: Boolean, val locked: Boolean, val interactive: Boolean) {
        val unlocked get() = !locked && interactive
        val foregroundUnlocked get() = visible && unlocked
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
