package com.litv.tv.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 起播预算到期判定。
 *
 * 锁定的行为来自真机事故：内核说在播、画面 0 帧时不能按成功处理，
 * 否则上层不会换线路，用户看黑屏。
 */
class BudgetVerdictTest {

    @Test
    fun 内核不在播一律失败() {
        assertFalse(BudgetVerdict.isSuccess(isPlaying = false, frames = 0L))
        assertFalse(BudgetVerdict.isSuccess(isPlaying = false, frames = 100L))
        assertFalse(BudgetVerdict.isSuccess(isPlaying = false, frames = BudgetVerdict.FRAMES_UNKNOWN))
    }

    @Test
    fun 在播但零帧按失败处理_交给上层换线路() {
        assertFalse(BudgetVerdict.isSuccess(isPlaying = true, frames = 0L))
    }

    @Test
    fun 在播且有帧按成功处理() {
        assertTrue(BudgetVerdict.isSuccess(isPlaying = true, frames = 1L))
        assertTrue(BudgetVerdict.isSuccess(isPlaying = true, frames = 5000L))
    }

    @Test
    fun 帧数未知的内核不能误判为失败() {
        assertTrue(BudgetVerdict.isSuccess(isPlaying = true, frames = BudgetVerdict.FRAMES_UNKNOWN))
    }
}
