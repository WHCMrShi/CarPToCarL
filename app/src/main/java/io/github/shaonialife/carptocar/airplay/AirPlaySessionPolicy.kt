package io.github.shaonialife.carptocar.airplay

/** pair-setup 拿到错误码之后的下一步。 */
internal enum class PairSetupNext {
    /** 车机已存我们的公钥（Error=2）或 403：换新连接直接 pair-verify。 */
    PAIRED_FAST_PATH,

    /** 确定性拒绝且不值得走快路径（MAX_PEERS / MAX_TRIES）：本轮停止重试。 */
    TERMINAL,

    /** 退避 / 忙 / 暂不可用：等一会重试**同一阶段**，不要抢先做 pair-verify。 */
    RETRY_SAME_STAGE,

    /** 其余（含规范外私有码）：按既有行为继续 pair-verify。 */
    CONTINUE_VERIFY,
}

/**
 * pair-setup 失败后的分派规则（纯函数）。
 *
 * 关键一条是 [PairSetupNext.RETRY_SAME_STAGE]：`Error=3`（退避）意味着车机刚把自己的
 * SRP 状态机搅乱（典型诱因就是我们上一轮把 pair-setup 掐断在半路），这时候紧接着发
 * pair-verify 只会拿到 `Error=2`，而 `Error=2` 在 [PairingPolicy.isDeterministic] 里是
 * **确定性失败**——于是「自己打断」被记成「车机不认这台手机」，写进 15 分钟记忆并降级
 * 明文会话。先退避再重试同一阶段，才能让车机把状态收干净。
 *
 * @param backoffAlreadyRetried 本轮已经为退避重试过一次：退避只多给一次机会，
 *   免得在一台「其实已配对、只是回退避码」的车机上空转整个 120s 窗口。
 */
internal fun pairSetupNext(
    code: PairingErrorCode?,
    backoffAlreadyRetried: Boolean,
): PairSetupNext =
    when {
        PairingPolicy.shouldTryPairedFastPath(PairingStage.PAIR_SETUP, code) -> PairSetupNext.PAIRED_FAST_PATH
        PairingPolicy.isDeterministic(PairingStage.PAIR_SETUP, code) -> PairSetupNext.TERMINAL
        code == PairingErrorCode.BACKOFF ||
            code == PairingErrorCode.BUSY ||
            code == PairingErrorCode.UNAVAILABLE ->
            if (backoffAlreadyRetried) PairSetupNext.CONTINUE_VERIFY else PairSetupNext.RETRY_SAME_STAGE
        else -> PairSetupNext.CONTINUE_VERIFY
    }
