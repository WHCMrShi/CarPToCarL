package io.github.shaonialife.carptocar.iap2

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.telecom.TelecomManager
import io.github.shaonialife.carptocar.iap2.Q4LiveCalls.Action
import io.github.shaonialife.carptocar.media.Q4CallNotifications

internal class AndroidPhoneSource(
    private val context: Context,
    private val log: (String) -> Unit,
) : Q4PhoneSource {
    private var liveCalls: Q4LiveCalls? = null

    override fun listen(includeCalls: Boolean, publish: (Q4PhoneSnapshot) -> Unit): AutoCloseable {
        val main = context.mainExecutor
        var monitor: Q4CellularMonitor? = null
        var notifications: AutoCloseable? = null
        main.execute {
            var snapshot = Q4PhoneSnapshot()
            val dialers = if (includeCalls) {
                val telecom = context.getSystemService(TelecomManager::class.java)
                setOfNotNull(telecom?.defaultDialerPackage, telecom?.systemDialerPackage)
            } else emptySet()
            val calls = if (includeCalls) Q4LiveCalls(dialers) else null
            fun changed(next: List<Q4CallUpdate>) {
                if (next != snapshot.calls) {
                    snapshot = snapshot.copy(calls = next)
                    publish(snapshot)
                }
            }
            val cellular = Q4CellularMonitor(
                context, log,
                onUpdate = {
                    snapshot = snapshot.copy(cellular = it)
                    publish(snapshot)
                },
                onCallState = { state ->
                    if (calls != null) {
                        log("Q4 电话：默认订阅回调 state=$state")
                        changed(calls.phoneState(state))
                    }
                },
            )
            if (!cellular.start()) return@execute
            monitor = cellular
            if (calls != null) {
                liveCalls = calls
                notifications = Q4CallNotifications.subscribe { notices ->
                    val matched = notices.count { it.packageName in dialers }
                    log("Q4 电话：CallStyle 总数=${notices.size} 拨号器=$matched")
                    changed(calls.notifications(notices))
                }
            }
        }
        return AutoCloseable {
            main.execute {
                liveCalls = null
                notifications?.close()
                monitor?.stop()
            }
        }
    }

    override fun control(callId: String, answer: Boolean) {
        context.mainExecutor.execute {
            val target = liveCalls?.target(callId, answer)
            if (target == null) {
                log("Q4 电话键：通话已变更或当前状态不支持该操作")
                return@execute
            }
            val intent = if (answer) target.notice?.answer else target.notice?.end
            val result = try {
                when {
                    intent != null -> {
                        intent.send()
                        "CallStyle 已提交"
                    }
                    target.canUseTelecom -> controlMobile(target.action)
                    else -> "该通话没有可用的通知动作"
                }
            } catch (_: PendingIntent.CanceledException) {
                "通话通知动作已撤销"
            } catch (_: SecurityException) {
                "系统拒绝执行"
            }
            log("Q4 电话键：${target.action} $result")
        }
    }

    // 不要求成为默认拨号器。仅在单路蜂窝通话没有 CallStyle 动作时使用公开 Telecom API。
    @Suppress("DEPRECATION")
    private fun controlMobile(action: Action): String {
        if (context.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            return "未授权接听电话"
        }
        val manager = context.getSystemService(TelecomManager::class.java) ?: return "系统电话服务不可用"
        if (action == Action.ANSWER) {
            manager.acceptRingingCall()
        } else if (!manager.endCall()) {
            return "Telecom 未结束通话"
        }
        return "Telecom 已提交"
    }
}
