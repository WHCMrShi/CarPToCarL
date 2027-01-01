package io.github.shaonialife.carptocar.airplay

import org.junit.Assert.assertEquals
import org.junit.Test

class AirPlaySessionPolicyTest {

    @Test
    fun `退避先重试同一阶段`() {
        assertEquals(PairSetupNext.RETRY_SAME_STAGE, pairSetupNext(PairingErrorCode.BACKOFF, false))
        assertEquals(PairSetupNext.RETRY_SAME_STAGE, pairSetupNext(PairingErrorCode.BUSY, false))
        assertEquals(PairSetupNext.RETRY_SAME_STAGE, pairSetupNext(PairingErrorCode.UNAVAILABLE, false))
    }

    @Test
    fun `退避只多给一次重试机会`() {
        // 第二次仍退避就回到既有行为（继续 pair-verify），不把 120s 窗口空转掉
        assertEquals(PairSetupNext.CONTINUE_VERIFY, pairSetupNext(PairingErrorCode.BACKOFF, true))
        assertEquals(PairSetupNext.CONTINUE_VERIFY, pairSetupNext(PairingErrorCode.BUSY, true))
    }

    @Test
    fun `pair-setup 的认证失败仍走已配对快路径`() {
        assertEquals(
            PairSetupNext.PAIRED_FAST_PATH,
            pairSetupNext(PairingErrorCode.AUTHENTICATION, false),
        )
    }

    @Test
    fun `容量类拒绝不再重试`() {
        assertEquals(PairSetupNext.TERMINAL, pairSetupNext(PairingErrorCode.MAX_PEERS, false))
        assertEquals(PairSetupNext.TERMINAL, pairSetupNext(PairingErrorCode.MAX_TRIES, false))
    }

    @Test
    fun `规范外私有码维持既有行为`() {
        // 未知码既不能当终态，也不能据此退避重试——按老路继续 pair-verify
        assertEquals(PairSetupNext.CONTINUE_VERIFY, pairSetupNext(null, false))
    }

    @Test
    fun `任何错误码都有确定分派`() {
        for (code in PairingErrorCode.entries + null) {
            for (retried in listOf(false, true)) {
                // 只为确保不会漏分支（枚举加成员时编译期就会提醒，这里再兜一次）
                pairSetupNext(code, retried)
            }
        }
    }
}
