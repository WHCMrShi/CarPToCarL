package io.github.shaonialife.carptocar.media

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.net.Uri
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.annotation.MainThread
import androidx.core.os.BundleCompat

/** incoming=false 表示通知为 ongoing，单凭它无法判断去电方向或接通时刻。 */
internal data class CallNotice(
    val key: String,
    val packageName: String,
    val incoming: Boolean,
    val name: String?,
    val number: String?,
    val startedAtUnixSeconds: Long?,
    val answer: PendingIntent? = null,
    val end: PendingIntent? = null,
) {
    override fun toString(): String = "CallNotice(incoming=$incoming)"
}

/** 与系统通知回调同在主线程。最后一个订阅关闭即释放缓存，不保留原始通知。 */
@MainThread
internal object Q4CallNotifications {
    private var service: MediaListenerService? = null
    private val feed = CallNoticeFeed {
        service?.activeNotifications.orEmpty().mapNotNull(::parse)
    }

    fun subscribe(listener: (List<CallNotice>) -> Unit): AutoCloseable = feed.subscribe(listener)

    fun connected(source: MediaListenerService) {
        service = source
        feed.refresh()
    }

    fun disconnected(source: MediaListenerService) {
        if (service !== source) return
        service = null
        feed.refresh()
    }

    fun posted(source: MediaListenerService, sbn: StatusBarNotification) {
        // 同一个 key 有时会由来电改为未接通知，此时也要撤销此前的通话。
        if (service === source && feed.subscribed) feed.update(sbn.key, parse(sbn))
    }

    fun removed(source: MediaListenerService, sbn: StatusBarNotification) {
        if (service === source && feed.subscribed) feed.update(sbn.key, null)
    }

    private fun parse(sbn: StatusBarNotification): CallNotice? {
        val notification = sbn.notification
        val extras = notification.extras
        if (extras.getString(Notification.EXTRA_TEMPLATE) != Notification.CallStyle::class.java.name) return null
        fun action(key: String) = BundleCompat.getParcelable(extras, key, PendingIntent::class.java)
        val answer = action(Notification.EXTRA_ANSWER_INTENT)
        val decline = action(Notification.EXTRA_DECLINE_INTENT)
        val hangUp = action(Notification.EXTRA_HANG_UP_INTENT)
        val incoming = if (Build.VERSION.SDK_INT >= 34) {
            when (extras.getInt(Notification.EXTRA_CALL_TYPE)) {
                Notification.CallStyle.CALL_TYPE_INCOMING -> true
                Notification.CallStyle.CALL_TYPE_ONGOING -> false
                else -> return null
            }
        } else {
            // Android 12、13 只公开了各模板的动作。AndroidX 会写入值为 null 的键。
            callIncomingFromActions(
                answer = answer != null,
                decline = decline != null,
                hangUp = hangUp != null,
            ) ?: return null
        }
        val person = BundleCompat.getParcelable(extras, Notification.EXTRA_CALL_PERSON, Person::class.java)
        val tel = person?.uri?.let(Uri::parse)?.takeIf { it.scheme.equals("tel", ignoreCase = true) }
        return CallNotice(
            key = sbn.key,
            packageName = sbn.packageName,
            incoming = incoming,
            answer = answer,
            end = if (incoming) decline else hangUp,
            name = person?.name?.toString()?.trim()?.takeIf { it.isNotEmpty() },
            number = tel?.schemeSpecificPart?.substringBefore(';')?.substringBefore('?')
                ?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() },
            startedAtUnixSeconds = if (!incoming && extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) &&
                !extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
            ) {
                notification.`when`.takeIf { it in 1_000L..System.currentTimeMillis() }?.div(1_000L)
            } else null,
        )
    }
}

internal fun callIncomingFromActions(answer: Boolean, decline: Boolean, hangUp: Boolean): Boolean? =
    when {
        answer && decline && !hangUp -> true
        !answer && !decline && hangUp -> false
        else -> null
    }

internal class CallNoticeFeed(private val snapshot: () -> List<CallNotice>) {
    private val listeners = mutableListOf<(List<CallNotice>) -> Unit>()
    private var calls = emptyList<CallNotice>()
    val subscribed: Boolean get() = listeners.isNotEmpty()

    fun subscribe(listener: (List<CallNotice>) -> Unit): AutoCloseable {
        if (!subscribed) calls = snapshot()
        listeners.add(listener)
        listener(calls)
        return AutoCloseable {
            listeners.remove(listener)
            if (!subscribed) calls = emptyList()
        }
    }

    fun refresh() {
        if (subscribed) publish(snapshot())
    }

    fun update(key: String, notice: CallNotice?) {
        val old = calls.firstOrNull { it.key == key }
        if (old == notice) return
        publish(
            when {
                notice == null -> calls.filterNot { it.key == key }
                old == null -> calls + notice
                else -> calls.map { if (it.key == key) notice else it }
            },
        )
    }

    private fun publish(value: List<CallNotice>) {
        if (calls == value) return
        calls = value
        listeners.toList().forEach { it(value) }
    }
}
