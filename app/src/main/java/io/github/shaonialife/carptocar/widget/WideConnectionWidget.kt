package io.github.shaonialife.carptocar.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.core.os.BundleCompat
import io.github.shaonialife.carptocar.MainActivity
import io.github.shaonialife.carptocar.R
import io.github.shaonialife.carptocar.SessionController
import io.github.shaonialife.carptocar.bt.CarIdleGuard
import io.github.shaonialife.carptocar.carlife.CarLifeHijack
import io.github.shaonialife.carptocar.service.CarPlayService

class WideConnectionWidget : AppWidgetProvider() {
    internal enum class Action(val title: Int, val label: Int) {
        CONNECT(R.string.connection_status_idle, R.string.widget_connect),
        CANCEL(R.string.connection_status_connecting, R.string.widget_cancel),
        DISCONNECT(R.string.connection_status_connected, R.string.widget_disconnect),
        SETUP(R.string.connection_status_idle, R.string.widget_setup),
    }

    internal data class State(val action: Action, val detail: String? = null)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STOP) {
            super.onReceive(context, intent)
            return
        }
        when {
            CarPlayService.connectionActive() -> CarIdleGuard.shutdown(
                context, "用户从桌面小组件停止连接", killProcess = false, suppressAutoStart = true,
            )
            // Invalidate the pending check before its result can start a session.
            CarPlayService.checkingWidgetStart -> CarPlayService.stop(context)
        }
        refresh(context)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        installed = true
        published = null
        publish(context, manager, ids, state(context))
    }

    override fun onDisabled(context: Context) {
        installed = false
        published = null
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        onUpdate(context, manager, intArrayOf(id))
    }

    companion object {
        internal const val ACTION_SETUP = "io.github.shaonialife.carptocar.widget.SETUP"
        private const val ACTION_STOP = "io.github.shaonialife.carptocar.widget.STOP"
        private const val WIDE_DP = 220

        // All widget publications run on the main thread. A process restart starts from live session state.
        private var setupHint: Int? = null
        private var published: State? = null
        private var installed: Boolean? = null

        internal fun requireSetup(context: Context, hint: Int) {
            setupHint = hint
            refresh(context)
        }

        internal fun clearSetupHint(context: Context) {
            if (setupHint == null) return
            setupHint = null
            refresh(context)
        }

        internal fun refresh(context: Context) {
            if (installed == false) return
            val current = state(context)
            if (current == published) return
            published = current
            val manager = context.getSystemService(AppWidgetManager::class.java) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, WideConnectionWidget::class.java))
            installed = ids.isNotEmpty()
            if (ids.isNotEmpty()) publish(context, manager, ids, current)
        }

        private fun state(context: Context): State {
            if (SessionController.isStreaming()) {
                val detail = if (CarLifeHijack.hasDeliveredVideo) R.string.widget_sending else R.string.widget_waiting
                return State(Action.DISCONNECT, context.getString(detail))
            }
            if (CarPlayService.connectionActive()) {
                return State(Action.CANCEL, SessionController.connectingSubtitle())
            }
            if (CarPlayService.checkingWidgetStart) {
                return State(Action.CANCEL, context.getString(R.string.widget_checking))
            }
            setupHint?.let { return State(Action.SETUP, context.getString(it)) }
            return State(Action.CONNECT)
        }

        internal fun publish(context: Context, manager: AppWidgetManager, ids: IntArray, state: State) {
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val click = when (state.action) {
                Action.CONNECT -> PendingIntent.getForegroundService(
                    context, 0, Intent(context, CarPlayService::class.java).setAction(CarPlayService.ACTION_WIDGET_CONNECT), flags,
                )
                Action.CANCEL, Action.DISCONNECT -> PendingIntent.getBroadcast(
                    context, 0, Intent(context, WideConnectionWidget::class.java).setAction(ACTION_STOP), flags,
                )
                Action.SETUP -> PendingIntent.getActivity(
                    context, 0, Intent(context, MainActivity::class.java).setAction(ACTION_SETUP), flags,
                )
            }
            val title = context.getString(state.action.title)
            val action = context.getString(state.action.label)
            val description = listOfNotNull(title, state.detail, action).joinToString("，")
            val disconnect = state.action == Action.DISCONNECT
            fun layout(resource: Int) = RemoteViews(context.packageName, resource).apply {
                setTextViewText(R.id.widget_title, title)
                setTextViewText(R.id.widget_detail, state.detail)
                setViewVisibility(R.id.widget_detail, if (state.detail == null) View.GONE else View.VISIBLE)
                setTextViewText(R.id.widget_action, action)
                setInt(R.id.widget_action, "setBackgroundResource", if (disconnect) R.drawable.bg_cta_disconnect else R.drawable.bg_cta_fill)
                setColor(R.id.widget_action, "setTextColor", if (disconnect) android.R.color.white else R.color.m3_on_primary)
                setContentDescription(android.R.id.background, description)
                setOnClickPendingIntent(android.R.id.background, click)
            }
            val compact = layout(R.layout.widget_connection_compact)
            val wide = layout(R.layout.widget_connection_wide)
            val responsive = RemoteViews(mapOf(SizeF(100f, 64f) to compact, SizeF(WIDE_DP.toFloat(), 64f) to wide))
            for (id in ids) {
                val options = manager.getAppWidgetOptions(id)
                val sizes = BundleCompat.getParcelableArrayList(options, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
                val minWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
                val views = when {
                    !sizes.isNullOrEmpty() -> responsive
                    minWidth in 1 until WIDE_DP -> compact
                    else -> wide
                }
                manager.updateAppWidget(id, views)
            }
        }
    }
}
