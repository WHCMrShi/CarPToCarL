package io.github.shaonialife.carptocar.widget

import android.Manifest
import android.app.Instrumentation
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.Bundle
import android.os.SystemClock
import android.util.SizeF
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import io.github.shaonialife.carptocar.MainActivity
import io.github.shaonialife.carptocar.R
import io.github.shaonialife.carptocar.SessionController
import io.github.shaonialife.carptocar.bt.CarIdleGuard
import java.util.concurrent.FutureTask
import kotlin.math.roundToInt

/** Binds temporary instances to a private test host; the user's launcher layout is untouched. */
internal class ConnectionWidgetFixture(private val instrumentation: Instrumentation) {
    private val context = instrumentation.targetContext
    private val manager = AppWidgetManager.getInstance(context)
    private val host = AppWidgetHost(context, 0x513457)

    fun run() {
        check(!SessionController.connectionRequested && !SessionController.isSessionRunning())
        val previousLog = SessionController.logEnabled
        val mainActivity = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        try {
            host.startListening()
            val widget = bind()
            await("2×2, 4×2 and resize") {
                layoutMatches(widget, 300, LinearLayout.HORIZONTAL) && layoutMatches(widget, 140, LinearLayout.VERTICAL)
            }
            main { WideConnectionWidget.requireSetup(context, R.string.widget_permissions_hint) }
            await("missing permissions are actionable") {
                widget.findViewById<TextView>(R.id.widget_title).text == context.getString(R.string.widget_setup)
            }
            main { WideConnectionWidget.clearSetupHint(context) }
            await("setup can be retried") {
                widget.findViewById<TextView>(R.id.widget_title).text == context.getString(R.string.widget_connect)
            }
            SessionController.logEnabled = true
            main { root(widget).performClick() }
            await("widget starts a connection without MainActivity") { SessionController.connectionRequested }
            await("expanding retains the active session") {
                layoutMatches(widget, 300, LinearLayout.HORIZONTAL) &&
                    widget.findViewById<TextView>(R.id.widget_title).text != context.getString(R.string.widget_connect)
            }
            main { root(widget).performClick() }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(400)
            check(SessionController.logText().lineSequence().count { "CONNECT-DIAG: start requested" in it } == 1)
            check(mainActivity.hits == 0) { "A widget click opened MainActivity" }
            main { CarIdleGuard.shutdown(context, "结束桌面组件连接测试", killProcess = false, suppressAutoStart = false) }
            await("widget returns to idle") {
                widget.findViewById<TextView>(R.id.widget_title).text == context.getString(R.string.widget_connect)
            }
        } finally {
            if (SessionController.connectionRequested) main {
                CarIdleGuard.shutdown(context, "结束桌面组件连接测试", killProcess = false, suppressAutoStart = false)
            }
            SessionController.logEnabled = previousLog
            instrumentation.removeMonitor(mainActivity)
            host.stopListening()
            host.deleteHost()
        }
    }

    private fun bind(): AppWidgetHostView {
        val component = ComponentName(context, WideConnectionWidget::class.java)
        val info = manager.getInstalledProvidersForPackage(context.packageName, android.os.Process.myUserHandle()).single()
        check(info.provider == component && info.targetCellWidth == 4 && info.targetCellHeight == 2 && info.updatePeriodMillis == 0)
        check(info.loadDescription(context).isNullOrEmpty() && info.previewLayout == R.layout.widget_connection_preview)
        val id = host.allocateAppWidgetId()
        val options = Bundle().apply {
            putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, arrayListOf(SizeF(140f, 130f), SizeF(300f, 130f)))
        }
        instrumentation.uiAutomation.adoptShellPermissionIdentity(Manifest.permission.BIND_APPWIDGET)
        try {
            check(manager.bindAppWidgetIdIfAllowed(id, info.profile, component, options))
        } finally {
            instrumentation.uiAutomation.dropShellPermissionIdentity()
        }
        return main { host.createView(context, id, info) }
    }

    private fun root(hostView: AppWidgetHostView): LinearLayout = hostView.findViewById(android.R.id.background)

    private fun layoutMatches(view: AppWidgetHostView, width: Int, orientation: Int): Boolean {
        fun spec(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * context.resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY)
        view.measure(spec(width), spec(130))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val card = view.findViewById<LinearLayout>(android.R.id.background) ?: return false
        return card.orientation == orientation && card.hasOnClickListeners()
    }

    private fun await(label: String, condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 8_000
        while (!main(condition)) {
            check(SystemClock.uptimeMillis() < until) { "Timed out: $label" }
            SystemClock.sleep(40)
        }
    }

    private fun <T> main(block: () -> T): T = FutureTask(block).also { instrumentation.runOnMainSync(it) }.get()
}
