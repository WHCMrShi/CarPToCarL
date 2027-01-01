package io.github.shaonialife.carptocar.iap2

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.MainThread
import io.github.shaonialife.carptocar.iap2.CommunicationsUpdate.Registration

/** 只在车机订阅期间使用。启动、停止和两类回调都在主线程，跟随系统默认蜂窝订阅。 */
internal class Q4CellularMonitor(
    private val context: Context,
    private val log: (String) -> Unit,
    private val onUpdate: (CommunicationsUpdate) -> Unit,
    private val onCallState: (Int) -> Unit,
) {
    private val phones = context.getSystemService(TelephonyManager::class.java)
    private var callback: Listener? = null
    private var current = CommunicationsUpdate()

    @MainThread
    fun start(): Boolean {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            log("Q4 电话：未授权，跳过电话和蜂窝状态同步")
            return false
        }
        if (phones == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) {
            onUpdate(CommunicationsUpdate(cellular = false))
            return true
        }
        // 注册后 Android 会回调当前状态，不根据运营商名称猜注册状态。
        current = CommunicationsUpdate(cellular = true, voiceCapable = phones.isVoiceCapable)
        val listener = Listener(phones)
        try {
            phones.registerTelephonyCallback(context.mainExecutor, listener)
            callback = listener
        } catch (error: SecurityException) {
            log("Q4 电话：系统拒绝监听 ${error.message}")
            return false
        } catch (error: IllegalStateException) {
            log("Q4 电话：无法注册监听 ${error.message}")
            return false
        }
        return true
    }

    @MainThread
    fun stop() {
        val previous = callback ?: return
        callback = null
        phones?.unregisterTelephonyCallback(previous)
    }

    private fun airplaneMode(): Boolean =
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

    private inner class Listener(private val manager: TelephonyManager) :
        TelephonyCallback(),
        TelephonyCallback.ServiceStateListener,
        TelephonyCallback.SignalStrengthsListener,
        TelephonyCallback.CallStateListener {
        override fun onServiceStateChanged(serviceState: ServiceState) {
            if (callback !== this) return
            publish(
                current.copy(
                    airplaneMode = airplaneMode(),
                    registration = cellularRegistration(
                        serviceState.state, serviceState.roaming, serviceState.isSearching,
                    ),
                    operator = manager.networkOperatorName?.takeIf { it.isNotBlank() },
                ),
            )
        }

        override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
            if (callback === this) publish(current.copy(signalLevel = signalStrength.level))
        }

        override fun onCallStateChanged(state: Int) {
            if (callback !== this) return
            onCallState(state)
        }
    }

    private fun publish(next: CommunicationsUpdate) {
        if (current == next) return
        current = next
        // 信号回调可能先到。收到首个 ServiceState 后再一并报告注册状态与信号。
        if (next.airplaneMode != null) onUpdate(next)
    }
}

internal fun cellularRegistration(
    state: Int,
    roaming: Boolean,
    searching: Boolean,
): Registration = when (state) {
    ServiceState.STATE_IN_SERVICE -> if (roaming) Registration.ROAMING else Registration.HOME
    ServiceState.STATE_EMERGENCY_ONLY -> Registration.EMERGENCY_ONLY
    ServiceState.STATE_OUT_OF_SERVICE -> if (searching) Registration.SEARCHING else Registration.NOT_REGISTERED
    ServiceState.STATE_POWER_OFF -> Registration.NOT_REGISTERED
    else -> Registration.UNKNOWN
}
