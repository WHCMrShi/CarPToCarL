package io.github.shaonialife.carptocar.widget

import android.Manifest
import android.app.Instrumentation
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Path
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
import io.github.shaonialife.carptocar.service.CarPlayService
import java.io.File
import java.util.concurrent.FutureTask
import kotlin.math.roundToInt

/** Binds temporary instances to a private test host; the user's launcher layout is untouched. */
internal class ConnectionWidgetFixture(private val instrumentation: Instrumentation, private val capturePreviews: Boolean) {
    private val context = instrumentation.targetContext
    private val manager = AppWidgetManager.getInstance(context)
    private val host = AppWidgetHost(context, 0x513457)

    fun run() {
        check(!SessionController.connectionRequested && !SessionController.isSessionRunning())
        val mainActivity = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        try {
            host.startListening()
            val widget = bind()
            await("2×2, 4×2 and resize") {
                layoutMatches(widget, 300, LinearLayout.HORIZONTAL) && layoutMatches(widget, 140, LinearLayout.VERTICAL)
            }
            main { WideConnectionWidget.requireSetup(context, R.string.widget_permissions_hint) }
            await("missing permissions are actionable") {
                hasAction(widget, R.string.widget_setup)
            }
            main { WideConnectionWidget.clearSetupHint(context) }
            awaitIdle(widget)
            main {
                root(widget).performClick()
                root(widget).performClick()
            }
            await("compact card can cancel the current session") {
                SessionController.connectionRequested && layoutMatches(widget, 150, LinearLayout.VERTICAL) &&
                    hasAction(widget, R.string.widget_cancel)
            }
            main { capture(widget, "compact") }
            await("expanding retains the active session") {
                layoutMatches(widget, 300, LinearLayout.HORIZONTAL) && hasAction(widget, R.string.widget_cancel)
            }
            main {
                root(widget).performClick()
                root(widget).performClick()
            }
            awaitIdle(widget)
            main { root(widget).performClick() }
            await("can start again after cancelling") { SessionController.connectionRequested && hasAction(widget, R.string.widget_cancel) }
            // Exercise the connected card's real PendingIntent against running connection work, without a vehicle.
            main {
                WideConnectionWidget.publish(context, manager, intArrayOf(widget.appWidgetId),
                    WideConnectionWidget.State(WideConnectionWidget.Action.DISCONNECT, context.getString(R.string.widget_sending)))
            }
            await("connected card can disconnect") {
                if (!layoutMatches(widget, 300, LinearLayout.HORIZONTAL) || !hasAction(widget, R.string.widget_disconnect)) {
                    return@await false
                }
                capture(widget, "wide")
                root(widget).performClick()
            }
            awaitIdle(widget)
            check(mainActivity.hits == 0) { "A widget click opened MainActivity" }
        } finally {
            main {
                if (CarPlayService.connectionActive()) {
                    CarIdleGuard.shutdown(context, "结束桌面组件连接测试", killProcess = false, suppressAutoStart = false)
                } else if (CarPlayService.checkingWidgetStart) {
                    CarPlayService.stop(context)
                }
            }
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

    private fun hasAction(widget: AppWidgetHostView, label: Int) =
        widget.findViewById<TextView>(R.id.widget_action)?.text == context.getString(label)

    private fun awaitIdle(widget: AppWidgetHostView) = await("widget returns to idle") {
        !CarPlayService.connectionActive() && !CarPlayService.checkingWidgetStart && hasAction(widget, R.string.widget_connect)
    }

    private fun capture(widget: AppWidgetHostView, size: String) {
        if (!capturePreviews) return
        val card = root(widget)
        val bitmap = Bitmap.createBitmap(card.width, card.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        // The private host is measured offscreen. The first draw normally sets these bounds.
        card.background.setBounds(0, 0, card.width, card.height)
        val outline = Outline().also { card.outlineProvider.getOutline(card, it) }
        check(outline.radius > 0) { "No rounded outline for the $size widget" }
        canvas.clipPath(Path().apply {
            addRoundRect(0f, 0f, card.width.toFloat(), card.height.toFloat(), outline.radius, outline.radius, Path.Direction.CW)
        })
        card.draw(canvas)
        check(bitmap.getPixel(card.width / 2, card.height / 2) != 0) { "Empty $size widget render" }
        File(context.cacheDir, "widget-fixture-$size.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun layoutMatches(view: AppWidgetHostView, width: Int, orientation: Int): Boolean {
        fun spec(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * context.resources.displayMetrics.density).roundToInt(), View.MeasureSpec.EXACTLY)
        view.measure(spec(width), spec(150))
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
