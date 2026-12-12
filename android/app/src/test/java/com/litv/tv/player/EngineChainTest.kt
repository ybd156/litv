package com.litv.tv.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 内核链的锁定语义。
 *
 * 2026-12-12 用户明确要求：设置里选 exo 就只在 exo 上重试，选 VLC / MPV 同理；
 * 只有 auto 才允许在内核之间降级。
 *
 * 以前 [EngineChain.chainFor] 返回 `listOf(forced) + DEFAULT.filter{...}`，
 * 也就是"你选的排最前、失败仍会退到其余内核"——用户看到的就是
 * 「我选了 mpv，它自己跑到 Exo」，日志里则是「画面停帧 10s，第 2 次动作：换下一个内核」。
 */
class EngineChainTest {

    private val lockable = listOf(EngineKind.EXO, EngineKind.VLC, EngineKind.MPV)

    @Test
    fun forcedEngineYieldsSingleElementChain() {
        lockable.forEach { kind ->
            assertEquals(
                "选了 ${kind.key} 就只能有 ${kind.key}",
                listOf(kind),
                EngineChain.chainFor(kind.key, null),
            )
        }
    }

    @Test
    fun forcedEngineWinsOverRemembered() {
        // 记忆是"上次这个台用谁播成功"；显式锁定必须压过它，
        // 否则又回到「设置里改了没作用」。
        assertEquals(listOf(EngineKind.VLC), EngineChain.chainFor("vlc", "mpv"))
    }

    @Test
    fun autoFallsBackToDefaultChain() {
        assertEquals(EngineChain.DEFAULT, EngineChain.chainFor("auto", null))
        assertEquals(EngineChain.DEFAULT, EngineChain.chainFor(null, null))
        assertEquals(EngineChain.DEFAULT, EngineChain.chainFor("", ""))
    }

    @Test
    fun autoPutsRememberedFirstWithoutDroppingOthers() {
        val chain = EngineChain.chainFor("auto", "mpv")
        assertEquals(EngineKind.MPV, chain.first())
        assertEquals(EngineChain.DEFAULT.toSet(), chain.toSet())
        assertEquals("不能有重复内核", chain.size, chain.distinct().size)
        assertEquals("auto 仍允许降级，链必须多于一个", true, chain.size > 1)
    }
}
