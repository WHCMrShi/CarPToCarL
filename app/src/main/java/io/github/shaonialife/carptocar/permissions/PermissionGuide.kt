package io.github.shaonialife.carptocar.permissions

import android.Manifest.permission
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import io.github.shaonialife.carptocar.R
import io.github.shaonialife.carptocar.media.MediaListenerService
import io.github.shaonialife.carptocar.ui.DarkMessageDialog

/** One foreground flow; system results are rechecked, never inferred from RESULT_OK. */
internal class PermissionGuide(
    private val activity: AppCompatActivity,
    private val onFinished: () -> Unit,
    private val report: (String) -> Unit,
) {
    private val prefs by lazy { activity.getSharedPreferences("permission_guide", 0) }
    private var waiting = false
    private var dialog: androidx.appcompat.app.AlertDialog? = null
    private var approach = false
    private var completed = false
    val active: Boolean get() = !completed

    private val runtime = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        waiting = false
        report("权限引导：运行时申请结束，未授权项可在系统设置中补充")
        advance()
    }
    private val settings = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        waiting = false
        advance()
    }

    fun restore(state: Bundle?) {
        waiting = state?.getBoolean("guideWaiting") ?: false
        approach = state?.getBoolean("guideManual") ?: false
        completed = prefs.getInt("step", 0) == PermissionGuidePlan.DONE && !waiting
    }

    fun save(state: Bundle) {
        state.putBoolean("guideWaiting", waiting)
        state.putBoolean("guideManual", approach)
    }

    fun attempted(permission: String): Boolean = permission in attemptedPermissions()

    fun markAttempted(permissions: Collection<String>) {
        prefs.edit().putStringSet("attempted", attemptedPermissions() + permissions).commit()
    }

    private fun attemptedPermissions(): Set<String> = prefs.getStringSet("attempted", emptySet())!!.toSet()

    fun openForApproach() {
        if (waiting || dialog?.isShowing == true) return
        approach = true
        completed = false
        prefs.edit().putInt("step", PermissionGuidePlan.RUNTIME).commit()
        advance()
    }

    fun advance() {
        if (!active || waiting || dialog?.isShowing == true || activity.isFinishing || activity.isDestroyed) return
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        when (val step = prefs.getInt("step", 0)) {
            PermissionGuidePlan.INTRO -> {
                if (missingRuntime().isEmpty() && granted(PermissionGuidePlan.OVERLAY) &&
                    granted(PermissionGuidePlan.BATTERY) && granted(PermissionGuidePlan.MEDIA)) {
                    finish()
                    return
                }
                show("连接权限", activity.getString(R.string.widget_permissions_hint) + "。位置仅用于识别车机热点，不读取坐标。\n" +
                    "通知和电话权限可选。电话用于显示信号和控制通话，不读取通讯录或通话记录。",
                    "开始设置", { moveNext(step); advance() }, { finish() })
            }
            PermissionGuidePlan.RUNTIME -> {
                val missing = missingRuntime()
                val request = PermissionGuidePlan.runtimeRequest(missing, attemptedPermissions())
                moveNext(step)
                if (request.isNotEmpty()) {
                    markAttempted(request)
                    waiting = true
                    runtime.launch(request.toTypedArray())
                } else advance()
            }
            PermissionGuidePlan.APP_START -> {
                // 厂商开关不能用 canDrawOverlays 判断。与之前拒绝的权限共用一次应用详情跳转。
                val missing = missingRuntime()
                val labels = buildList {
                    if (permission.BLUETOOTH_CONNECT in missing || permission.NEARBY_WIFI_DEVICES in missing) add("附近设备")
                    if (permission.ACCESS_FINE_LOCATION in missing) add("精确位置")
                    if (permission.POST_NOTIFICATIONS in missing) add("通知")
                }
                val reminder = if (labels.isEmpty()) "" else "请允许${labels.joinToString("、")}。\n"
                val switches = if (java.util.Locale.getDefault().language == "en") {
                    "Auto launch、Display pop-ups while in background"
                } else "自启动、后台弹出界面"
                show("自动启动设置", "${reminder}如有以下选项，请开启\n$switches", activity.getString(R.string.open_settings), {
                    moveNext(step)
                    launchSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()),
                        Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS))
                }, { finish() })
            }
            PermissionGuidePlan.OVERLAY, PermissionGuidePlan.BATTERY, PermissionGuidePlan.MEDIA -> {
                if (granted(step)) {
                    moveNext(step)
                    advance()
                    return
                }
                val (title, text) = when (step) {
                    PermissionGuidePlan.OVERLAY -> "悬浮窗（可选）" to "允许显示在其他应用上层，用于暗幕和后台打开车联。"
                    PermissionGuidePlan.BATTERY -> "后台运行（可选）" to "忽略电池优化，便于自动连接。"
                    else -> "通知使用权（可选）" to
                        "读取歌名和播放状态。另有电话权限时，可显示来电姓名和号码，用方向盘接听、拒接或挂断。"
                }
                show(title, text, activity.getString(R.string.open_settings), {
                    moveNext(step)
                    val intent = when (step) {
                        PermissionGuidePlan.OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri())
                        PermissionGuidePlan.BATTERY -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri())
                        else -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, MediaListenerService.componentName(activity).flattenToString())
                    }
                    launchSettings(intent, when (step) {
                        PermissionGuidePlan.OVERLAY -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                        PermissionGuidePlan.BATTERY -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        else -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    })
                }, { moveNext(step); advance() })
            }
            else -> finish() // 包括旧版尚未完成的独立电话步骤。
        }
    }

    private fun launchSettings(intent: Intent, fallback: Intent? = null) {
        waiting = true
        try {
            settings.launch(intent)
        } catch (_: Exception) {
            if (fallback != null) {
                try { settings.launch(fallback); return } catch (_: Exception) { /* Continue below. */ }
            }
            waiting = false
            report("无法打开系统授权页，可稍后在系统设置中授权")
            advance()
        }
    }

    private fun packageUri() = Uri.parse("package:${activity.packageName}")
    private fun moveNext(step: Int) {
        prefs.edit().putInt("step", PermissionGuidePlan.next(step, approach)).commit()
    }

    private fun finish() {
        completed = true
        prefs.edit().putInt("step", PermissionGuidePlan.DONE).commit()
        report("权限引导已结束；未授权项可在系统设置中补充")
        onFinished()
    }

    private fun granted(step: Int): Boolean = when (step) {
        PermissionGuidePlan.OVERLAY -> Settings.canDrawOverlays(activity)
        PermissionGuidePlan.BATTERY -> activity.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(activity.packageName)
        PermissionGuidePlan.MEDIA -> activity.getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(MediaListenerService.componentName(activity))
        else -> false
    }

    private fun missingRuntime() = PermissionGuidePlan.missingRuntime(approach) {
        ContextCompat.checkSelfPermission(activity, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun show(title: String, message: String, action: String, accept: () -> Unit, skip: () -> Unit) {
        fun later(block: () -> Unit) {
            // DarkMessageDialog dismisses after its action; advance on the next UI turn.
            dialog = null
            activity.window.decorView.post(block)
        }
        dialog = DarkMessageDialog.show(activity, title, message, listOf(
            DarkMessageDialog.Action("跳过") { later(skip) },
            DarkMessageDialog.Action(action, DarkMessageDialog.Emphasis.PRIMARY) { later(accept) },
        ), onCancel = { later(skip) })
    }

    fun close() { dialog?.dismiss(); dialog = null }
}
