package io.github.shaonialife.carptocar.iap2

import java.util.concurrent.ConcurrentLinkedQueue

internal data class Q4PhoneSnapshot(
    val cellular: CommunicationsUpdate? = null,
    val calls: List<Q4CallUpdate> = emptyList(),
)

internal interface Q4PhoneSource {
    fun listen(includeCalls: Boolean, publish: (Q4PhoneSnapshot) -> Unit): AutoCloseable
    fun control(callId: String, answer: Boolean)
}

/** 由 Wi-Fi 链路锁串行驱动。Android 回调只发布快照，不在主线程上做网络操作。 */
internal class Q4PhoneSession(
    private val source: Q4PhoneSource,
    private val wake: () -> Unit,
    private val send: (Int, ByteArray) -> Unit,
    private val log: (String) -> Unit,
    private val onPhoneChanged: (Boolean) -> Unit,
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

    // P3873 libesoiap2.so 0x54edc / 0x5561c。参数 0 是动作，参数 1 回传 0x4155 的通话 UUID。
    fun control(frame: Iap2Csm.Frame) {
        val message = frame.messageId.toString(16)
        if (callRequest == null) {
            log("Q4 电话键：忽略 0x$message，未订阅通话")
            return
        }
        val fields = Iap2Csm.parseParams(frame.body)
        val action = fields.firstOrNull { it.id == 0 }?.value?.singleOrNull()?.toInt()
        val id = fields.firstOrNull { it.id == 1 }?.value?.decodeToString()?.removeSuffix("\u0000")
        val answer = frame.messageId == Iap2MessageIds.ACCEPT_CALL
        // 单路来电的方向盘接听使用 END_AND_ACCEPT (1)。结束只处理 END_OR_DECLINE (0)。
        val supported = action == 0 || (answer && action == 1)
        if (id.isNullOrEmpty() || !supported) {
            log("Q4 电话键：忽略 0x$message action=$action 有通话标识=${!id.isNullOrEmpty()}")
            return
        }
        log("Q4 电话键：分发 0x$message action=$action")
        source.control(id, answer)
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
            if (next.calls.isEmpty() != latest.calls.isEmpty()) onPhoneChanged(next.calls.isNotEmpty())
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
        if (latest.calls.isNotEmpty()) onPhoneChanged(false)
        latest = Q4PhoneSnapshot()
        lastRadio = null
    }
}
