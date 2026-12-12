package com.litv.tv.player

/**
 * 起播预算到期时的判定：这次起播到底算不算成功。
 *
 * 为什么单独抽出来：真机事故（2026-12-12，MiTV-ASTP0 + cctv1-MCP）——
 * VLC 连续 50 秒 `isPlaying() == true`、`displayedPictures` 恒 0，
 * 而当时的判定只看 `isPlaying()`，于是预算一到就报「按成功处理」：
 * 上层既不换内核也不换线路，用户对着一块黑屏，直到手动换台。
 *
 * 判定规则：
 * - 内核不在播 → 失败（沿用原逻辑）。
 * - 在播，且帧数**明确为 0** → 失败：有数据但一帧画面都没出来，
 *   典型是线路/清单坏了，应该让上层去换线路。
 * - 在播，帧数为 -1（该内核不提供帧数，mpv 常见）或 > 0 → 成功。
 *   不能把 -1 当 0：那会把能正常播放的 mpv 判死。
 */
internal object BudgetVerdict {

    /** 帧数「未知」的约定值（见 EngineState.displayedFrames）。 */
    const val FRAMES_UNKNOWN: Long = -1L

    /**
     * @param isPlaying 内核自报是否在播
     * @param frames    累计已显示帧数；-1 表示该内核不提供
     * @return true 表示按成功处理（不报错、不换内核/线路）
     */
    fun isSuccess(isPlaying: Boolean, frames: Long): Boolean {
        if (!isPlaying) return false
        return frames != 0L
    }
}
