package io.github.shaonialife.carptocar.iap2

import java.util.concurrent.ConcurrentLinkedQueue

internal data class Q4PhoneSnapshot(
    val cellular: CommunicationsUpdate? = null,
    val calls: List<Q4CallUpdate> = emptyList(),
)

internal fun interface Q4PhoneSource {
    fun listen(includeCalls: Boolean, publish: (Q4PhoneSnapshot) -> Unit): AutoCloseable
}

/** 由 Wi-Fi 链路锁串行驱动。Android 回调只发布快照，不在主线程上做网络操作。 */
internal class Q4PhoneSession(
    private val source: Q4PhoneSource,
    private val wake: () -> Unit,
    private val send: (Int, ByteArray) -> Unit,
    private val log: (String) -> Unit,
) : AutoCloseable {
    private var callRequest: Q4CallUpdate.Request? = null
    private var cellularRequest: Set<Int>? = null
    private var listener: AutoCloseable? = null
    private var watchingCalls = false
    private var pending = ConcurrentLinkedQueue<Q4PhoneSnapshot>()
    private var latest = Q4PhoneSnapshot()
    private var lastRadio: ByteArray? = null
    private var replayCalls = false
    private var subscriptionChanged = false

    fun receive(frame: Iap2Csm.Frame) {
        subscriptionChanged = true
        when (frame.messageId) {
            Iap2MessageIds.START_CALL_STATE_UPDATES -> {
                callRequest = Q4CallUpdate.Request.parse(frame.body)
                replayCalls = true
            }
            Iap2MessageIds.STOP_CALL_STATE_UPDATES -> callRequest = null
            Iap2MessageIds.START_COMMUNICATIONS_UPDATES -> {
                cellularRequest = CommunicationsUpdate.requested(frame.body)
                lastRadio = null
            }
            Iap2MessageIds.STOP_COMMUNICATIONS_UPDATES -> cellularRequest = null
        }
    }

    fun flush() {
        if (!subscriptionChanged && pending.isEmpty()) return
        subscriptionChanged = false
        val calls = callRequest != null
        if (!calls && cellularRequest == null) {
            if (listener != null) close()
            return
        }
        if (listener == null || calls != watchingCalls) {
            close()
            watchingCalls = calls
            val queue = pending
            listener = source.listen(calls) {
                queue.add(it)
                wake()
            }
        }
        if (replayCalls) {
            latest.calls.forEach(::report)
            replayCalls = false
        }
        while (true) {
            val next = pending.poll() ?: break
            for (old in latest.calls) {
                if (next.calls.none { it.uuid == old.uuid }) {
                    report(Q4CallUpdate(old.uuid, Q4CallUpdate.State.DISCONNECTED))
                }
            }
            next.calls.filterNot { it in latest.calls }.forEach(::report)
            latest = next
        }
        val fields = cellularRequest ?: return
        val status = latest.cellular ?: return
        val body = status.encode(fields)
        if (body.isNotEmpty() && !body.contentEquals(lastRadio)) {
            send(Iap2MessageIds.COMMUNICATIONS_UPDATE, body)
            lastRadio = body
        }
    }

    private fun report(call: Q4CallUpdate) {
        val body = callRequest?.encode(call) ?: return
        send(Iap2MessageIds.CALL_STATE_UPDATE, body)
        log("Q4 电话：${call.state} direction=${call.direction} name=${call.name != null} number=${call.number != null}")
    }

    override fun close() {
        listener?.close()
        listener = null
        // 已排到 Android 主线程的旧回调仍持有原队列，不能进入下一次订阅。
        pending = ConcurrentLinkedQueue()
        latest = Q4PhoneSnapshot()
        lastRadio = null
    }
}
