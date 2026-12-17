package com.litv.tv.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceView
import android.view.ViewGroup
import com.litv.tv.data.PlaybackDefaults
import com.litv.tv.data.Prefs

/**
 * 多内核调度器：负责"选哪个内核、失败了换哪个、成功了记住它"。
 *
 * 这是整个播放链路里最容易写烂的部分。要点：
 *  1. 起播超时（读 `prefs.startTimeoutMs`，默认 15s）就当失败——直播不能无限等，
 *     用户早就换台了。注意别把这个默认值当成"常量"：设置页可改（3000~15000）；
 *  2. 成功后把"这个频道用哪个内核"记到本地，下次直接命中，不再试错；
 *  3. 换台时不重建内核实例（Exo 复用 player、mpv 复用实例），省 200~400ms。
 */
class PlayerManager(
    private val context: Context,
    private val prefs: Prefs,
) : ScreenControllable {

    interface Callback {
        /** 内核切换了（OSD 上可以提示"正在用 mpv 播放"）。 */
        fun onEngineChanged(kind: EngineKind)
        fun onPrepared(width: Int, height: Int)
        fun onPlaying()
        fun onError(message: String)
        fun onVideoSizeChanged(width: Int, height: Int, frameRate: Float = -1f)

        /** 第一帧真正画到屏幕上（换台快照要等这一帧再撤）。 */
        fun onFirstFrame() = Unit

        /**
         * 检测到"画面完全不动"并即将自动恢复。
         *
         * 用于 QoE 上报（`stall` 事件）：只有客户端知道"用户看到的画面停了多久"。
         * 有默认空实现，避免所有实现类被迫加方法。
         *
         * @param frozenMs 画面冻结时长（毫秒）
         */
        fun onStall(frozenMs: Int) = Unit

        /**
         * 回看/时移**正常播到结尾**。
         *
         * 直播流的 ENDED 是异常（要重连/换内核），回看的 ENDED 是节目播完了，
         * 是完全正常的事。二者必须分开处理，否则节目一播完就弹出
         * 「播放出错：所有内核均失败…… 直播流结束」，把一个正常结束报成故障。
         */
        fun onReplayFinished() = Unit

        /**
         * 暂停太久，直播已经往前走了：请上层重连到直播边缘。
         *
         * 返回 true 表示上层已经接手（自己重新起播），播放器就不要再
         * `resume()` 续播旧缓冲了——续播的结果是先放一段旧内容、
         * 再撞 `BEHIND_LIVE_WINDOW` 跳边缘，等于让用户看两次跳变。
         * 返回 false（默认）时播放器照旧续播，行为与以前完全一致。
         */
        fun onResumeStale(): Boolean = false
    }

    var callback: Callback? = null

    /**
     * 所有宿主回调统一切到主线程（已在主线程时同步执行，保持既有顺序）。
     * 引擎、广播和计时器来源线程不一致，直接调用会让 Activity 在非 UI 线程改控件。
     */
    private inline fun dispatchCallback(crossinline block: (Callback) -> Unit) {
        val cb = callback ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!released) block(cb)
        } else {
            main.post { if (!released) block(cb) }
        }
    }

    private fun dispatchDirectFailed(reason: String) {
        val cb = onDirectFailed ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) cb(reason)
        else main.post { if (!released) cb(reason) }
    }

    /**
     * 当前播的是回看/时移（有限时长内容）。
     *
     * 只影响一件事：`onEnded` 时不再按「直播断流」重连换内核，而是交给上层
     * （切回直播）。由 `PlayerActivity.enterReplay/clearReplay` 维护。
     */
    var replayMode = false

    /**
     * 上一次回到前台之前，是否真的经历过**息屏**。
     *
     * 为什么不能只看"离开时长"：用户快速按两下电源键（隔 1 秒）时，
     * 离开时长不到 1.5 秒阈值，但 Surface 照样会被 force-disconnect/abandoned，
     * 照样黑屏 —— 只按时间判断会把这种最常见的情况漏掉。
     * `ACTION_SCREEN_OFF` 是系统广播，比计时可靠。
     */
    private var screenOffSeen = false

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: android.content.Intent?) {
            if (i?.action == android.content.Intent.ACTION_SCREEN_OFF) screenOffSeen = true
        }
    }
    private var screenReceiverRegistered = false

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                context,
                screenReceiver,
                android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenReceiverRegistered = true
        }.onFailure { Log.w(TAG, "息屏广播注册失败：${it.message}") }
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        runCatching { context.unregisterReceiver(screenReceiver) }
            .onFailure { Log.w(TAG, "息屏广播反注册失败：${it.message}") }
        screenReceiverRegistered = false
    }

    init {
        // 必须在构造时就注册：息屏发生在任何时候，晚注册就等于漏掉这一次。
        registerScreenReceiver()
        // 登记到活着的实例清单：退后台兜底靠它找到「真正在播的那个」
        LivePlayers.register(this)
    }

    private val main = Handler(Looper.getMainLooper())
    private var surface: android.view.Surface? = null
    private var container: ViewGroup? = null
    private var current: PlayerEngine? = null
    private var currentKind: EngineKind? = null
    private var chain: List<EngineKind> = emptyList()
    private var chainIndex = 0

    /** 上次设置「强制软解」时对应的频道，用来判断换台要不要重置 */
    private var lastChannelForSoftFlag = -1L
    private var pendingUrl = ""
    private var pendingHeaders: Map<String, String> = emptyMap()
    private var pendingChannelId = 0L

    /**
     * 当前（或最近一次）播放的频道 id。
     * 上层用它判断「播放器是不是已经在播这个台」——是的话只接 Surface 就行，
     * 不要再重新拉流（否则 Service 保活省下来的时间全白费）。
     */
    val playingChannelId: Long get() = pendingChannelId
    private var prepared = false

    /** 本次内核已经重试过几次 */
    private var retried = 0

    /** 直播流意外结束后的同线路重连次数（换台清零）。 */
    private var endedRetries = 0

    /** 本次 play() 的起始时刻，用来丢掉「上一个媒体」迟到的 ENDED。 */
    private var playStartedAt = 0L

    /** 网络类失败（DNS/连接）的重试次数：换台时清零。 */
    private var netRetry = 0

    private val startTimeout = Runnable {
        if (prepared) return@Runnable
        // 还没到重试上限就再来一次：网络抖动/慢设备上，重试比直接降级管用
        if (retried < prefs.retryCount) {
            retried++
            Log.w(TAG, "内核 ${currentKind?.key} 起播超时，重试第 $retried 次（上限 ${prefs.retryCount}）")
            com.litv.tv.data.PlayLog.w(TAG, "内核 ${currentKind?.key} 起播超时，重试第 $retried 次（上限 ${prefs.retryCount}）")
            startCurrent()
            return@Runnable
        }
        // 自适应：Exo 起播超时且还没试过软解 → 先用软解重试同一个内核。
        //
        // 这台 Amlogic 盒子的硬解器（OMX.amlogic.avc.decoder.awesome）
        // 在部分码流上会 wait timeout：数据喂进去了但不吐帧，画面全黑。
        // 换内核解决不了（VLC/mpv 同样起不来），但换成软解
        // （OMX.google.h264.decoder）就能正常出画面。
        // 所以先试软解，再考虑降级到别的内核。
        if (currentKind == EngineKind.EXO && !exoForceSoftwareDecode) {
            exoForceSoftwareDecode = true
            retried = 0
        netRetry = 0
            Log.w(TAG, "exo 起播超时，改用软解重试")
            com.litv.tv.data.PlayLog.w(TAG, "exo 起播超时，改用软解重试")
            startCurrent()
            return@Runnable
        }

        retried = 0
        Log.w(TAG, "内核 ${currentKind?.key} 起播超时，降级")
        tryNext("起播超时")
    }

    /**
     * 首帧看门狗。
     *
     * 起播超时那个机制只看 "有没有 READY / 有没有开始播"，但 Amlogic 硬解器
     * 出不了画面时音频照常在放、Exo 照样报告 playing——超时永远不会触发，
     * 屏幕一直黑着。所以另开一个只看"有没有真的渲染出第一帧"的检查。
     */
    // ---------------------------------------------------------------- 卡顿看门狗
    //
    // 直播流会**静默卡住**：网络抖一下、服务端不再推数据、或者解码器停住，
    // ExoPlayer 都不会回调 onError，isPlaying() 依然是 true，画面却不动了。
    // 之前没有任何机制处理这种情况，用户看到的就是「卡住了不恢复，只能手动换台」。
    //
    // 唯一可靠的判断依据是播放位置：每隔几秒读一次，位置不前进就认为卡住了。
    private var lastPosMs = -1L
    /**
     * 最后一次「播放位置发生变化」的时刻（SystemClock.elapsedRealtime）。
     *
     * 为什么不用「连续 N 次没前进」的计数：真机实测发现 HLS 直播的位置
     * 会**周期性回落**（2760 -> 1761、11765 -> 2767），因为播放器重新
     * 加载播放列表并按分片边界重算时间轴。用 `pos <= lastPosMs` 判断
     * 会把这种正常回落误判成卡顿，日志里一堆「没有前进第 1 次」。
     *
     * 改成看时间戳：位置只要**变化**（前进或回落都算）就刷新时间戳，
     * 超过阈值完全不变才判定卡死。这样既不误判，也能抓住真卡死。
     */
    private var lastPosChangeAt = 0L
    private var stallRecovered = 0
    /** 锁定单一内核时，本轮已经重建了几次（见 [MAX_LOCKED_RETRY]）。 */
    private var lockedRetries = 0
    private var userPaused = false

    /** 进入暂停的时刻（elapsedRealtime），0 = 没暂停。用于判断「停太久该重回直播边缘」。 */
    private var pausedAtMs = 0L

    /** 是否处于静音（息屏静音）。换内核/重建后要按它重新设音量。 */
    private var muted = false

    /** 上一次判定卡死的时刻（elapsedRealtime），用于"稳定播放后把恢复计数归零"。 */
    private var lastStallAt = 0L

    // ---------------------------------------------------------------- 画面停帧观测
    //
    // 与 stallWatchdog 的区别（两者必须并存，别合并）：
    //   · stallWatchdog 判的是「位置不动」，只在**有可靠 position 的内核**上有效。
    //     Exo 有；VLC 故意返回 -1（libVLC 播 HLS 直播时 time 经常不前进），
    //     于是那段逻辑对 VLC 全程跳过 —— VLC 侧卡 5 秒、10 秒，日志里一个字都没有。
    //   · 这里判的是「已显示帧数不动」，两内核都有（Exo 的累计 frameCount / VLC 的
    //     displayedPictures），是与「卡不卡」最贴近的信号。
    //
    // ★ 2026-11-25：判据（停多久）与动作（做什么）分开放。
    //   frameStall 只报状态；动作交给 StallActionGate 按 episode 闸门决定 ——
    //   以前把「stalledMs >= 10s」直接当动作条件，一次长停帧会在 30/60/120s
    //   每个里程碑各重建一次，还共用 stallRecovered 把解码问题记成线路问题。
    private val frameStall = FrameStallDetector()
    private val frameStallGate = StallActionGate(
        actionAfterMs = FRAME_STALL_ACTION_MS,
        minIntervalMs = FRAME_STALL_ACTION_INTERVAL_MS,
    )
    private val frameWatchIntervalMs = 2_000L
    private val frameWatchdog: Runnable = object : Runnable {
        override fun run() {
            if (released) return
            val st = runCatching { current?.stats() }.getOrNull()
            val pr = FrameStallDetector.progressOf(st)
            val now = android.os.SystemClock.elapsedRealtime()
            val v = frameStall.sample(
                now,
                pr?.value ?: -1L,
                prepared && !userPaused,
                screenInteractive(),
            )
            // 一段停帧只写两行：开始时一行、恢复时一行（中间只按里程碑补报）。
            //
            // ★ 2026-11-24 改：以前按固定 10 秒重复上报，一次 126 秒的卡死
            //   在日志里是 13 行“画面停帧”，于是「停帧次数」根本不是事件数。
            //   现在数「画面停帧」开头的行就是事件数，时长看「画面恢复」那行。
            val unit = pr?.unit ?: "?"
            when (v.state) {
                FrameStallDetector.State.STALLED -> {
                    if (v.firstReport) {
                        Log.w(TAG, "画面停帧 ${v.stalledMs}ms（${v.frames}$unit 未变，内核 ${currentKind?.key}）")
                        com.litv.tv.data.PlayLog.w(
                            TAG,
                            "画面停帧 ${v.stalledMs / 1000}s（${v.frames}$unit 未增长，内核 ${currentKind?.key}）",
                        )
                    } else {
                        Log.w(TAG, "停帧持续 ${v.stalledMs}ms（${v.frames}$unit 未变，内核 ${currentKind?.key}）")
                        com.litv.tv.data.PlayLog.w(
                            TAG,
                            "停帧持续 ${v.stalledMs / 1000}s（${v.frames}$unit 未增长，内核 ${currentKind?.key}）",
                        )
                    }
                    // 动作不在这里做：帧数停住只是**判据**，同一个 episode
                    // 在里程碑上会反复报 STALLED，直接动作就会重建好几次。
                    // 统一交给下面的 StallActionGate 按 episode 闸门决定。
                }

                FrameStallDetector.State.RECOVERED -> {
                    Log.i(TAG, "画面恢复（停帧 ${v.stalledMs}ms，内核 ${currentKind?.key}）")
                    com.litv.tv.data.PlayLog.w(
                        TAG,
                        "画面恢复（停帧 ${v.stalledMs / 1000}s，内核 ${currentKind?.key}）",
                    )
                }

                else -> Unit
            }
            // ★ 2026-11-25：动作判定（重建 / 换内核 / 放弃）交给 StallActionGate。
            //
            // 旧接线是 `if (v.stalledMs >= FRAME_STALL_ACTION_MS) recoverFromStall(...)`，
            // 于是同一段长停帧会在每个里程碑（30/60/120s）各重建一次；每次还
            // stallRecovered++，三次后撞上 MAX_STALL_RECOVER 直接判死，
            // 而且共用 stallRecovered 把解码/渲染问题记成「直连线路差」。
            //
            // 现在：STALLED 提供首行与真实时长，OK 表示「这段还没恢复、只是这一拍
            // 没有新报告」，闸门据此按 episode 计时，能停在首行后约 10s 动手；
            // RECOVERED / IDLE（暂停、息屏）关闭 episode，避免把旧时长带过来。
            val action = when (v.state) {
                FrameStallDetector.State.STALLED ->
                    frameStallGate.onStalled(now, v.stalledMs, v.firstReport)

                FrameStallDetector.State.OK -> frameStallGate.onTick(now)

                else -> {
                    frameStallGate.endEpisode()
                    StallAction.NONE
                }
            }
            if (action != StallAction.NONE) handleFrameStallAction(action)
            // 放弃之后不再采样：下一次重试由 giveUpRetry 在 60 秒后发起，
            // 那一轮 retryNow() 会 reset 闸门并重新排帧看门狗。
            if (!frameStallGate.isGivenUp) main.postDelayed(this, frameWatchIntervalMs)
        }
    }

    private val stallWatchdog: Runnable = Runnable {
        val eng = current
        if (eng == null || !prepared) {
            main.postDelayed(stallWatchdog, STALL_CHECK_MS)
            return@Runnable
        }
        // 息屏时位置当然不前进，不能判成卡死（否则关屏一会儿就"反复卡死"报错）
        if (!screenInteractive()) {
            main.postDelayed(stallWatchdog, STALL_CHECK_MS)
            return@Runnable
        }
        if (userPaused) {
            main.postDelayed(stallWatchdog, STALL_CHECK_MS)
            return@Runnable
        }
        val pos = runCatching { eng.stats().positionMs }.getOrDefault(-1L)

        // 这里**不能**用 isPlaying() 做前置条件。
        // 流真卡住时 ExoPlayer 会进入 BUFFERING，isPlaying() 返回 false，
        // 那样就永远检测不到了——这正是「卡住不恢复」的根因。
        if (pos >= 0) {
            val now = android.os.SystemClock.elapsedRealtime()
            // 位置只要变了（前进或回落都算变化）就刷新时间戳
            if (pos != lastPosMs) {
                if (lastPosMs >= 0 && pos < lastPosMs) {
                    Log.i(TAG, "位置回落 ${lastPosMs}ms -> ${pos}ms（HLS 重载，正常）")
                    // 记一次重置：实时比在这段里没有物理意义，采样时会跳过比例
                    rateResets++
                }
                lastPosMs = pos
                lastPosChangeAt = now
            }
        }

        // 完全没变化超过阈值才算卡死。
        //
        // pos < 0 分两种情况，不能一律跳过：
        //   · 从没拿到过位置（lastPosMs < 0）→ 这个内核本来就不给位置，
        //     没法判断，跳过（否则时间戳不刷新，16 秒后必然误判）
        //   · 拿到过、现在变成 -1 → 播放器掉出了正常状态（直播流卡死后
        //     位置就会变成 -1）。这时必须继续用 lastPosChangeAt 计时，
        //     不然看门狗永远不判定 —— 真机上「播一会就卡、日志里一条错误都没有」
        //     就有这一份原因。
        if (pos < 0 && lastPosMs < 0) {
            main.postDelayed(stallWatchdog, STALL_CHECK_MS)
            return@Runnable
        }
        val frozenMs = android.os.SystemClock.elapsedRealtime() - lastPosChangeAt

        // ★ 2026-11-22：缓冲中不算卡死。
        //
        // 真机日志（电视 13 小时）暴露的误判：
        //   「加载慢 990ms」→ 1 分 22 秒后 →「判定卡死，第 1 次自动恢复」
        // 那些时候网络是好的（加载都在 1 秒内），只是播放器正在 BUFFERING、
        // 位置暂时不动。16 秒的阈值对"正常重缓冲"太短，于是：
        //   重缓冲 → 被判卡死 → startCurrent() 重建播放器 → 更久才出画面 → 更卡。
        // 也就是说，这个看门狗自己把「小卡顿」放大成了「大卡顿」。
        //
        // 真正的卡死定义应该是：**既没有在缓冲，位置又不动**。
        if (eng.stats().isBuffering) {
            // 还在缓冲：把基准时间往前挪，让它重新计 16 秒
            lastPosChangeAt = android.os.SystemClock.elapsedRealtime()
            main.postDelayed(stallWatchdog, STALL_CHECK_MS)
            return@Runnable
        }

        // 稳定播放满 5 分钟就把"已自动恢复次数"归零。
        //
        // 为什么必须有：stallRecovered 以前只在 play() 复位，长看同一个台时
        // 一天里累计 4 次网络抖动就会永久报错「播放反复卡死」——用户只能换台。
        // 连续稳定 5 分钟说明链路已经恢复，累计计数不该继续记账。
        val clock = android.os.SystemClock.elapsedRealtime()
        if (stallRecovered > 0 && lastStallAt > 0 && clock - lastStallAt >= STABLE_PLAY_RESET_MS) {
            Log.i(TAG, "稳定播放 ${STABLE_PLAY_RESET_MS / 60_000} 分钟，卡顿恢复计数归零")
            stallRecovered = 0
        }

        if (lastPosChangeAt > 0 && isStalled(pos, lastPosMs, frozenMs, STALL_FROZEN_MS)) {
            lastPosChangeAt = android.os.SystemClock.elapsedRealtime()
            recoverFromStall(frozenMs)
        }
        main.postDelayed(stallWatchdog, STALL_CHECK_MS)
    }

    /**
     * 画面停帧的动作执行（**独立于**位置看门狗的那一套计数）。
     *
     * 与 [recoverFromStall] 的区别（2026-11-25 拆开）：
     *   · 这里**不碰** `stallRecovered` 与 `directMode`。画面不出、帧数不涨是
     *     解码/渲染问题，换线路修不好；旧代码共用 stallRecovered，把这类问题
     *     记成「直连线路差」，QoE 与服务端换线路的判断同时失真。
     *   · 同一段停帧至多动作一次，两次动作至少隔 20 秒，阶梯为
     *     重建 → 换内核 → 放弃（见 [StallActionGate]）。
     *
     * QoE 仍在动作时上报一次 `onStall`：闸门保证每段停帧最多一次动作，
     * 因此「停帧次数」与「事件数」一致，不再被里程碑拆成好几次。
     */
    private fun handleFrameStallAction(action: StallAction) {
        val frozenMs = frameStallGate.lastActionStalledMs
        val n = frameStallGate.actionCount
        // 两条看门狗可能同时盯上同一次卡顿：帧判据先动作时，把位置看门狗的
        // 计时基准一并推到现在，免得 16 秒那条在 1 秒后又判定一次并重建。
        // 只挪基准，不改位置判据本身（isStalled 的阈值语义完全不动）。
        lastPosChangeAt = android.os.SystemClock.elapsedRealtime()
        dispatchCallback { it.onStall(frozenMs.toInt()) }
        when (action) {
            StallAction.REBUILD_SAME -> {
                Log.w(TAG, "画面停帧 ${frozenMs}ms，第 $n 次动作：重建当前内核")
                com.litv.tv.data.PlayLog.w(TAG, "画面停帧 ${frozenMs / 1000}s，重建当前内核（第 $n 次）")
                startCurrent()
            }

            StallAction.NEXT_ENGINE -> {
                Log.w(TAG, "画面停帧 ${frozenMs}ms，第 $n 次动作：换下一个内核")
                com.litv.tv.data.PlayLog.w(TAG, "画面停帧 ${frozenMs / 1000}s，换下一个内核（第 $n 次）")
                tryNext("画面停帧")
            }

            StallAction.GIVE_UP -> {
                Log.e(TAG, "画面停帧已恢复 ${n - 1} 次仍卡，本轮停止重试")
                com.litv.tv.data.PlayLog.w(TAG, "画面停帧已恢复 ${n - 1} 次仍卡，本轮停止重试")
                stopStallWatchdog()
                dispatchCallback { it.onError("播放反复停帧，正在等待自动重试（也可换台）") }
                main.postDelayed(giveUpRetry, GIVE_UP_RETRY_MS)
            }

            StallAction.NONE -> Unit
        }
    }

    /**
     * 位置看门狗的恢复入口（**只管位置不动这一类卡**）。
     *
     * 2026-11-25 起画面帧判据不再走这里，改由 [handleFrameStallAction] +
     * [StallActionGate] 独立计数 —— 两种卡的原因不同，不该共用一份
     * `stallRecovered` / `directMode` 的账。
     */
    private fun recoverFromStall(frozenMs: Long) {
        val clock = android.os.SystemClock.elapsedRealtime()
        lastStallAt = clock
        stallRecovered++
        if (stallRecovered > MAX_STALL_RECOVER) {
            // 反复卡死说明不是偶发抖动，重启也没用，别再无限循环
            Log.e(TAG, "已自动恢复 $MAX_STALL_RECOVER 次仍然卡死，本轮停止重试")
            com.litv.tv.data.PlayLog.w(TAG, "已自动恢复 $MAX_STALL_RECOVER 次仍然卡死，本轮停止重试")
            stopStallWatchdog()
            dispatchCallback { it.onError("播放反复卡死，正在等待自动重试（也可换台）") }
            // 以前这里是**永久放弃**：屏幕停在"所有内核均失败"，不换台就永远不动。
            // 源侧抖动是暂时的，60 秒后再试一次；期间用户换台也会正常重置。
            main.postDelayed(giveUpRetry, GIVE_UP_RETRY_MS)
            return
        }
        Log.w(TAG, "判定卡死，第 $stallRecovered 次自动恢复")
        com.litv.tv.data.PlayLog.w(TAG, "判定卡死，第 $stallRecovered 次自动恢复")
        // QoE：把"这次到底冻了多久"报上去。服务端的 StallRate / rebuffer_ratio
        // 在此之前**恒为 0**（客户端只报过 start），面板会显示"卡顿率 0%"主动误导。
        dispatchCallback { it.onStall(frozenMs.toInt()) }
        if (stallRecovered >= 2 && directMode) {
            // 同一个台连续卡两次，多半是这条直连线路有问题。
            // 交给上层：先换这个台的下一条线路，都没得换才改走中转
            // （和「直连首个内核失败」走同一条路）。
            Log.w(TAG, "连续卡死，交给上层换线路")
            com.litv.tv.data.PlayLog.w(TAG, "连续卡死，交给上层换线路")
            directMode = false
            dispatchDirectFailed("反复卡死")
            return
        }
        startCurrent()
    }

    /** 卡死放弃后的延时重试（60 秒一次，直到用户切台或暂停）。 */
    private val giveUpRetry = Runnable {
        if (released || userPaused) return@Runnable
        Log.i(TAG, "卡死放弃后自动重试一次")
        com.litv.tv.data.PlayLog.w(TAG, "卡死放弃后自动重试一次")
        retryNow()
    }

    /**
     * 清除"强制软解"标记。
     *
     * 这个标记在**一次**解码器失败后就会被置上，然后一直用到换台为止。
     * 但 Surface 重建（切 Tab、从设置页回来）本身会导致一次解码器初始化失败，
     * 若不清掉，后续所有重试都走软解 —— 在软解也不支持的机器上就是
     * "所有内核均失败"，只能换台才能恢复。
     */
    fun resetSoftDecodeFlag() {
        exoForceSoftwareDecode = false
    }

    /** 手动/自动重试当前台（不计入换内核链）。 */
    fun retryNow() {
        if (released || pendingChannelId <= 0) return
        stallRecovered = 0
        // 用户/系统发起的重试 = 新的一轮，画面停帧的阶梯（重建→换内核→放弃）重新给满。
        // 与 stallRecovered 的归零对称，否则放弃后 60 秒的自动重试会因为
        // 闸门还停在 GIVE_UP 而一次动作都做不了。
        frameStallGate.reset()
        lastPosMs = -1
        lastPosChangeAt = 0
        prepared = false
        startCurrent()
        startStallWatchdog()
    }

    // ---------------------------------------------------------------- 实时比（只测量，不决策）
    //
    // 为什么另起一套：`direct` 模式的自建源是**直连** m3u8、不经本地代理，
    // 代理侧的 MEDIA-SEQUENCE 探针在它们身上一行都不会出（2026-11-25 手机实测）。
    // 位置是三个内核都有的信号，于是用「位置增量 ÷ 墙钟增量」回答同一个问题：
    // 是源站没在产片，还是我们跟不上实时。
    //
    // 特别注意：这里**只打印**，不进任何阈值判断 —— 先量准，再谈改参数。
    private var rateLastPos = -1L
    private var rateLastFrames = -1L
    private var rateLastAt = 0L
    // 这段采样里发生过几次位置重置（HLS 滑窗/换台/重建）。有重置就不算实时比 ——
    // 否则必然得到 0.00x 这种假警报（2026-11-25 手机实测第一分钟就踩到）。
    private var rateResets = 0
    private var rateLastResets = 0
    // 采样器只装一次：startStallWatchdog 在每次换台/HLS 重载都会被调用，
    // 若每次都 removeCallbacks + 重新 post，30 秒的定时器永远等不到第二次触发
    // （2026-11-25 手机实测：一行都没打出来）。
    private var rateArmed = false
    private val rateIntervalMs = 15_000L
    private val rateTicker: Runnable = object : Runnable {
        override fun run() {
            if (released) return
            val now = android.os.SystemClock.elapsedRealtime()
            val stats = runCatching { current?.stats() }.getOrNull()
            val pos = stats?.positionMs ?: -1L
            val frames = stats?.displayedFrames ?: -1L
            if (prepared && !userPaused && (pos >= 0 || frames >= 0)) {
                if (rateLastAt > 0L) {
                    val line = PlaybackRate.describeSample(
                        framesDelta = if (frames >= 0 && rateLastFrames >= 0) frames - rateLastFrames else -1L,
                        posDeltaMs = if (pos >= 0 && rateLastPos >= 0) pos - rateLastPos else -1L,
                        wallDeltaMs = now - rateLastAt,
                        resets = rateResets - rateLastResets,
                    )
                    Log.i(TAG, line)
                    com.litv.tv.data.PlayLog.w(TAG, line)
                }
                rateLastPos = pos
                rateLastFrames = frames
                rateLastAt = now
                rateLastResets = rateResets
            } else {
                // 暂停 / 息屏 / 未起播：丢掉样本，别把这段静默算进分母。
                rateLastPos = -1L
                rateLastFrames = -1L
                rateLastAt = 0L
                rateLastResets = rateResets
            }
            main.postDelayed(this, rateIntervalMs)
        }
    }

    private fun startStallWatchdog() {
        main.removeCallbacks(stallWatchdog)
        lastPosMs = -1L
        lastPosChangeAt = android.os.SystemClock.elapsedRealtime()
        main.postDelayed(stallWatchdog, STALL_CHECK_MS)
        // 画面停帧检测与位置看门狗同一个生命周期，避免各起各的
        frameStall.reset()
        main.removeCallbacks(frameWatchdog)
        main.postDelayed(frameWatchdog, frameWatchIntervalMs)
        // 实时比：只装一次（见 rateArmed 的说明），此后由它自己续命
        if (!rateArmed) {
            rateArmed = true
            main.removeCallbacks(rateTicker)
            main.postDelayed(rateTicker, rateIntervalMs)
        }
    }

    private fun stopStallWatchdog() {
        main.removeCallbacks(stallWatchdog)
        lastPosMs = -1L
        lastPosChangeAt = 0L
        main.removeCallbacks(frameWatchdog)
        frameStall.reset()
        // 实时比样本一起清：重建/换台期间位置会跳，留着会算出假的「追赶」。
        // 注意**不要** removeCallbacks(rateTicker)：采样器是全局只装一次的，
        // 这里摘掉就再也没人装了（rateArmed 仍为 true）。
        rateLastPos = -1L
        rateLastFrames = -1L
        rateLastAt = 0L
        // 关掉当前 episode：重建/换内核期间时间在走，若不关，
        // 新内核第一次采样会拿「上一段停帧的起点」算时长，可能立刻又动作一次。
        // 阶梯计数不清零 —— 换内核之后仍要按顺序升级。
        frameStallGate.endEpisode()
    }

    // ---------------------------------------------------------------- 起播两阶段 + 总预算
    //
    // 老机制只有一个 `startTimeout`（prefs.startTimeoutMs，默认 15s）+ 每内核重试，
    // 3 个内核轮一圈最坏 ≈105s，用户早就换台了——这是"起播很慢"的一半成因
    // （另一半在服务端 ring，见 B1）。
    //
    // 现在拆成三段，互不重叠，所有时长都来自 PlaybackDefaults（不再有裸数字）：
    //   阶段一 [noDataWatchdog]  4s 还没有字节     → 重试一次，还不行就换内核（快）
    //   阶段二 [noFrameWatchdog] 有字节 8s 没出帧  → 硬解换软解（Amlogic 黑屏）
    //   总预算 [budgetWatchdog]  28s               → 无论如何给用户一个结论
    // START_TIMEOUT_MS 保持 15s 不动：慢盒子那是实测下限，不能为了"看起来快"压它。

    /** 本次整段起播的硬截止（elapsedRealtime）。0 表示当前不在起播流程里。 */
    private var budgetDeadlineAt = 0L

    /** 本次内核尝试是否已经出过第一帧（渲染成功才算真的起播）。 */
    private var firstFrame = false

    /**
     * 上一次等首帧检查时的缓冲位置。
     *
     * 只用来判断「还有没有进展」：分片大、下载慢时缓冲位置会持续增长，
     * 此时不该判「有数据无画面」（见 noFrameWatchdog）。
     */
    private var lastFrameCheckBufferedMs = 0L

    /**
     * 当前内核是否会上报首帧。false 时**不排首帧看门狗**——
     * VLC / mpv 永远不发 onFirstFrame，开了只会把正常播放误判成失败。
     */
    private var engineReportsFirstFrame = false

    /** 起播总预算已耗尽。置位后内核的晚到事件一律忽略（终态）。 */
    private var budgetExpired = false

    /** 已释放（终态）。置位后不再启动引擎，排队的回调也一律丢弃。 */
    private var released = false

    /** 换内核前那 600ms 的延迟启动。必须持有引用，否则 release 取消不掉。 */
    private var pendingEngineStart: Runnable? = null

    /**
     * VLC 起播/重建之后的"画面复检"。
     *
     * 为什么需要它：重建路径偶尔也会不出画（真机 1/3 轮）。此时
     * `MediaPlayer.Event.TimeChanged` 照常上报（demux 没停），
     * `attachViews` 也返回成功，两个旧判据全都会误判成"好了"。
     * 唯一可靠信号是 VLC 自己统计的**已显示帧数** `displayedPictures`：
     * 700ms 内 25fps 应有约 17 帧，实测定格时只有 0~2 帧。
     *
     * 最多重建一次（[vlcFrameRetried]），避免出画失败时无限重连。
     */
    private var vlcFrameRetried = false

    private val vlcFrameRecheck = Runnable {
        if (released) return@Runnable
        // 息屏时显示管线停摆，`displayedPictures` 必然不动（真机实测电视息屏后恒 0）。
        // 不挡这一句就会「判没画面 → 重建一次 → 再判没画面 → 不再重试」，
        // 用户回来看到的是「明明在播，日志却说无画面」+ 白重建一轮播放器。
        if (!screenInteractive()) {
            Log.i(TAG, "屏幕已熄灭，跳过画面复检")
            com.litv.tv.data.PlayLog.w(TAG, "屏幕已熄灭，跳过画面复检")
            return@Runnable
        }
        val v = current as? VlcEngine ?: return@Runnable
        val a = v.displayedPictures()
        if (a < 0) return@Runnable
        main.postDelayed({
            if (released) return@postDelayed
            val v2 = current as? VlcEngine
            val b = v2?.displayedPictures() ?: -1
            if (v2 != null && b < 0) return@postDelayed
            // 判定交给 VlcFrameJudge：息屏 / 内核已换掉都不下结论（见该类注释）。
            when (VlcFrameJudge.judge(
                screenInteractive = screenInteractive(),
                enginePresent = v2 != null,
                framesDelta = if (v2 != null) (b - a).toInt() else 0,
                alreadyRetried = vlcFrameRetried,
            )) {
                VlcFrameDecision.SkipAsleep -> {
                    Log.i(TAG, "屏幕已熄灭，跳过画面复检")
                    com.litv.tv.data.PlayLog.w(TAG, "屏幕已熄灭，跳过画面复检")
                }
                VlcFrameDecision.SkipNoEngine -> Unit
                VlcFrameDecision.Rebuild -> {
                    vlcFrameRetried = true
                    Log.w(TAG, "复检：画面未推进（已显示帧 $a -> $b，仅 ${b - a} 帧），重建一次")
                    retryNow()
                }
                VlcFrameDecision.GiveUp -> {
                    Log.w(TAG, "复检：仍无画面（已显示帧 $a -> $b），不再重试，等用户换台")
                    com.litv.tv.data.PlayLog.w(TAG, "VLC 起播后无画面（$a -> $b）")
                }
                VlcFrameDecision.Normal -> {
                    vlcFrameRetried = false
                    Log.i(TAG, "复检：画面正常（已显示帧 $a -> $b，${b - a} 帧）")
                }
            }
        }, VLC_FRAME_SAMPLE_MS)
    }

    private val noDataWatchdog = Runnable {
        if (prepared) return@Runnable
        if (retried < prefs.retryCount) {
            retried++
            Log.w(TAG, "内核 ${currentKind?.key} ${PlaybackDefaults.START_NOBYTE_MS / 1000} 秒无数据，重试第 $retried 次（上限 ${prefs.retryCount}）")
            com.litv.tv.data.PlayLog.w(TAG, "内核 ${currentKind?.key} ${PlaybackDefaults.START_NOBYTE_MS / 1000} 秒无数据，重试第 $retried 次（上限 ${prefs.retryCount}）")
            startCurrent()
            return@Runnable
        }
        retried = 0
        if (!screenInteractive()) {
            Log.i(TAG, "屏幕已熄灭，跳过无数据判定")
            com.litv.tv.data.PlayLog.w(TAG, "屏幕已熄灭，跳过无数据判定")
            return@Runnable
        }
        failLog += "${currentKind?.key ?: "?"}: ${PlaybackDefaults.START_NOBYTE_MS / 1000} 秒无数据"
        Log.w(TAG, "内核 ${currentKind?.key} ${PlaybackDefaults.START_NOBYTE_MS / 1000} 秒无数据，换下一个内核")
        com.litv.tv.data.PlayLog.w(TAG, "内核 ${currentKind?.key} ${PlaybackDefaults.START_NOBYTE_MS / 1000} 秒无数据，换下一个内核")
        tryNext("${PlaybackDefaults.START_NOBYTE_MS / 1000} 秒无数据")
    }

    /**
     * 屏幕是否处于交互状态（亮着且解锁）。
     *
     * 为什么看门狗必须问这一句（真机事故）：
     * 电视息屏/待机时显示管线停了，Surface 不会出帧，播放器一个帧都渲染不出来。
     * 这时看门狗会判定"有数据无画面" → 换内核 → 三个内核全"失败" → 停播并提示。
     * 用户回来看到的就是「突然失败，然后不播放」。
     *
     * 息屏不是故障，是用户主动关的屏。此时**不判、不换、不报错**。
     */
    private fun screenInteractive(): Boolean {
        val pm = context.getSystemService(android.content.Context.POWER_SERVICE)
            as? android.os.PowerManager ?: return true
        return pm.isInteractive
    }

    // 显式标注 Runnable：初始化表达式里会引用自己（重新排队等下一轮），
    // 不标类型会让 Kotlin 报 "Type checking has run into a recursive problem"。
    private val noFrameWatchdog: Runnable = Runnable {
        if (!prepared || firstFrame) return@Runnable
        // 保险：内核本来就不报首帧，这个判定没有依据
        if (!engineReportsFirstFrame) return@Runnable
        // 息屏时不出帧是正常的，不能当成失败（否则息屏一会儿就"播不了"）
        if (!screenInteractive()) {
            Log.i(TAG, "屏幕已熄灭，跳过首帧判定")
            com.litv.tv.data.PlayLog.w(TAG, "屏幕已熄灭，跳过首帧判定")
            return@Runnable
        }
        // ★ 还在下载就别判死（真机事故 2026-11-21，某 Android 9 电视）：
        // 该源 HLS 单分片 1.9MB、下载 4-5 秒，首帧必然超过 8 秒的判定窗口。
        // 到点就判"有数据无画面" → 切软解（更慢）→ 再降 VLC → VLC 输出撕裂，
        // 用户看到的是"一卡一卡"。缓冲位置在涨说明链路正常，再给一轮。
        val buf: Long = runCatching { current?.bufferedMs() ?: 0L }.getOrDefault(0L)
        if (buf > lastFrameCheckBufferedMs + 200L) {
            lastFrameCheckBufferedMs = buf
            val wait: Long = minOf(
                PlaybackDefaults.START_FRAME_MS.toLong(),
                remainingBudgetMs(),
            )
            if (wait > 0) {
                Log.i(TAG, "等首帧：缓冲还在增长（${buf}ms），再等 ${wait}ms 不判失败")
                com.litv.tv.data.PlayLog.w(TAG, "等首帧：缓冲仍在增长，不判失败")
                main.removeCallbacks(noFrameWatchdog)
                main.postDelayed(noFrameWatchdog, wait)
                return@Runnable
            }
        }
        if (currentKind == EngineKind.EXO && !exoForceSoftwareDecode) {
            Log.w(TAG, "已起播但 ${PlaybackDefaults.START_FRAME_MS / 1000} 秒没有画面，改用软解")
            exoForceSoftwareDecode = true
            retried = 0
            startCurrent()
            return@Runnable
        }
        failLog += "${currentKind?.key ?: "?"}: 有数据无画面"
        Log.w(TAG, "已起播但 ${PlaybackDefaults.START_FRAME_MS / 1000} 秒没有画面，换下一个内核")
        tryNext("有数据无画面")
    }

    private val budgetWatchdog = Runnable {
        if (prepared && firstFrame) return@Runnable
        if (budgetExpired) return@Runnable
        // VLC / mpv **永远不上报 onFirstFrame**（engineReportsFirstFrame = false），
        // 所以上面 prepared && firstFrame 这个条件它们永远满足不了，预算一到就误报。
        // 实测症状：屏幕显示「起播超时」，但电视画面在正常播放。
        // 内核自己说在播就说明已经起来了，不报超时、也不再停它。
        // 「内核说在播」不等于「画面出来了」。2026-12-12 真机复现：
        // VLC 连续 50 秒 isPlaying=true、displayedPictures 恒 0，预算一到就
        // 报「按成功处理」，于是上层既不换内核也不换线路，用户对着一块黑屏。
        // 唯一跨内核同尺度的信号是已显示帧数：-1 表示该内核不提供（mpv 常见），
        // 此时只能信 isPlaying；明确为 0 说明这条线路读不出画面，按失败处理，
        // 让上层去换线路。判定规则见 [BudgetVerdict]（有单测锁定）。
        val playing = runCatching { current?.isPlaying() == true }.getOrDefault(false)
        val frames = runCatching { current?.stats()?.displayedFrames }.getOrNull()
            ?: BudgetVerdict.FRAMES_UNKNOWN
        if (BudgetVerdict.isSuccess(playing, frames)) {
            budgetExpired = true
            removeStartTimers()
            Log.i(TAG, "起播预算到期，内核在播（帧数=$frames），按成功处理")
            com.litv.tv.data.PlayLog.w(TAG, "起播预算到期，内核在播（帧数=$frames），按成功处理")
            return@Runnable
        }
        if (playing) {
            failLog += "${currentKind?.key ?: "?"}: 到预算仍 0 帧"
            Log.w(TAG, "起播预算到期，内核声称在播但已显示 0 帧，按失败处理")
            com.litv.tv.data.PlayLog.w(TAG, "起播预算到期，内核在播但 0 帧，交给上层换线路")
        }
        // 置终态：之后内核再报 Prepared/Playing/首帧 都不再改变状态
        budgetExpired = true
        removeStartTimers()
        stopStallWatchdog()
        // 真的停掉内核。只报错不停止的话，它会在后台继续缓冲/重连。
        runCatching { current?.stop() }
        Log.e(TAG, "起播总预算 ${PlaybackDefaults.START_BUDGET_MS}ms 用尽，放弃")
        com.litv.tv.data.PlayLog.w(TAG, "起播总预算 ${PlaybackDefaults.START_BUDGET_MS}ms 用尽，放弃")
        dispatchCallback {
            it.onError(
                "起播超时（${PlaybackDefaults.START_BUDGET_MS / 1000} 秒）：" +
                    "源站无响应或线路不可用，请换台或换线路"
            )
        }
    }

    /** 起播阶段的三个计时器一起撤（换台/失败/离开页面都要调，否则会互相打架）。 */
    private fun removeStartTimers() {
        main.removeCallbacks(startTimeout)
        main.removeCallbacks(noDataWatchdog)
        main.removeCallbacks(noFrameWatchdog)
        main.removeCallbacks(budgetWatchdog)
        // 换台/释放时上一轮的 VLC 复检一起撤销，避免新会话还在等 Surface 时
        // 上一轮计时器到点拿旧引擎触发 retryNow。
        main.removeCallbacks(vlcFrameRecheck)
        // 这里只撤定时器，**不清零** budgetDeadlineAt：
        // 清零会让 remainingBudgetMs() 返回 MAX_VALUE，排队的回调会以为预算无限。
        //
        // ⚠ 注意 deadline **并不是**「整段起播唯一一份」：startEngine() 每次起内核
        //   都会重设它（那是为止血 attach() 路径拿到过期 deadline 的回归，见那里注释）。
        //   叠加后的净效果 = **每次内核尝试各拿一份 36s 预算**，与「整段起播硬预算」
        //   的原始意图不一致。口径未定，不要按「总预算」理解这段代码
        //   （docs/refactor §4「起播预算」行 + §18）。
    }

    /** 用「还能花多少时间」给下一次等待封顶，避免单次等待越过总预算。 */
    private fun remainingBudgetMs(): Long {
        if (budgetDeadlineAt <= 0L) return Long.MAX_VALUE
        return (budgetDeadlineAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    }

    /** 当前内核是否已经起播（用于 Surface 晚就绪时决定要不要补播） */
    val isPlaying: Boolean get() = prepared

    /** 带 SurfaceHolder 的 attach：VLC 需要 holder 才能真正解码 */
    fun attachWithHolder(surface: android.view.Surface?, holder: android.view.SurfaceHolder?, parent: ViewGroup?) {
        (current as? VlcEngine)?.setHolder(holder)
        pendingHolder = holder
        attach(surface, parent)
    }

    @Volatile
    private var pendingHolder: android.view.SurfaceHolder? = null

    /** 进出全屏后让引擎重新对齐输出尺寸（VLC 必须，否则画面卡在旧尺寸） */
    private var lastResyncAt = 0L

    private var vlcLayout: org.videolan.libvlc.util.VLCVideoLayout? = null

    fun setVlcLayout(l: org.videolan.libvlc.util.VLCVideoLayout?) {
        vlcLayout = l
        (current as? VlcEngine)?.attachVideoLayout(l)
    }

    /**
     * 息屏/开屏后救 VLC 的黑屏。
     *
     * 与 [resyncWindow] 的区别：那个是**布局尺寸**变了（全屏/旋转），
     * 用的是"整体重建"；这里是**Surface 的底层缓冲区**没了、对象却没变，
     * 重建太重也没必要 —— 单独重绑 vout 就够，不断流。
     *
     * @return true 表示已经重绑成功（调用方不用再做别的）；
     *         false 表示重绑不了，调用方应退化为 [retryNow] 重建
     */
    fun rebindVoutOnWake(): Boolean {
        val v = current as? VlcEngine ?: return false
        return v.rebindVideo()
    }

    /**
     * 宿主 Activity 回到前台时调用（电视端与手机端共用这一处）。
     *
     * 把"要不要救"的判定、以及"救不回来怎么办"都收在这里，
     * 免得两个 Activity 各写一份、其中一份漏掉。
     *
     * @param awayMs 离开前台的毫秒数；0 表示没记录到（Activity 被重建等），保守不动
     */
    fun onHostResumed(awayMs: Long) {
        // 息屏标记读完就清，避免"息屏过一次之后每次回前台都重绑"
        val hadScreenOff = screenOffSeen
        screenOffSeen = false
        if (!WakeRebindPolicy.shouldRebindVout(engineKey(), awayMs, hadScreenOff)) return

        // ① 先直接重绑。
        //    VLC 有 VLCVideoLayout 时，视频输出挂在**布局内层自己的 SurfaceView** 上
        //    （prepare 里是 attachViews(vlcLayout, ...)），跟 Activity 的 surface 无关。
        //    所以这一步不该以 surface 是否就绪为前提 —— 03:42 那次就是用错了判据，
        //    死等一个 VLC 根本不看的 surface，黑了 54 秒。
        var rebound = rebindVoutOnWake()
        if (rebound) {
            Log.i(TAG, "回到前台：重绑成功（离开 ${awayMs}ms，息屏=$hadScreenOff）")
            return
        }

        // ② 重绑失败：可能是引擎手里没有 Surface（老布局 / 换过实例）。
        //    把 Activity 的 Surface 交过去再试一次。
        val s = surface
        if (s != null && s.isValid) {
            current?.attach(context, s, container)
            rebound = rebindVoutOnWake()
            if (rebound) {
                Log.i(TAG, "回到前台：补交 Surface 后重绑成功（离开 ${awayMs}ms）")
                return
            }
        }

        // ③ 仍然不行：没 Surface 就挂起等（**不要重建** —— 没有 vout 的重建只会
        //    产生"有声音、没画面、不自愈"的播放器）；有 Surface 才重建。
        if (s == null || !s.isValid) {
            pendingStartForSurface = true
            Log.i(TAG, "回到前台：重绑失败且 Surface 未就绪，挂起等待（不重建）")
            return
        }
        Log.w(TAG, "回到前台：重绑失败，改为重建播放")
        retryNow()
    }

    fun resyncWindow() {
        val v = current as? VlcEngine ?: return
        if (vlcLayout != null) {
            // ★ 原来这里直接 return，理由是"官方 helper 自己处理布局变化"。
            //   实测不成立：手机首页的预览框改成 1220×686 之后，
            //   VLC 内层只画左上角一小块，看起来就是"没按比例/没铺满"。
            //   改成**主动重排内层 + 同步窗口尺寸**，不重建播放器、不断流。
            v.refitVideoLayout()
            return
        }
        // 布局会连着触发多次（宽度/高度各一次），每次都重建等于连两次重连，
        // 用户看到的就是"全屏后要等很久"。800ms 内只认第一次。
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastResyncAt < 800) return
        lastResyncAt = now
        // ★ 按 VLC 官方 SDK 的做法：尺寸变化**只同步窗口尺寸**，什么都不重建。
        //
        // 依据（libvlc 源码 `VideoHelper.updateVideoSurfaces()`）：布局变化时官方只做
        //   vlcVout.setWindowSize(w, h) + 改子 SurfaceView 的 LayoutParams
        // 从不 detach/attach，也不重建 vout 或 MediaPlayer；`setVideoTrackEnabled`
        // 只在 attach/detach 时切换。也就是说"分辨率变了要重建视频输出"这个前提
        // 是我们自己假设出来的，并不成立。
        //
        // 我们先后试过的三种做法都在打断视频轨道/解码，停顿就是这么来的：
        //   ① reattachVideo（detach→attach）：vout 不重连，画面定格（18 次转场 8+ 次）
        //   ② recreateVout（setVideoTrackEnabled 切换）：等于重启视频轨道，1~5s
        //   ③ retryNow()（重建 MediaPlayer）：整条重连，2~10s
        main.postDelayed({
            if (released) return@postDelayed
            val vv = current as? VlcEngine
            if (vv != null && vv.syncWindowToCurrentSize()) {
                Log.i(TAG, "resync: 只同步窗口尺寸（不重挂/不重造/不重建，对齐官方 VideoHelper）")
                return@postDelayed
            }
            // 没有 VLC 引擎或拿不到尺寸时，仍按老路重建（Exo 不会走到这里）
            Log.w(TAG, "resync: 无法同步窗口尺寸，改为重建")
            retryNow()
        }, 400)
    }

    /**
     * 把 VLCVideoLayout 交给当前引擎。
     *
     * VlcEngine 认的是自己的 videoLayout 字段，传 attach(container) 是不够的
     * （videoLayout 恒为 null → attachViews 从不执行 → 只有声音没有画面）。
     * 换引擎时要重新设置，因为引擎实例是新建的。
     */
    fun attachVideoLayout(l: org.videolan.libvlc.util.VLCVideoLayout?) {
        (current as? VlcEngine)?.attachVideoLayout(l)
    }

    fun attach(surface: android.view.Surface?, parent: ViewGroup?) {
        this.surface = surface
        container = parent
        current?.attach(context, surface, parent)
        // Surface 晚到：把之前挂起的起播接上（手机端 onResume 常早于 surfaceCreated）
        if (surface != null && pendingStartForSurface && !released) {
            pendingStartForSurface = false
            Log.i(TAG, "Surface 就绪，继续挂起的起播")
            main.post { if (!released) startCurrent() }
        }
    }

    /** 起播时 Surface 还没就绪，挂起等 attach() 再继续。 */
    private var pendingStartForSurface = false

    /**
     * Surface 被销毁：立刻通知当前内核松手。
     *
     * 真机崩溃：SurfaceView 销毁后我们仍把旧 Surface 留在内核里，
     * libVLC 会在自己的 Handler 线程里抛
     * IllegalStateException: surface is not attached and holder is null，
     * 外层 try/catch 抓不到，整个播放页直接崩。
     */
    fun onSurfaceDestroyed() {
        surface = null
        current?.onSurfaceDestroyed()
    }

    /**
     * 开始播放某个频道。
     * @param preferredEngine auto | exo | mpv | vlc
     */
    /**
     * 每个内核各自的失败原因。
     *
     * 原来所有失败被合并成一句"所有播放内核都无法播放这个频道"，
     * 用户和排查者都不知道到底是编码不支持、地址失效还是网络不通。
     * 现在逐个记录下来，失败时一起展示。
     */
    private val failLog = mutableListOf<String>()

    /**
     * 本次播放是否用的直连。
     *
     * 直连失败几乎都是网络问题（源站在这个网络里不可达），
     * 换内核不可能修好——所以第一个内核失败就立刻通知上层，
     * 不要傻等 exo 超时 + vlc + mpv 轮一圈（那要 20 秒）。
     *
     * 上层收到后**先换这个台的下一条线路**，一条都没得换才改走中转
     * （见 PlayerActivity.handleDirectFailure）。
     */
    var directMode: Boolean = false

    /** 直连第一个内核就失败时回调；上层先换线路，无线路可换再改走中转 */
    var onDirectFailed: ((String) -> Unit)? = null

    /** 把各内核的失败原因拼成一句话（过长时截断，电视上放不下）。 */
    private fun chainFailMessage(): String {
        if (failLog.isEmpty()) return "所有播放内核都无法播放这个频道"
        val detail = failLog.joinToString("；")
        val msg = "所有内核均失败：$detail"
        return if (msg.length > 120) msg.take(117) + "…" else msg
    }

    /**
     * @param bustCache 是否给 URL 追加一次性参数绕过 CDN 缓存。
     *
     * 央视频这类**按 URL 签名校验**的源必须传 false：多一个 `_t=` 参数，
     * CDN 就判定签名不匹配，直接 403（实测 iretcode=0、m3u8 刚拿到就 403）。
     * 普通 IPTV 源保持 true——它们的 m3u8 会被 CDN 缓存一天，
     * 而里面分片签名只有几分钟，不加参数会反复播到过期列表。
     */
    fun play(
        channelId: Long,
        url: String,
        headers: Map<String, String>,
        preferredEngine: String,
        bustCache: Boolean = true,
    ) {
        // 绕过 CDN 对 m3u8 的缓存。
        // 源的 m3u8 响应带 cache-control: max-age=86400，但里面分片 URL 的签名
        // 只有几分钟有效 —— CDN 会把过期列表反复喂回来，分片请求拿到 0 字节，
        // 表现就是「播一下卡一下」。
        // Exo 还能用 Cache-Control 头，但 libVLC 3 只支持 UA/Referer，
        // 所以在入口给 URL 加一次性参数：CDN 按 URL 缓存，新 URL 必然回源。
        // 签名校验型的源由调用方传 bustCache=false 关掉（见参数说明）。
        val bustedUrl = when {
            !bustCache -> url
            url.contains("_t=") -> url
            else -> {
                val sep = if (url.contains('?')) '&' else '?'
                "$url${sep}_t=${System.currentTimeMillis()}"
            }
        }
        // ★ 2026-11-22：自建源也走本地代理。
        //
        // 实测（PC 并发测 65 个源）：mursor 源站拉一个 1~2KB 的 m3u8 中位要 **3.1 秒**，
        // 最慢 10 秒；电视上更差（同一个台 PC 1.36s、电视起播 15 秒）。上游改不了，
        // 客户端唯一能做的是「提前拉、少往返」——
        //   · 代理拿到 m3u8 后**立刻后台预取前 2 个分片**，播放器来要时直接命中
        //   · 分片留一份缓存，重缓冲时不必再打源站
        //   · 所有请求共用 OkHttp 连接池
        // 代理不可用时回退原地址，不影响可用性。
        val proxiedUrl = runCatching {
            if (bustedUrl.contains(".m3u8", ignoreCase = true) &&
                !bustedUrl.contains("127.0.0.1")
            ) {
                com.litv.tv.data.LocalHlsProxy.rawUrlFor(bustedUrl, headers)
            } else null
        }.getOrNull()
        if (proxiedUrl != null) {
            com.litv.tv.data.PlayLog.w(TAG, "自建源走本地代理（可预取分片）")
        }

        failLog.clear()
        pendingChannelId = channelId
        pendingUrl = proxiedUrl ?: bustedUrl
        pendingHeaders = headers

        val remembered = prefs.engineFor(channelId).ifBlank { null }
        chain = EngineChain.chainFor(preferredEngine, remembered)
        chainIndex = 0
        lockedRetries = 0
        // 链上只有一个内核 = 用户显式锁定了播放内核：停帧阶梯不许换内核
        frameStallGate.allowEngineSwitch = chain.size > 1
        // 换台必须重置「强制软解」。
        // 否则在某个 4K 台上硬解失败一次之后，后面所有频道都会走软解——
        // 1080p 本来硬解好好的，却因为上一个台的问题被拖成软解，白白吃 CPU。
        if (channelId != lastChannelForSoftFlag) {
            exoForceSoftwareDecode = false
            lastChannelForSoftFlag = channelId
        }
        prepared = false
        stallRecovered = 0
        // ★ 2026-11-25：起播必须清掉「用户暂停」标记。
        //
        // 旧版只在 resume() 里清。Activity onPause 把它置 true 之后，回前台如果走的是
        // 「网络回调 → play()」这条路（resumeOrRebuildAfterBackground 因频道不一致早退，
        // 没有调 resume()），标记会一直是 true，于是：
        //   · 帧判据（prepared && !userPaused）永不成立；
        //   · 位置看门狗每 4 秒直接跳过；
        //   · onEnded 的直播重连直接 return；
        // 三条监测永久失效，而且日志里一个字都没有——用户看到的就是「卡住不自愈」。
        if (userPaused) {
            userPaused = false
            Log.i(TAG, "起播复位用户暂停标记（此前被 onPause 置位）")
            com.litv.tv.data.PlayLog.w(TAG, "起播复位用户暂停标记（此前被 onPause 置位）")
        }
        // 换台 = 新的一轮：画面停帧的动作阶梯（重建→换内核→放弃）重新开始
        frameStallGate.reset()
        main.removeCallbacks(giveUpRetry)
        // 重试额度也必须按次重置。
        // 以前只重置上面两个：如果上一个台是"重试过一次才成功"的，
        // retried 会以 1 的残值留给下一个台，于是换台后的第一次超时
        // 直接跳过了重试（设置里的"重试 1 次"时有时无）。
        retried = 0
        // 换台：直播流结束的重连额度也重新给满
        endedRetries = 0
        playStartedAt = android.os.SystemClock.elapsedRealtime()
        // 换台重新给一次"画面复检"的重建额度，避免上一个台用光后拖累下一个台
        vlcFrameRetried = false
        // 网络类失败的重试额度同理：上一个台把额度用光，不该拖累下一个台
        netRetry = 0
        // 起播阶段：清掉上一次的所有计时器，重置第一帧标志，并设一个硬预算。
        removeStartTimers()
        firstFrame = false
        lastFrameCheckBufferedMs = 0L
        budgetExpired = false
        released = false
        budgetDeadlineAt = android.os.SystemClock.elapsedRealtime() + PlaybackDefaults.START_BUDGET_MS
        main.postDelayed(budgetWatchdog, PlaybackDefaults.START_BUDGET_MS.toLong())
        startCurrent()
    }

    /**
     * 换台一开始就停掉上一次的起播计时器。
     *
     * 必须由 Activity 在**发起换台的那一刻**调，不能等 play() 里再清：
     * playChannel 要先向服务端要签名地址（实测 0.8~1.4 秒），
     * 这段时间里上一次的 noDataWatchdog 还在跑，会对着还没开始的新台触发
     * "4 秒无数据 -> 换内核"，把新台直接判死。
     * 实测：playChannel 之后 179ms 就打出「内核 vlc 4 秒无数据」。
     */
    /**
     * 内核报告加载失败（源站返回 HTML 错误页 / 协议错误等）。
     *
     * 这类错误重试也不会好，而且没必要等满 12 秒的"无数据"看门狗 ——
     * 实测快速连按换台时源站会回 HTML，日志里能看到 10 秒的空转。
     * 收到就立刻换下一个内核。
     */
    fun notifyLoadFailed(reason: String) {
        if (prepared || budgetExpired || released) return
        main.removeCallbacks(noDataWatchdog)

        // 网络类失败（DNS 解析不到 / 连接异常）先**重试同一个内核**。
        //
        // 实测：源域名的解析会偶发失败一次（`UnknownHostException: Unable to
        // resolve host`），几十秒后就正常。以前一律当成"内核失败 → 换下一个"，
        // 而 VLC / mpv 在多数手机上都不可用，等于一次抖动就把可用内核全烧掉，
        // 用户看到的就是"突然播不了"。
        // 判据必须和 isNetworkFailure 一致：以前这里只认三个关键字，
        // 息屏唤醒时的 `ENETUNREACH (Network is unreachable)` 一个都不匹配，
        // 于是被当成内核失败，直接跳到「直连失败」报错。
        val netErr = isNetworkFailure(reason)
        // ★ 网络问题归网络、内核问题归内核。
        //
        // DNS/连接类失败只在**当前内核**上重试（5 次 × 2 秒）；
        // 耗尽后报网络错误，**不换内核** —— 换内核解决不了域名解析不了的问题，
        // 反而把可用的内核一个个烧掉，最后变成"所有内核均失败"。
        if (netErr) {
            if (netRetry < NET_RETRY_MAX) {
                netRetry++
                Log.w(TAG, "网络类加载失败（$reason），第 $netRetry/$NET_RETRY_MAX 次重试同一内核")
                com.litv.tv.data.PlayLog.w(TAG, "网络类加载失败（$reason），第 $netRetry/$NET_RETRY_MAX 次重试同一内核")
                main.postDelayed({
                    if (!released && !budgetExpired && !prepared) startCurrent()
                }, NET_RETRY_DELAY_MS)
            } else {
                Log.e(TAG, "网络类失败已重试 $NET_RETRY_MAX 次，判定为网络问题，不换内核")
                com.litv.tv.data.PlayLog.w(TAG, "网络类失败已重试 $NET_RETRY_MAX 次，判定为网络问题，不换内核")
                dispatchCallback {
                    it.onError("网络不可用：已重试 $NET_RETRY_MAX 次（每次 ${NET_RETRY_DELAY_MS / 1000} 秒）")
                }
            }
            return
        }

        failLog += "${currentKind?.key ?: "?"}: $reason"
        Log.w(TAG, "内核 ${currentKind?.key} 加载失败（$reason），立即换下一个")
        com.litv.tv.data.PlayLog.w(TAG, "内核 ${currentKind?.key} 加载失败（$reason），立即换下一个")
        retried = 0
        tryNext(reason)
    }

    fun cancelPendingStart() {
        removeStartTimers()
        budgetExpired = true
    }

    /**
     * 起播（幂等）。
     *
     * 为什么要去重：这个方法有 13 个调用点（看门狗、重试、内核回调、
     * Surface 就绪……），而 attach() 又有 4 个来源（surfaceCreated /
     * surfaceChanged / onResume / reattachVideo）。一次「回到前台」
     * 会同时触发 2~3 条路径，每次都全量重建播放器——实测同一秒打出
     * 三次「首帧已渲染」，VLC 还会因此并发出两个 LibVLC 实例。
     *
     * 参照 my-tv 的做法（`if (!isPlaying) { prepare(); play() }`）：
     * 短时间内的重复请求直接忽略。
     *
     * ⚠ 去重目前是关闭的：实测加上之后手机端完全不播（一条事件都没有），
     * 说明有某条必需的起播路径被 250ms 窗口挡掉了，而没定位到是哪条。
     * 现在每次调用都真正执行；要恢复去重，先把 13 个调用点逐条核完。
     */
    private fun startCurrent() {
        main.removeCallbacks(startTimeout)

        // 换内核前给上一个解码器一点时间真正释放。
        //
        // ExoPlayer 的 release() 是**异步**的：它把 MediaCodec 的释放抛到内部
        // 播放线程。如果我们紧接着让下一个内核去申请解码器，上一个还占着
        // 硬件解码内存——4K 这种大码流就会直接报
        // "not enough codec memory for this file"，硬解失败回落软解。
        // 同设备上别的播放器只开一个解码器，所以不会遇到这个。
        if (chainIndex > 0 && current != null) {
            val next = chainIndex
            // 存成字段而不是匿名 Runnable：release() 要能取消它。
            // 以前是匿名对象，释放后这 600ms 一到仍然会 startEngine——
            // 等于给一个已经销毁的播放器重新拉起内核。
            cancelPendingEngineStart()
            val r = Runnable { startEngine(next) }
            pendingEngineStart = r
            main.postDelayed(r, 600)
            return
        }
        startEngine(chainIndex)
    }

    /** 取消「换内核前等 600ms」的那次延迟启动。 */
    private fun cancelPendingEngineStart() {
        pendingEngineStart?.let { main.removeCallbacks(it) }
        pendingEngineStart = null
    }

    private fun startEngine(index: Int) {
        if (released) return
        if (index != chainIndex) return
        main.removeCallbacks(startTimeout)
        if (chainIndex >= chain.size) {
            dispatchCallback { it.onError(chainFailMessage()) }
            return
        }
        val kind = chain[chainIndex]

        // 换台时如果还是同一个内核，**复用引擎实例**。
        //
        // 为什么重要：每次 new ExoEngine() 都意味着底层 ExoPlayer 要销毁重建，
        // 实测这 0.7 秒纯属浪费（换台总耗时 2.65s 里占 1/4）。
        // 引擎内部已经做了「配置没变就复用播放器」，前提是引擎实例本身别换。
        val engine: PlayerEngine
        if (current != null && currentKind == kind) {
            engine = current!!
            Log.i(TAG, "复用 ${kind.key} 引擎实例")
        } else {
            val created = create(kind)
            if (created == null || !created.isAvailable(context)) {
                Log.i(TAG, "内核 ${kind.key} 不可用，跳过")
                com.litv.tv.data.PlayLog.w(TAG, "内核 ${kind.key} 不可用，跳过")
                failLog += "${kind.key}: 不可用"
                chainIndex++
                startCurrent()
                return
            }
            disposeEngine(current)
            current = created
            // 静音是应用级状态：换内核/重建时必须继续静音，否则一换引擎声音就自己回来了
            if (muted) {
                runCatching { created.setVolume(0f) }
                // 这条必须落盘：换内核后声音是否又回来，只有它能查（logcat 会被环形缓冲滚掉）
                com.litv.tv.data.PlayLog.w(TAG, "换内核（${kind.key}）后按静音状态重设音量 0")
            }
            currentKind = kind
            dispatchCallback { it.onEngineChanged(kind) }
            engine = created
        }

        // 记录这个内核能不能上报首帧：不报的不开首帧看门狗
        engineReportsFirstFrame = engine.reportsFirstFrame

        // 统一契约：视频输出只有一个来源 —— Activity 交过来的 Surface。
        // 引擎层不再有「PlayerView 模式」这种分支（以前有，导致同一个播放器
        // 再绑一次是空操作，新 Surface 永远应用不上：退出再进黑屏、声音还在）。
        // VLC 不走 SurfaceView：它渲染到 vlcLayout，而 VLC 模式下我们把
        // SurfaceView 设成了 INVISIBLE——不可见的 SurfaceView 不会创建
        // Surface，surfaceCreated 永远不触发，这里就会永久挂起
        // （日志：Surface 未就绪，挂起起播 → 36 秒预算用尽，中间没有
        //  Surface 就绪）。所以只有非 VLC 内核才等 Surface。
        val needsSurface = currentKind?.key != "vlc"
        if (surface == null && needsSurface) {
            // Surface 还没就绪（Activity 刚重建 / onResume 早于 surfaceCreated）。
            // 以前这里直接报错返回 —— 手机退后台再回来就变成「黑屏 + 没声音」：
            // 播放器重建被挡在这里，之后 Surface 到了也没人再拉起起播。
            // 现在挂起，等 attach(surface) 到了自动继续。
            pendingStartForSurface = true
            Log.i(TAG, "Surface 未就绪，挂起起播，等 Surface 到来")
            return
        }
        pendingStartForSurface = false
        engine.attach(context, surface, container)
        stopStallWatchdog()
        // 息屏前那次起播留下的 15 秒 startTimeout 必须清掉：
        // 不清的话它会在唤醒后的新会话里突然触发（实测 0.4 秒后就报超时）。
        main.removeCallbacks(startTimeout)
        // ★ 重新 attach 等于重新起播，必须清掉「上一次已经播过」的状态。
        //
        // 不清会怎么样（真机实测踩到的坑）：换台/息屏唤醒时 Surface 会先销毁再重建，
        // 这里 attach() 不重置 prepared / firstFrame，于是
        //   · budgetWatchdog 28 秒后检查到 `prepared && firstFrame`（上一轮的残留）
        //     → 直接 return，**不报起播超时**
        //   · 而 stallWatchdog 要等 onPlaying 才启动，这条路径一直走不到 onPlaying
        // 两条看门狗同时不管 → 画面永远卡着，日志里一条错误都没有，用户只能换台。
        prepared = false
        firstFrame = false
        lastFrameCheckBufferedMs = 0L
        // 阶段一：4 秒还没有"字节/READY"就直接重试或换内核。
        // （原来的 frameWatchdog 只盯 EXO 的首帧，且只在 5 秒后看一次；
        //  现在由阶段二 noFrameWatchdog 统一覆盖三个内核，这里不再重复排。）
        main.removeCallbacks(noFrameWatchdog)
        main.removeCallbacks(noDataWatchdog)
        main.postDelayed(noDataWatchdog, PlaybackDefaults.START_NOBYTE_MS.toLong())
        // VLC 专属复检：起播/重建 3 秒后看"已显示帧数"有没有推进（见 vlcFrameRecheck 说明）
        main.removeCallbacks(vlcFrameRecheck)
        main.postDelayed(vlcFrameRecheck, VLC_FRAME_RECHECK_MS)
        // 所有内核回调统一 post 到主线程。
        //
        // mpv 的日志/状态回调是从 native 线程发出来的，以前直接往下走，
        // 一路调到 PlayerActivity 里去 setVisibility，触发
        // "Only the original thread that created a view hierarchy can touch its views"
        // ——表现为切到 mpv 内核后 App 直接闪退。
        engine.listener = object : PlayerEngine.Listener {
            override fun onPrepared(durationMs: Long) {
                main.post {
                    // 起播预算已耗尽：内核晚到的事件不再改变状态（终态）
                    if (budgetExpired || released) return@post
                    val firstPrepare = !prepared
                    prepared = true
                    main.removeCallbacks(startTimeout)
                    main.removeCallbacks(noDataWatchdog)
                    // 往上层报一次「内核已接管」：这个回调以前从没被转发出去，
                    // 所以 PlayerActivity.onPrepared 的覆写一直是死代码。
                    // 只在本次起播的第一回调时转发，重建/重试的后续回调不重复报。
                    if (firstPrepare) dispatchCallback { it.onPrepared(0, 0) }
                    // 已经有字节了：转入阶段二，只看"有没有真的画出第一帧"。
                    if (!firstFrame && engineReportsFirstFrame) {
                        main.removeCallbacks(noFrameWatchdog)
                        main.postDelayed(
                            noFrameWatchdog,
                            minOf(
                                PlaybackDefaults.START_FRAME_MS.toLong(),
                                remainingBudgetMs(),
                            ),
                        )
                    }
                    prefs.setEngineFor(pendingChannelId, kind.key)
                }
            }

            override fun onPlaying() {
                main.post {
                    // 起播预算已耗尽：内核晚到的事件不再改变状态（终态）
                    if (budgetExpired || released) return@post
                    prepared = true
                    // VLC 没有单独的"首帧"回调（engineReportsFirstFrame=false），
                    // 它的 Playing 就等于出画面。不在这里补 firstFrame，
                    // budgetWatchdog 会在 36 秒后判超时并置 budgetExpired，
                    // 之后内核报什么都进不来 —— 表现就是"画面在放，但界面写超时"。
                    if (!engineReportsFirstFrame) firstFrame = true
                    main.removeCallbacks(startTimeout)
                    main.removeCallbacks(noDataWatchdog)
                    if (!firstFrame && engineReportsFirstFrame) {
                        main.removeCallbacks(noFrameWatchdog)
                        main.postDelayed(
                            noFrameWatchdog,
                            minOf(
                                PlaybackDefaults.START_FRAME_MS.toLong(),
                                remainingBudgetMs(),
                            ),
                        )
                    }
                    startStallWatchdog()
                    dispatchCallback { it.onPlaying() }
                }
            }

            override fun onError(message: String) {
                main.post {
                    // 起播预算已耗尽：内核晚到的事件不再改变状态（终态）
                    if (budgetExpired || released) return@post
                    if (currentKind != kind) return@post
                    // 网络类错误（DNS/连接）**不换内核**：交给 notifyLoadFailed
                    // 走「重试同一内核 5×2s」。否则一次 DNS 抖动就会把内核链
                    // 一路烧完，中间还会闪一下错误提示——息屏唤醒时最常见。
                    if (isNetworkFailure(message)) notifyLoadFailed(message)
                    else tryNext(message)
                }
            }

            override fun onFirstFrame() {
                main.post {
                    // 起播预算已耗尽：内核晚到的事件不再改变状态（终态）
                    if (budgetExpired || released) return@post
                    firstFrame = true
                    main.removeCallbacks(noFrameWatchdog)
                    dispatchCallback { it.onFirstFrame() }
                }
            }

            override fun onSurfaceLost(message: String) {
                main.post {
                    Log.w(TAG, "Surface 丢失：$message")
                    // 先把当前 Surface 重新挂上（Activity 那边可能已经有新的了）
                    current?.attach(context, surface, container)
                }
            }

            override fun onDecoderFailed(message: String) {
                main.post {
                    if (currentKind != kind) return@post
                    // 解码器失败：先换软解重试同一个内核。
                    // 换内核没用——VLC/mpv 用的是同一批 MediaCodec，
                    // 会拿同样的参数再失败一遍（实测 VLC 报
                    // "AMediaCodec.queueInputBuffer failed"），白等好几秒。
                    if (currentKind == EngineKind.EXO && !exoForceSoftwareDecode) {
                        Log.w(TAG, "解码器失败($message)，改用软解重试")
                        com.litv.tv.data.PlayLog.w(TAG, "解码器失败($message)，改用软解重试")
                        exoForceSoftwareDecode = true
                        retried = 0
                        startCurrent()
                        return@post
                    }
                    // 已经是软解还失败，说明这路码流本机真的解不了
                    if (currentKind == EngineKind.EXO && exoForceSoftwareDecode) {
                        Log.w(TAG, "软解也失败，该码流可能超出本机能力")
                        com.litv.tv.data.PlayLog.w(TAG, "软解也失败，该码流可能超出本机能力")
                        failLog += "exo软解: $message"
                    }
                    tryNext(message)
                }
            }

            override fun onVideoSizeChanged(width: Int, height: Int, frameRate: Float) {
                main.post { dispatchCallback { it.onVideoSizeChanged(width, height, frameRate) } }
            }

            override fun onEnded() {
                // 直播流的 ENDED = **异常结束**（上游断开 / 分片没了 / 换台后的残留回调）。
                //
                // 以前这里是 `= Unit`（空实现），结果就是「已经播起来之后被上游断掉」
                // 落进一个没人管的空洞：画面停黑、没声音、屏幕上连一句提示都没有。
                // 三个看门狗都救不了它：
                //   · 无帧看门狗只在 firstFrame == false 时判，而首帧早就出过了；
                //   · 卡死看门狗判「位置不再前进」，但 ENDED 之后位置本来就不动；
                //   · 起播预算是起播阶段计时，早就用完了。
                main.post {
                    if (released || userPaused) return@post
                    // ★ 起播瞬间的 ENDED 是**上一个媒体**的残留事件。
                    //
                    // 换台 / 进回看时我们会 stop 掉旧媒体，libvlc 的 EndReached 会晚一步到达；
                    // 如果它在新的 play() 之后才被投递，就会被当成「新流已经结束」。
                    // 实测（模拟器 AVD litvtv，VLC 内核）：每次进回看都在 0s 收到 ENDED，
                    // 于是「中途断→按位置重开」连跑两次、直接放弃回直播，节目一秒都没播。
                    val sincePlay = android.os.SystemClock.elapsedRealtime() - playStartedAt
                    if (sincePlay < ENDED_STALE_MS) {
                        Log.i(TAG, "忽略起播 ${sincePlay}ms 内的 ENDED（疑似上一个媒体的残留）")
                        return@post
                    }
                    // 回看播完是**正常结束**：重连同一段回看只会从头再放一遍，
                    // 换内核也一样（VOD 已经到 ENDLIST 了）。交给上层切回直播。
                    if (replayMode) {
                        // 回看里的 ENDED 有两种含义（真播完 / 中途断），内核分不清，
                        // 交给上层按播放头位置判——这里不加任何"就是播完了"的假设。
                        Log.i(TAG, "回看 ENDED，交回上层判断")
                        dispatchCallback { it.onReplayFinished() }
                        return@post
                    }
                    if (endedRetries < 2) {
                        endedRetries++
                        Log.w(TAG, "直播流结束，重连第 ${endedRetries} 次（同一线路）")
                        startCurrent()
                        return@post
                    }
                    endedRetries = 0
                    Log.w(TAG, "直播流反复结束，换下一个内核")
                    tryNext("直播流结束")
                }
            }
        }

        engine.aspect = prefs.aspect
        // 硬解已经被证明在这路码流上不行（exoForceSoftwareDecode 已置位）时，
        // 后面兜底的内核直接用软解——VLC/mpv 用的是同一批 MediaCodec，
        // 让它再试一遍硬解只会多黑屏几秒。
        val decodeMode = if (exoForceSoftwareDecode) "soft" else prefs.decode
        engine.prepare(pendingUrl, pendingHeaders, prefs.bufferMs, decodeMode)
        // ★ 新一轮起播：预算必须重新计时。
        //
        // attach() 也走完整起播（prepare + 超时），但它不走 startCurrent()，
        // 而 budgetDeadlineAt 只在 startCurrent() 里设置。于是这里拿到的是
        // **上一轮**（很可能早就过期）的 deadline → remainingBudgetMs() 返回 0
        // → startTimeout 的 wait 变成 0 → 立刻判超时。
        //
        // 真机表现：息屏唤醒后 0.4 秒就报「起播超时」，然后跑一遍重试流程。
        // 结果虽然能恢复，但完全是靠这个误报推动的，不是设计意图。
        budgetExpired = false
        released = false
        budgetDeadlineAt = android.os.SystemClock.elapsedRealtime() + PlaybackDefaults.START_BUDGET_MS
        main.removeCallbacks(budgetWatchdog)
        main.postDelayed(budgetWatchdog, PlaybackDefaults.START_BUDGET_MS.toLong())
        // 起播超时（prefs.startTimeoutMs，默认 15s）保留：慢盒子上的"有字节但很慢"
        // 仍然值得等，不能为了看起来快把它压小。它和 4 秒无字节、25 秒总预算三层互不冲突：
        // 谁先到谁生效，且都不超过总预算。
        val wait = minOf(prefs.startTimeoutMs.toLong(), remainingBudgetMs())
        main.removeCallbacks(startTimeout)
        main.postDelayed(startTimeout, wait)
    }

    private fun tryNext(reason: String) {
        main.removeCallbacks(startTimeout)
        Log.w(TAG, "内核 ${currentKind?.key} 失败($reason)，尝试下一个")
        com.litv.tv.data.PlayLog.w(TAG, "内核 ${currentKind?.key} 失败($reason)，尝试下一个")
        com.litv.tv.data.PlayLog.w(TAG, "换内核：${currentKind?.key} 失败($reason)")
        failLog += "${currentKind?.key ?: "?"}: $reason"

        // 直连模式下第一个内核就失败：只有**网络层**失败才值得跳过其余内核。
        //
        // 真机事故（"突然失败，然后不播放"）：
        //   Exo 起播后 5 秒没出画面 → 报「有数据无画面」
        //   → 这里无条件当成"直连失败" → 跳过全部内核 → 直接停播
        // 但「有数据无画面」是解码/渲染问题，换内核本来可能就好了；
        // 「BEHIND_LIVE_WINDOW」是播放器状态问题，seek 回去就能继续。
        // 把它们当成网络失败，等于把"能救回来的"直接判死。
        //
        // 网络层失败就交给上层：它会先换这个台的下一条线路（可能换到不同 CDN / 协议），
        // 线路都试完才改走中转。
        if (directMode && chainIndex == 0 && isNetworkFailure(reason)) {
            Log.w(TAG, "直连首个内核失败（网络层：$reason），跳过其余内核，交给上层换线路")
            com.litv.tv.data.PlayLog.w(TAG, "直连首个内核失败（网络层：$reason），跳过其余内核")
            directMode = false
            dispatchDirectFailed(reason)
            return
        }
        // 锁定单一内核（设置里显式选了 exo / vlc / mpv）：不换内核，只在它自己身上重试。
        // 重试有上限，否则一个真的播不了的台会无限重建下去。
        // 位置在「网络失败交给上层换线路」之后：换线路不是换内核，用户没禁止。
        if (chain.size <= 1) {
            lockedRetries++
            if (lockedRetries > MAX_LOCKED_RETRY) {
                dispatchCallback {
                    it.onError(
                        "${currentKind?.key ?: "当前"} 内核连续 $MAX_LOCKED_RETRY 次失败" +
                            "（已锁定内核、未自动切换，可在设置里换内核或改 auto）"
                    )
                }
                return
            }
            Log.w(TAG, "内核 ${currentKind?.key} 失败($reason)，已锁定内核，第 $lockedRetries 次重建")
            com.litv.tv.data.PlayLog.w(
                TAG, "内核 ${currentKind?.key} 失败($reason)，已锁定内核，第 $lockedRetries 次重建"
            )
            startCurrent()
            return
        }
        chainIndex++
        if (chainIndex >= chain.size) {
            dispatchCallback { it.onError(chainFailMessage()) }
            return
        }
        // 换内核必须重建
        startCurrent()
    }

    /**
     * 失败原因是不是网络/连接层的？
     *
     * 只有这类才值得"跳过其余内核"——因为直连时几个内核走的是同一条网络路径，
     * 换内核修不好。而解码、渲染、播放器状态类的失败，换内核/换解码恰恰有用。
     *
     * 判定保守：认不出来的一律当作**非**网络失败（让它继续试下一个内核），
     * 宁可多试一次，也不要把能救回来的台判死。
     */
    private fun isNetworkFailure(reason: String): Boolean {
        val r = reason.lowercase()
        val marks = listOf(
            "io_network", "unable to connect", "connection", "connect", "refused",
            "reset", "handshake", "ssl", "timeout", "超时", "unreachable",
            "unknownhost", "no address", "解析", "连不上", "网络",
            // 5xx 一律按网络层处理：本地 HLS 代理首次取流较慢时会先回 502，
            // 这是"上游暂时拿不到"，重试一次就好。以前它不在名单里，
            // Exo 一拿到 502 就当场降级到 VLC，用户看到的是「exo 播不了」。
            // 注意真实文本是 "InvalidResponseCodeException: Response code: 502"，
            // 不含 "HTTP" 字样，所以要按 "response code: 50" 匹配。
            "response code: 50", "http 500", "http 502", "http 503", "http 504",
        )
        return marks.any { r.contains(it) }
    }

    private fun create(kind: EngineKind): PlayerEngine? = when (kind) {
        EngineKind.EXO -> ExoEngine().also {
            // 加载失败（源站回 HTML / 协议错误）立刻换内核，不等 12 秒看门狗
            it.onLoadFailure = { msg -> main.post { notifyLoadFailed(msg) } }
        }
        EngineKind.VLC -> VlcEngine()
        EngineKind.MPV -> MpvEngine(avs3Mode = false)
        EngineKind.AVS3 -> MpvEngine(avs3Mode = true)
    }

    override fun pause() {
        // 用户切走（Activity onPause）时暂停，这时位置当然不前进——
        // 看门狗必须停掉，否则会误判成卡死并自动重启播放。
        userPaused = true
        if (pausedAtMs == 0L) pausedAtMs = android.os.SystemClock.elapsedRealtime()
        stopStallWatchdog()
        current?.pause()
    }

    /**
     * 回看/时移跳转。
     *
     * 只给「有限时长」的内容用（内置源回看、服务端时移）。直播流不要调：
     * 上层在直播态根本不会显示控制条，这里再用 `seekable()` 兜一道，
     * 失败就如实返回 false 并记日志——静默失败会让用户以为按键没反应。
     */
    fun seekTo(positionMs: Long): Boolean {
        val e = current ?: return false
        val ok = runCatching { e.seekTo(positionMs) }.getOrDefault(false)
        if (ok) {
            com.litv.tv.data.PlayLog.w(TAG, "回看跳转 ${positionMs / 1000}s（内核 ${currentKind?.key}）")
        } else {
            Log.w(TAG, "回看跳转被拒绝 ${positionMs / 1000}s（内核 ${currentKind?.key}，seekable=${e.seekable()}）")
            com.litv.tv.data.PlayLog.w(TAG, "回看跳转被拒绝 ${positionMs / 1000}s（内核 ${currentKind?.key}）")
        }
        return ok
    }

    /** 当前内容能否 seek（直播一般 false）。 */
    fun seekable(): Boolean = runCatching { current?.seekable() == true }.getOrDefault(false)

    /** 当前内容总时长（毫秒），-1 = 拿不到。 */
    fun contentDurationMs(): Long = runCatching { current?.durationMs() ?: -1L }.getOrDefault(-1L)

    override fun resume() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { resume() }
            return
        }
        // 停久了就别「接着播」：直播已经往前走了，续播只会先放一段旧内容
        // 再撞 BEHIND_LIVE_WINDOW 跳边缘（电视实测如此）。交给上层重连到直播边缘，
        // 回看不受影响（回看本来就该从暂停处接着看，所以 replayMode 时不判）。
        val pausedMs = if (pausedAtMs > 0) android.os.SystemClock.elapsedRealtime() - pausedAtMs else 0L
        pausedAtMs = 0L
        if (!replayMode && prepared && ScreenOffPlan.onScreenOn(pausedMs) == ScreenOffPlan.ResumeAction.RejoinLive) {
            val handled = runCatching { callback?.onResumeStale() == true }.getOrDefault(false)
            if (handled) {
                Log.i(TAG, "暂停 ${pausedMs / 1000}s 后回到直播边缘（重连，不续播）")
                com.litv.tv.data.PlayLog.w(TAG, "暂停 ${pausedMs / 1000}s 后回到直播边缘（重连，不续播）")
                userPaused = false
                return
            }
        }
        userPaused = false
        current?.play()
        if (prepared) startStallWatchdog()
    }

    /**
     * 回到前台、但当前选中的台还**没有**在这个播放器里起播（播放器里仍是旧台）。
     *
     * 场景：离开后台期间换了台，`resumeOrRebuildAfterBackground()` 发现
     * `ch.id != playingChannelId` 必须早退（不能把旧台 resume 起来）。
     *
     * 这里要做两件事，缺一不可：
     *  1. 清「用户暂停」标记 —— 否则随后由网络回调触发的 play() 会带着它起播，
     *     帧判据 / 位置看门狗 / onEnded 重连三处永久短路且零日志
     *     （play() 里另有一次复位兜底，这里清是为了让「回前台的这一刻」就正确）。
     *  2. **停掉两条看门狗** —— 此刻内核还停在 pause 状态，若放开看门狗，
     *     位置/帧判据会在 10~16 秒后把「暂停」误判成「卡死」，把旧台重建起来
     *     在后台出声。下一次 play() 起播、onPlaying 会重新排看门狗。
     */
    fun onForegroundPendingStart() {
        if (userPaused) {
            userPaused = false
            Log.i(TAG, "清除用户暂停标记（回前台待重新起播）")
            com.litv.tv.data.PlayLog.w(TAG, "清除用户暂停标记（回前台待重新起播）")
        }
        stopStallWatchdog()
    }

    fun setVolume(v: Float) = current?.setVolume(v)

    /**
     * 静音（息屏用）。
     *
     * 2026-11-26 改口径：息屏**不停播**，只静音 —— 直播继续往前走，
     * 亮屏就是现场，不用再判断「暂停久了要不要重连」。
     * 静音期间换内核会重新设 0（见 `current = created` 那行）。
     */
    override fun mute() = setMuted(true)

    override fun unmute() = setMuted(false)

    fun setMuted(m: Boolean) {
        muted = m
        runCatching { current?.setVolume(if (m) 0f else 1f) }
        // 2026-11-26：同时进 PlayLog。静音是否真的落到实例上，是「息屏还有声音」这类
        // 报障的第一判据，而该机 logcat 环形缓冲经常滚掉、只剩 play.log 可查。
        val msg = if (m) "静音（息屏，内核 ${engineLabel()}）" else "恢复音量（亮屏，内核 ${engineLabel()}）"
        Log.i(TAG, msg)
        com.litv.tv.data.PlayLog.w(TAG, msg)
    }
    fun stats(): EngineStats = current?.stats() ?: EngineStats()
    fun engineLabel(): String = currentKind?.label ?: ""

    /** 内核 key（exo | vlc | mpv | avs3），QoE 上报用。 */
    fun engineKey(): String = currentKind?.key ?: ""
    fun snapshot() = current?.snapshot()

    /** 换台前抓一帧，盖住黑屏（TVBox 的做法，成本极低效果好）。 */
    fun stop() {
        removeStartTimers()
        stopStallWatchdog()
        current?.stop()
    }

    fun release() {
        // 先置终态：之后任何回调、任何延迟启动都不再执行
        released = true
        // 广播接收器必须反注册，否则 Activity 销毁后还持有 Manager（泄漏）
        unregisterScreenReceiver()
        // 从「活着的实例」清单里摘掉，别让退后台兜底去暂停一个已释放的播放器
        LivePlayers.unregister(this)
        cancelPendingEngineStart()
        removeStartTimers()
        main.removeCallbacks(budgetWatchdog)
        main.removeCallbacks(giveUpRetry)
        stopStallWatchdog()
        main.removeCallbacks(rateTicker)
        rateArmed = false
        disposeEngine(current)
        current = null
        currentKind = null
    }

    /**
     * 丢弃一个引擎时，把它的重资源一并释放。
     *
     * B04：VlcEngine 的 LibVLC 是重对象（内含 FFmpeg、网络栈、音频输出）。
     * 只调 PlayerEngine.release() 只放掉 MediaPlayer，LibVLC 会一直留着；
     * 而每次换内核都会 new 一个 VlcEngine，切几次就攒几个 LibVLC，最终 OOM。
     *
     * 这里按类型做最后一步清理。用 when 而不是接口方法，
     * 是因为只有 VLC 有这种"比播放器活得更久"的资源；
     * 给所有引擎加一个空接口方法反而会让所有权更模糊。
     */
    private fun disposeEngine(engine: PlayerEngine?) {
        if (engine == null) return
        engine.release()
        if (engine is VlcEngine) {
            try {
                engine.releaseLibVLC()
            } catch (t: Throwable) {
                Log.w(TAG, "释放 LibVLC 出错", t)
            }
        }
    }

    private companion object {
        const val TAG = "PlayerManager"

        /** 卡顿检测间隔。4 秒读一次播放位置，对 CPU 几乎没有开销。 */
        const val STALL_CHECK_MS = 4000L

        /** VLC 起播/重建后多久开始复检画面（见 vlcFrameRecheck 说明）。 */
        /**
         * VLC 起播复检的**起始**延迟。
         *
         * 原来 3000ms：VLC 的 bufferMs 默认 8 秒（服务端 config 也下发 8000），
         * 起播后 3 秒必然还在缓冲，必然 0 帧 → 判"没画面" → 重建 →
         * 又要重新缓冲 → 每 4 秒重建一次，永远等不到出画。
         * 实测表现就是「播一下卡一下」。
         *
         * 12000ms：覆盖 8 秒缓冲 + 网络握手 + 首次分片。
         */
        const val VLC_FRAME_RECHECK_MS = 12000L

        /** 复检的采样窗口：这段时间内已显示帧数增长不到 2 帧即视为没在出画。 */
        const val VLC_FRAME_SAMPLE_MS = 1000L

        /**
         * 起播后多久之内的 ENDED 判为「上一个媒体的残留事件」。
         *
         * 1.5 秒：真正的空清单/取流失败至少也要走完一次 HTTP 往返 + 解复用初始化，
         * 而这个残留事件实测在 0~100ms 内到达；给到 1.5 秒既能盖住慢设备，
         * 又不会把真的「秒失败」长期漏掉（起播预算与无数据看门狗仍在兜底）。
         */
        const val ENDED_STALE_MS = 1500L

        /**
         * 播放位置完全不变多久算卡死。
         *
         * 16 秒：网络抖动时位置可能短暂停几秒又继续，太快判定会把
         * 好好的直播反复重启；太慢用户又会觉得「卡了半天没反应」。
         */
        const val STALL_FROZEN_MS = 16000L

        /** 自动恢复的次数上限。超过就不再重启，直接报错。 */
        const val MAX_STALL_RECOVER = 3

        /**
         * 锁定单一内核时，同一个内核最多重建几次。
         *
         * 锁死模式下没有"换内核"这条路，只能重建；但一个真的播不了的台
         * 会一直重建下去，所以给上限，超了报错让用户换内核或改 auto。
         */
        const val MAX_LOCKED_RETRY = 3

        /** 网络类失败（DNS/连接）最多重试几次、每次间隔多久。 */
        const val NET_RETRY_MAX = 5
        // 5 次 × 5 秒 = 25 秒，仍在 36 秒起播预算内。
        // 息屏唤醒时 Wi-Fi 重新关联往往要十几秒，2 秒的间隔不够用。
        const val NET_RETRY_DELAY_MS = 5_000L

        /** 卡死放弃后多久自动再试一次（毫秒）。 */
        const val GIVE_UP_RETRY_MS = 60_000L

        /**
         * 连续稳定播放这么久之后，把 [MAX_STALL_RECOVER] 的累计计数归零。
         *
         * 5 分钟的依据：一次网络抖动/服务端重推通常几十秒内恢复；能连续放满 5 分钟
         * 说明链路已经正常，再不让计数回落，长看同一个台迟早被"累计 4 次"判死。
         */
        const val STABLE_PLAY_RESET_MS = 5 * 60_000L

        /**
         * 画面停帧多久就动手恢复。
         *
         * 取 10 秒而不是位置看门狗的 16 秒，是因为这条判据抓的是**另一种卡**：
         * 真机（2026-11-24）画面冻在 250 帧、持续 120 秒以上，同一时刻
         * AudioTrack 每秒都在写帧、代理分片 100% 命中、Exo 也不报 BUFFERING，
         * 位置看门狗因此完全不触发 —— 声音在走、画面不出，只能干等。
         * 10 秒的代价是一次重建（约 2~3 秒），比冻两分钟好得多。
         */
        const val FRAME_STALL_ACTION_MS = 10_000L

        /**
         * 两次画面停帧动作之间的最小间隔。
         *
         * 一次重建本身要 2~3 秒；刚重建完就允许再动作，会把「慢」放大成
         * 连续重建。20 秒也留出了「重建后观察画面是否恢复」的窗口。
         */
        const val FRAME_STALL_ACTION_INTERVAL_MS = 20_000L
    }
}

/**
 * 卡死判定（纯逻辑，抽出来是为了能单测——时序接线仍然只能靠真机验证）。
 *
 * @param pos         当前播放位置，拿不到时内核返回负值
 * @param lastPosMs   上一次成功读到的位置（< 0 表示这个内核从来没给过位置）
 * @param frozenMs    位置保持不变已经过去多久
 * @param thresholdMs 判定阈值
 *
 * 为什么 `pos < 0` 不能一律跳过：直播流卡死后播放器会掉出正常状态，位置变成 -1。
 * 如果这时直接跳过判定，看门狗就永远不触发——真机表现就是「画面卡住、
 * 日志里一条错误都没有、只能换台」。只有当**从来没拿到过位置**时才跳过，
 * 那种情况是真的无从判断（有些内核本来就不给位置）。
 */
internal fun isStalled(pos: Long, lastPosMs: Long, frozenMs: Long, thresholdMs: Long): Boolean {
    if (thresholdMs <= 0L) return false
    if (pos < 0 && lastPosMs < 0) return false
    return frozenMs >= thresholdMs
}
