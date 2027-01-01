package io.github.shaonialife.carptocar.carlife

/** 每轮接管只处理一次提示。更换 HU 后，旧弹窗不能断开新源。 */
internal class MediaQualityPrompt {
    data class Offer(val source: Any, val rate: Int)

    @Volatile private var handled = false
    @Volatile private var reconnectSource: Any? = null

    fun offer(source: Any?, output: CarLifeHuClient.OutputStatus?, muted: Boolean): Offer? {
        if (handled || muted || source == null) return null
        val rate = output?.media?.rate ?: return null
        return if (rate in 1 until 48_000) Offer(source, rate) else null
    }

    @Synchronized
    fun answer(shown: Offer, current: Offer?, reconnect: Boolean): Boolean {
        if (handled || current?.source !== shown.source) return false
        handled = true
        if (reconnect) reconnectSource = shown.source
        return true
    }

    fun requestedFor(source: Any): Boolean = reconnectSource === source

    @Synchronized
    fun takeReconnect(source: Any): Boolean {
        if (!requestedFor(source)) return false
        reconnectSource = null
        return true
    }
}
