package io.github.shaonialife.carptocar.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.SizeF
import android.widget.RemoteViews
import androidx.core.os.BundleCompat
import io.github.shaonialife.carptocar.MainActivity
import io.github.shaonialife.carptocar.R
import io.github.shaonialife.carptocar.SessionController
import io.github.shaonialife.carptocar.carlife.CarLifeHijack
import io.github.shaonialife.carptocar.service.CarPlayService

/** Both picker entries share the same user action, session and responsive layouts. */
open class ConnectionWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        installed = true
        published = null
        publish(context, manager, ids, javaClass, state(context))
    }

    override fun onDisabled(context: Context) {
        installed = null // The other picker entry may still have instances.
        published = null
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        onUpdate(context, manager, intArrayOf(id))
    }

    companion object {
        internal const val ACTION_SETUP = "io.github.shaonialife.carptocar.widget.SETUP"
        private const val WIDE_DP = 220
        private val providers = listOf(ConnectionWidget::class.java, WideConnectionWidget::class.java)
        private data class State(val title: Int, val detail: String)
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
            var anyInstalled = false
            for (provider in providers) {
                val ids = manager.getAppWidgetIds(ComponentName(context, provider))
                if (ids.isNotEmpty()) {
                    anyInstalled = true
                    publish(context, manager, ids, provider, current)
                }
            }
            installed = anyInstalled
        }

        private fun state(context: Context): State {
            if (SessionController.isStreaming()) {
                return if (CarLifeHijack.hasDeliveredVideo) {
                    State(R.string.widget_sending, context.getString(R.string.widget_disconnect_hint))
                } else {
                    State(R.string.widget_waiting, context.getString(R.string.widget_source_hint))
                }
            }
            if (SessionController.connectionRequested || SessionController.sessionStarting.get() || SessionController.isSessionRunning()) {
                return State(R.string.connection_status_connecting, SessionController.phaseHint ?: context.getString(R.string.app_name))
            }
            if (CarPlayService.checkingWidgetStart) return State(R.string.connection_status_connecting, context.getString(R.string.widget_checking))
            setupHint?.let { return State(R.string.widget_setup, context.getString(it)) }
            return State(R.string.widget_connect, context.getString(R.string.app_name))
        }

        private fun publish(context: Context, manager: AppWidgetManager, ids: IntArray, provider: Class<*>, state: State) {
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val click = if (state.title == R.string.widget_setup) {
                PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).setAction(ACTION_SETUP), flags)
            } else {
                PendingIntent.getForegroundService(context, 0, Intent(context, CarPlayService::class.java)
                    .setAction(CarPlayService.ACTION_WIDGET_CONNECT), flags)
            }
            fun layout(resource: Int) = RemoteViews(context.packageName, resource).apply {
                setTextViewText(R.id.widget_title, context.getString(state.title))
                setTextViewText(R.id.widget_detail, state.detail)
                setContentDescription(android.R.id.background, "${context.getString(state.title)}，${state.detail}")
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
                    minWidth > 0 -> if (minWidth >= WIDE_DP) wide else compact
                    provider == WideConnectionWidget::class.java -> wide
                    else -> compact
                }
                manager.updateAppWidget(id, views)
            }
        }
    }
}

class WideConnectionWidget : ConnectionWidget()
