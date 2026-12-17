package com.litv.tv.ui

import com.litv.tv.data.LitvUA
import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.gson.Gson
import com.litv.tv.LitvApp
import com.litv.tv.R
import com.litv.tv.data.Bootstrap
import com.litv.tv.data.Channel
import com.litv.tv.data.EpgProgram
import com.litv.tv.data.LastChannelResolver
import com.litv.tv.data.LineProbe
import com.litv.tv.data.PlayCache
import com.litv.tv.data.PlaybackErrorCard
import com.litv.tv.data.PlayCacheStore
import com.litv.tv.data.RelayDecision
import com.litv.tv.data.TvStream
import com.litv.tv.player.ClockText
import com.litv.tv.player.EngineKind
import com.litv.tv.player.HeartbeatGate
import com.litv.tv.player.KioskLock
import com.litv.tv.player.PlayRequestGate
import com.litv.tv.player.PlaySource
import com.litv.tv.player.PlaybackCoordinator
import com.litv.tv.player.PlayerManager
import com.litv.tv.player.Redact
import com.litv.tv.player.ReplayClock
import com.litv.tv.player.ReplayEnd
import com.litv.tv.player.ReplayEndJudge
import com.litv.tv.player.ReplaySteps
import com.litv.tv.player.ReplayWindow
import com.litv.tv.player.SessionState
import com.litv.tv.player.WatchClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 播放页。整个 TV 端体验的核心。
 *
 * 交互设计参考了主流 IPTV 客户端的通行做法：
 *
 *   面板收起时：↑↓ 换台 · ← 呼出频道列表 · → 呼出设置 · OK 信息条
 *   面板展开时：↑↓ 选台 · OK 播放 · ←→ 切分组/收起 · BACK 关闭
 *   数字键    ：连按累积，2500ms 无输入后跳台
 *   长按 OK   ：**当前无动作**——线路/内核切换统一走设置菜单的「线路选择」，
 *              不在这里再开第二套入口（见 onLongPressOk）
 *   BACK 层级 ：面板 → OSD → 退出（逐级返回，不能一按就退出）
 *
 * 三个"不能省"的细节：
 *   1. 换台时用上一帧截图盖住黑屏（否则每次切台闪一下黑，观感极差）
 *   2. 起播失败自动换内核，并把结果记住
 *   3. OSD 5 秒自动隐藏，但换台时立刻刷新内容
 */
class PlayerActivity : AppCompatActivity(), PlayerManager.Callback {
    private val TAG = "LITV"


    private lateinit var app: LitvApp
    private lateinit var surface: SurfaceView
    private lateinit var surfaceTex: android.view.TextureView
    /** 视频输出容器：比例由它按设置处理，里面放 SurfaceView / TextureView。 */
    private lateinit var videoAspect: androidx.media3.ui.AspectRatioFrameLayout
    /** 换台时冻结上一帧用的快照层（布局里一直有，但之前代码从没用过）。 */
    private lateinit var snapshot: android.widget.ImageView
    private var videoSurface: android.view.Surface? = null

    /** 换台转场幕布（见 [startCurtain]）。 */
    private lateinit var curtain: View

    /** 本次转场的方向：+1 从下往上扫，-1 从上往下扫。 */
    private var curtainDir = 1f
    private lateinit var loading: ProgressBar
    /** 加载圈下面的说明文字；与 loading 同步显示/隐藏。 */
    private var loadingText: TextView? = null
    /** 是否真的渲染过画面。没渲染过就冻结，冻到的可能是黑屏/转圈。 */
    private var hasRenderedFrame = false
    /** 复用的快照位图。每次换台新建一张 1920x1080 的位图 = 8.3MB，
     *  实测导致每次换台都有 6MB LOS 分配、GC 最长 2 秒，播放就会顿一下。 */
    private var snapshotBitmap: android.graphics.Bitmap? = null
    /** 冷启动开屏层；首帧到达后淡出。 */
    private var splashOverlay: View? = null
    /** 开屏层上的阶段文案。 */
    private var splashStage: TextView? = null
    private lateinit var switchTip: TextView
    private lateinit var osd: LinearLayout
    private lateinit var osdName: TextView
    private lateinit var osdNow: TextView
    private lateinit var osdNo: TextView
    private lateinit var osdNext: TextView
    private lateinit var osdLogo: ImageView
    /** 引擎标签已并入 OSD 角标，这个 View 不再存在；保留字段只为兼容旧调用点。 */
    /** OSD 角标容器：引擎 / 线路，动态填。 */
    private lateinit var osdBadges: android.widget.LinearLayout
    /** OSD 右下角码率。 */
    private lateinit var osdRate: TextView
    private lateinit var osdProgress: ProgressBar

    // ---- 回看控制条（内置源回看 / 服务端时移） ----
    private lateinit var replayBar: LinearLayout
    private lateinit var replayTitle: TextView
    private lateinit var replayClock: TextView
    private lateinit var replayProgress: android.widget.SeekBar
    private lateinit var rbBack: TextView
    private lateinit var rbPlay: TextView
    private lateinit var rbFwd: TextView
    private lateinit var rbLive: TextView

    /**
     * 当前回看窗口；**null = 直播**。
     *
     * 这个字段就是"现在是不是回看"的唯一真相：键位分发、OSD、看门狗都看它。
     * 不要再用"来源是不是 Timeshift"来判断——内置源回看走的也是
     * [PlaySource.Builtin]，按来源判会把直播和回看混成一种。
     */
    private var replayWindow: ReplayWindow? = null
    /** 回看播放头（墙钟推进，暂停/seek 都记在这里）。 */
    private var replayHead: ReplayClock? = null
    /** 回看对应的频道（「回到直播」用它切回去）。 */
    private var replayChannelId = 0L
    private var replayBarVisible = false
    /** 回看里用户按了暂停（控制条按钮状态用）。 */
    private var replayPaused = false
    /** 正在拖进度条：这期间 ticker 别去改进度，否则手一松就被拽回去。 */
    private var replayScrubbing = false

    /**
     * 这段回看怎么重新打开（中途断了、或要跳到没法 seek 的位置时用）。
     *
     * 只有央视频（内置源）回看能按偏移重开：它的地址就是
     * `/rp/<频道>/<起始秒>/<结束秒>.m3u8`，起始秒往前推一点就是"从那里开始"。
     * 服务端时移是"最近 N 分钟"的滑动缓冲，没有可换算的起点，所以留 null。
     */
    private var replayOrigin: ReplayOrigin? = null

    /** 已经重开过几次（限次，避免上游真挂时无限重连）。 */
    private var replayRetries = 0

    private data class ReplayOrigin(
        val channel: Channel,
        val startSec: Long,
        val endSec: Long,
        val title: String,
    )

    /** 控制条刷新：500ms 够跟手，又不至于每帧都碰 UI。 */
    private val replayTicker = object : Runnable {
        override fun run() {
            if (replayWindow == null) return
            refreshReplayBar()
            main.postDelayed(this, 500)
        }
    }
    private lateinit var panel: LinearLayout
    private lateinit var panelTitle: TextView
    /** 源 id -> 源名，面板标题要用。 */
    private val srcNames = HashMap<Long, String>()
    private lateinit var panelList: RecyclerView
    private lateinit var grpList: RecyclerView
    private val grpAdapter = GroupAdapter()

    /** 源列：全部源 / 自建源 / 内置源（央视频）。 */
    private lateinit var srcList: RecyclerView
    private val srcAdapter = GroupAdapter()

    /**
     * 自建源的筛选用值。
     *
     * 服务端分配的源 id 从 1 起，所以负数可以安全地当「虚拟源」用：
     * 0 = 全部源，[SRC_SELF] = 只看服务端源，[com.litv.tv.data.YspClient.SOURCE_ID] = 只看内置源。
     */
    private val SRC_SELF = -1L
    /** 当前选中的源 id，0 = 全部 */
    private var selSource = 0L
    /** 当前选中的分组，空 = 全部 */
    private var selGroup = ""
    private lateinit var numberTip: TextView
    private lateinit var settingsMenu: android.view.View
    /** 二级面板：从一级菜单左侧展开，不遮挡画面。 */
    private var subMenu: android.view.View? = null
    private var subMenuTitle: android.widget.TextView? = null
    private var subMenuRow: android.widget.LinearLayout? = null
    /** 当前展开的二级属于哪个一级项，右键从这里退回时要用。 */
    private var subMenuOwner: TextView? = null
    private var menuVisible = false
    private lateinit var epgPanel: LinearLayout
    /** 节目单收起时的竖排把手。 */
    private lateinit var epgHandle: TextView
    /** 节目单收起时要把这块留白让出来，否则把手离频道列太远。 */
    private lateinit var panelRightGap: View
    /** 节目单左侧的日期选择器。 */
    private lateinit var epgDayList: androidx.recyclerview.widget.RecyclerView
    private val epgDayAdapter = EpgDayAdapter()
    /** 当前选中哪一天（默认今天）。 */
    private var epgDayEpoch: Long = 0L
    /** EPG 是在哪一天加载的（epochDay）。跨天要强制重下，否则节目单永远是昨天的。 */
    private var epgLoadedEpochDay: Long = 0L
    /** 服务端 EPG 结果缓存（channelId -> 节目）。换台来回切时不重复请求+解析：
     *  实测每次换台 3 个请求 + Gson 解析会产生约 18 万个小对象、GC 停顿 10ms+。 */
    private val serverEpgCache = HashMap<Long, MutableList<EpgProgram>>()
    /** 缓存对应的"哪一天"，跨天要失效。 */
    private var serverEpgCacheDay: Long = 0L
    /** bootstrap 下发的 xmltv 地址，跨天重下时要用。 */
    private var lastEpgUrl: String = ""
    /** 本机已预约的节目起点，用来把「预约」就地变成「已预约」。 */
    private val reservedStarts = mutableSetOf<Long>()
    private lateinit var epgTitle: TextView
    private lateinit var epgList: RecyclerView

    /** C1：收藏按钮（面板里可聚焦）与列表空态引导 */
    private lateinit var favBtn: TextView
    private lateinit var panelEmpty: TextView

    /** 本台观看起始时刻（毫秒）。QoE 的 watch_ms 与"稳定播放归零"要用。 */
    private var watchStartAt = 0L
    /** 服务端下发的封装类型：ts | hls | remux（QoE 的 path，**不是** direct/relay）。 */
    private var currentPlayKind = ""
    /** 离开页面时已经报过 stop，避免 onDestroy 重复上报 */
    private var reportedStop = false

    // 底部信息条（对齐 DIYP / 群晖电视的样式）
    private lateinit var infoLogo: ImageView
    private lateinit var infoName: TextView
    private lateinit var infoNow: TextView
    private lateinit var infoNext: TextView
    private lateinit var infoLine: TextView
    private lateinit var infoProgress: ProgressBar
    private lateinit var infoTime: TextView

    /** 当前频道的线路总数 / 正在用的第几条 / 该线路延迟 */
    private var streamTotal = 0
    private var streamIndex = 0
    private var streamLatency = 0

    private lateinit var player: PlayerManager

    /**
     * 起播唯一入口（决策稿 `docs/design/05-播放器所有权收敛.md` §7 第 2 步）。
     *
     * 四条路径（缓存 / 内置源 / 本地解析 / 服务端）都走 [PlaybackCoordinator.play]，
     * 会话状态记在 `SessionMachine` 里，非法迁移只打日志、**不改行为**。
     * 用 lazy：首次访问一定在 `player` 初始化之后。
     */
    private val session: PlaybackCoordinator by lazy {
        PlaybackCoordinator(
            start = { src -> player.play(src.channelId, src.url, src.headers, src.engine, src.bustCache) },
            pauseImpl = { player.pause() },
            resumeImpl = { player.resume() },
            stopImpl = { player.stop() },
            releaseImpl = { player.release() },
            onIllegal = { from, what ->
                Log.i(TAG, "会话状态机：$what（当前 ${from.name}）")
            },
        ).also { c ->
            c.listener = { from, to, src ->
                Log.i(TAG, "会话 ${from.name} → ${to.name}（来源 ${src?.label ?: "-"}，第 ${c.attempt} 次）")
                // 心跳由会话状态触发，而不是挂在 `/tv/play` 的成功分支上。
                // 以前那样写，缓存命中/内置源/本地解析/时移四条路径一次都不报，
                // 管理台的在线时间与「正在播放」只在偶尔走中转时才更新。
                if (to == SessionState.Playing && src != null && heartbeatGate.shouldSend(c.attempt)) {
                    Log.i(TAG, "心跳：频道 ${src.heartbeatChannelId}（来源 ${src.label}）")
                    app.api.heartbeat(src.heartbeatChannelId, "playing") { hb -> onChannelsVersion(hb.channelsVersion) }
                }
                // 回看真的播起来了 → 清掉这个台的「失败冷却」，角标恢复。
                // 以「进 Playing」为判据而不是「点了回看」：点了也可能立刻失败。
                if (to == SessionState.Playing && replayWindow != null) {
                    val id = replayOrigin?.channel?.id ?: current?.id ?: 0L
                    com.litv.tv.data.ReplayFailureMemo.clear(id)
                    applyEpgCapability()
                }
            }
        }
    }

    /** 同一次起播只报一次心跳（换台/重试 attempt 变了再报）。 */
    private val heartbeatGate = HeartbeatGate()
    private lateinit var panelAdapter: ChannelAdapter
    private lateinit var epgAdapter: EpgAdapter

    /** 节目列为空时给一行说明，区分「还在加载」和「这个台今天没节目」。 */
    private lateinit var epgEmpty: TextView

    private var channels: List<Channel> = emptyList()

    // ---------------------------------------------------------------- 内置源自动降级
    //
    // 用户诉求（2026-11-22）：「我要的是能持续保持播放，而不是让我自己实时看有没有问题去换」。
    //
    // 已查明的硬限制：央视频分片 CDN 会成片拒绝某些出口 IP。实测同一套代码
    //   · PC（电信）→ 两条线路的分片都 200 / 1.84MB / 94ms
    //   · 电视（某省移动出口）→ 100% 403，换线路/换 TLS 栈/钉 DNS 全无效
    // 客户端改不了这个，但**画面不能断**：内置源不可用时自动切到自建源的同频道
    // （CCTV-1 综合 ↔ cctv1-MCP 是同一个台）。
    //
    // 匹配优先用 epgId（两边都会归一化到 `CCTV1`），退化为频道名归一化。

    /** 已经为哪个内置源频道降级过（一次会话只降一次，避免两个源来回跳）。 */
    private var fallbackDoneFor = 0L

    init {
        com.litv.tv.data.LocalHlsProxy.onTooMany403 = { id ->
            android.os.Handler(android.os.Looper.getMainLooper()).post { fallbackFromBuiltin(id) }
        }
    }

    /** 频道名归一化：去空格/连字符/下划线，去掉 `-MCP` 后缀和「综合」这类修饰。 */
    private fun normName(s: String): String =
        s.lowercase()
            .replace("-", "").replace(" ", "").replace("_", "")
            .removeSuffix("mcp").removeSuffix("综合")

    /**
     * 内置源连续 403 时，静默切到自建源的同频道。
     *
     * 不弹「请换台」——用户点的是哪个台，就应该看到哪个台。
     */
    private fun fallbackFromBuiltin(yspId: Long) {
        // 诊断：把每个提前 return 的分支都落盘，避免"回调没生效"这种哑失败。
        com.litv.tv.data.PlayLog.w(
            TAG,
            "降级请求 yspId=$yspId cur=${current?.id}/${current?.name} 已降级=${fallbackDoneFor}",
        )
        val cur = current ?: run {
            com.litv.tv.data.PlayLog.w(TAG, "降级中止：current 为空")
            return
        }
        if (cur.id != yspId) {
            com.litv.tv.data.PlayLog.w(TAG, "降级中止：已换台（cur=${cur.id} 请求=$yspId）")
            return
        }
        if (!com.litv.tv.data.YspClient.isYspChannel(cur.id)) {
            com.litv.tv.data.PlayLog.w(TAG, "降级中止：当前不是内置源")
            return
        }
        if (fallbackDoneFor == yspId) {
            com.litv.tv.data.PlayLog.w(TAG, "降级中止：这个台已经降过一次")
            return
        }

        val wantEpg = epgIdOf(cur)
        val wantName = normName(cur.name)
        com.litv.tv.data.PlayLog.w(TAG, "降级匹配：epg=$wantEpg 名=$wantName 候选=${channels.count { it.sourceId >= 0 }}")
        val alt = channels.firstOrNull { c ->
            c.id != cur.id && c.sourceId >= 0 && (
                (wantEpg.isNotBlank() && epgIdOf(c) == wantEpg) ||
                    normName(c.name) == wantName ||
                    (wantName.length >= 4 && normName(c.name).startsWith(wantName.take(4)))
                )
        }
        if (alt == null) {
            Log.w(TAG, "内置源连续 403，但没有同频道替代源（${cur.name}）")
            com.litv.tv.data.PlayLog.w(TAG, "降级失败：无替代源（${cur.name}）")
            toastTip("央视频暂不可用，也没有同频道替代源")
            return
        }
        fallbackDoneFor = yspId
        Log.w(TAG, "内置源连续 403 → 自动降级 ${cur.name} → ${alt.name}")
        com.litv.tv.data.PlayLog.w(TAG, "自动降级：${cur.name} → ${alt.name}")
        toastTip("央视频暂不可用，已切到同频道「${alt.name}」")
        playChannel(alt, isFallback = true)
    }
    private var allChannels: List<Channel> = emptyList()
    private val favoriteIds = mutableSetOf<Long>()

    /**
     * 「每个频道此刻在播什么」，来自 bootstrap 的 `now`。
     *
     * 以前这里没有这个字段：`ChannelAdapter` 明明支持显示当前节目
     * （`holder.now` + 进度条），但两处 `submit(...)` 都传的是 `emptyMap()`，
     * 于是列表每行右边永远空着。数据一直在响应里，只是没接线。
     */
    private val nowMap = HashMap<Long, com.litv.tv.data.NowPlaying>()
    private var groups: List<String> = emptyList()
    private var groupIdx = 0
    private var index = 0
    private var current: Channel? = null
    private var programs: List<EpgProgram> = emptyList()

    private val main = Handler(Looper.getMainLooper())
    private val numberBuffer = StringBuilder()
    private var osdVisible = false
    /** OSD 层级：0 隐藏 / 1 台号+台名+收藏态 / 2 再加排障信息。 */
    private var osdLevel = 0
    private var panelVisible = false
    private var epgVisible = false
    /** 起播计时起点（毫秒），0 表示已上报过 */
    private var startAt = 0L

    /**
     * 换台请求的代际闸门。
     *
     * 连续换台时 /tv/play 的响应**不保证按序返回**：晚到的旧响应会把播放器
     * 切回它自己的频道，表现为"台名是 C、画面在放 A"；旧请求的失败提示
     * 也会盖掉新台的信息。详见 PlayRequestGate 的注释。
     */
    private val playGate = PlayRequestGate()

    // 长按判定：800ms（逆向实测值，不是 320ms）
    private val longPressRunnable = Runnable { onLongPressOk() }
    private var okDownTime = 0L
    /** 上一次按返回的时间，用于「再按一次退出」 */
    private var lastBackAt = 0L
    /** 当前实际在用的内核（VLC/mpv 与 Exo 的 Surface 管理方式不同）。 */
    private var activeEngine: EngineKind = EngineKind.EXO
    /** 首次进入还没自动播放过 */
    private var autoPlayPending = true
    /** 自动播放已决定、但播放器还没创建好时先存在这里，等 Surface 就绪再播。
     *  否则 playChannel 会因为 player 未初始化而静默失效，白等 2~3 秒。 */
    private var pendingAutoPlayChannel: Channel? = null
    /** 频道列里当前焦点对应的台：节目单跟着它，不跟着正在播的台。 */
    private var focusEpgChannelId: Long = 0L
    /** programs 里装的是哪个台的节目：用来判断要不要重取。 */
    private var epgProgramsChannelId: Long = 0L
    /** 面板频道列里最后一次聚焦的台。回列表/展开节目单都以它为准。 */
    private var panelLastFocusId: Long = 0L
    /** 进入节目单之前，频道列焦点所在的位置。回来时原样还给它。 */
    private var panelFocusPosBeforeEpg: Int = -1
    /** 进入节目单时频道列的滚动状态：第一个可见位置 + 它的像素偏移。 */
    private var panelFirstVisiblePos: Int = -1
    private var panelFirstVisibleOffset: Int = 0
    /** 进节目单时，焦点那一项的 view.top（像素）。回来按这个还���，视觉上完全不动。 */
    private var panelFocusedTopBeforeEpg: Int = 0
    /** 进播放页时想播的频道 id（0 = 上次那个） */
    private var pendingChannelId = 0L
    /**
     * 遥控发来的待切频道 id。
     *
     * singleTask 下 Activity 不会重建，只是收到 onNewIntent，
     * 所以换台不能再依赖 onCreate 的 intent。
     * 如果收到指令时频道列表还没 bootstrap 完，就先记下来，
     * 等列表就绪后再执行——否则会出现"遥控没反应"。
     */
    private var pendingRemoteChannelId = 0L

    private val hideOsdRunnable = Runnable { hideOsd() }
    private val numberJumpRunnable = Runnable { jumpByNumber() }

    /**
     * 电视界面在手机上按屏宽等比例缩放（见 TvUiScaler）。
     * 真电视不动：它本来就是设计基准。
     */
    override fun attachBaseContext(newBase: android.content.Context) {
        // 这个 Activity **本身就是电视界面**，所以只看"是不是真电视"：
        // 不在电视上就按屏宽等比缩放。之前还要求 ui_mode == "tv"，
        // 而手机默认是 auto，条件永远不成立 —— 缩放根本没跑过，
        // 面板和 OSD 都还是 960dp 的原始尺寸（用户看到的就是"偏大、OSD 没缩放"）。
        super.attachBaseContext(
            if (DeviceType.isTV(newBase)) newBase else TvUiScaler.wrap(newBase),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 常亮不在这里加：改为跟随播放状态，在 onResume/onPause 里动态开关。
        // 播放中常亮是必须的（不能看着看着黑屏）；切走/暂停后允许系统休眠。
        setContentView(R.layout.activity_player)
        app = application as LitvApp
        app.api.onAuthExpired = { onAuthExpired() }

        bindViews()
        loadChannels()

        player = PlayerManager(this, app.prefs).also { it.callback = this }

        // 直连第一个内核就失败：**不再自动改走中转**（用户口径：中转默认不用）。
        // 仍然立刻放弃后面几个内核——直连失败基本都是网络层问题（源站在这个网络里
        // 不可达 / DNS 污染 / SNI 被重置），换内核修不好。
        player.onDirectFailed = { reason ->
            main.post {
                // 记住这个台直连不通：会话内再切回来时立刻进错误层并提示可以手动中转，
                // 不再让它每次都先撞一次 TLS 握手失败（那个往返在低端盒子上就是一两秒）。
                current?.let { directBrokenChannels += it.id }
                Log.w(TAG, "直连失败: $reason")
                handleDirectFailure(reason)
            }
        }

        snapshot = findViewById(R.id.snapshot)
        setupRenderTarget()

        // 自动播放不能在这里做：没有本地缓存时 loadChannels() 走的是异步 bootstrap，
        // 这一刻 channels 还是空的，直接判断会永远不播。交给 applyBootstrap 触发。
        pendingChannelId = intent.getLongExtra(EXTRA_CHANNEL_ID, 0)
        Log.i(TAG, "onCreate: 初始 channels=${channels.size} 待播=$pendingChannelId")

        setupTouchGestures()
    }

    // ---------------------------------------------------------------- 触控手势
    //
    // 电视上很多场景没有遥控器（触摸屏一体机、用鼠标的盒子、模拟器调试），
    // 所以补一套和遥控器等价的手势：
    //
    //   单击画面        呼出 / 收起 OSD
    //   从左往右滑      打开频道面板（分类 + 频道 + 节目单）
    //   从右往左滑      打开设置菜单
    //   上滑 / 下滑     下一个台 / 上一个台
    //   左侧边缘上下拖  调亮度（和换台区分开，否则垂直方向会打架）
    private var gestureDetector: android.view.GestureDetector? = null
    private var downX = 0f
    private var downY = 0f
    private var brightnessDragging = false
    private var brightnessStart = -1f

    // 触屏没有「长按 OK」这个键：锁着的时候如果只能靠遥控器解锁，
    // 纯触摸设备（手机、触屏一体机）就彻底没出口了。
    // 所以长按画面 = 长按 OK，同样弹解锁键盘。
    private var touchHoldFired = false
    private val touchHoldRunnable = Runnable {
        touchHoldFired = true
        if (lockActive() && !pinPadShowing) showPinPad()
    }

    private fun setupTouchGestures() {
        val root = findViewById<android.view.View>(R.id.root) ?: return
        gestureDetector = android.view.GestureDetector(this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
                    // 长按已经处理过（弹了解锁键盘），松手这一刻不要再当成单击。
                    if (touchHoldFired) {
                        touchHoldFired = false
                        return true
                    }
                    // 解锁键盘上的点按归键盘自己，别透到播放层。
                    if (pinPadShowing) return true
                    // 面板/设置菜单开着时，点空白处的触屏语义是「收起」。
                    // 遥控器靠 BACK，触屏没有 BACK —— 原来这里直接 return false，
                    // 于是在手机上点空白什么都不会发生，只能再滑一次或者去按返回。
                    if (panelVisible || menuVisible) {
                        if (menuVisible) closeSettingsMenu()
                        if (panelVisible) closePanel()
                        return true
                    }
                    // 回看模式下点屏幕要出「回看控制条」，不是频道信息条。
                    // 原来这里不分模式，回看里点一下就弹出 OSD（频道名/内核/线路），
                    // 用户以为「点回看没进控制界面」。
                    if (replayWindow != null) {
                        // 触屏语义对齐播放器习惯：点画面中间就是暂停/继续。
                        // 条收着的时候先唤出来——否则暂停了却没有时间码可看，
                        // 用户会以为「点了没反应」（实测第一版就是这么被误解的）。
                        if (!replayBarVisible) showReplayBar()
                        toggleReplayPause()
                        return true
                    }
                    if (osdVisible) hideOsd() else showOsd()
                    return true
                }
            })

        root.setOnTouchListener { _, ev ->
            gestureDetector?.onTouchEvent(ev)
            handleGesture(ev)
            true
        }
    }

    private fun handleGesture(ev: android.view.MotionEvent): Boolean {
        val slop = (24 * resources.displayMetrics.density).coerceAtLeast(24f)
        val screenW = resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(1f)
        val screenH = resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(1f)

        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                brightnessDragging = false
                brightnessStart = -1f
                // 长按画面 = 长按 OK：锁定时弹解锁键盘（触屏唯一的解锁入口）
                touchHoldFired = false
                main.removeCallbacks(touchHoldRunnable)
                if (lockActive() && !pinPadShowing) {
                    main.postDelayed(touchHoldRunnable, KioskLock.HOLD_MS)
                }
            }

            android.view.MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                // 手指一动就不是长按了，撤掉定时器
                if (Math.abs(dx) > slop || Math.abs(dy) > slop) main.removeCallbacks(touchHoldRunnable)
                // 只在「左边缘 + 以垂直为主」时进入亮度模式，
                // 避免和上下滑换台抢事件。
                if (!brightnessDragging &&
                    downX < screenW * 0.25f &&
                    Math.abs(dy) > slop &&
                    Math.abs(dy) > Math.abs(dx) * 1.5f
                ) {
                    brightnessDragging = true
                    brightnessStart = currentScreenBrightness()
                }
                if (brightnessDragging) {
                    val v = (brightnessStart - dy / screenH).coerceIn(0.05f, 1f)
                    setScreenBrightness(v)
                    switchTip.text = "亮度 ${(v * 100).toInt()}%"
                    switchTip.visibility = android.view.View.VISIBLE
                }
            }

            android.view.MotionEvent.ACTION_UP -> {
                main.removeCallbacks(touchHoldRunnable)
                // 长按已经处理过（弹了解锁键盘），松手不再当滑动或单击
                if (touchHoldFired) {
                    touchHoldFired = false
                    return true
                }
                if (brightnessDragging) {
                    brightnessDragging = false
                    main.postDelayed({
                        if (switchTip.text.startsWith("亮度")) switchTip.visibility = android.view.View.GONE
                    }, 900)
                    return true
                }
                val dx = ev.x - downX
                val dy = ev.y - downY
                when {
                    Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.5f -> {
                        // 方向按「从哪边滑出来」算，不是「往哪边滑」：
                        //   从左往右滑（dx > 0） -> 频道面板从左边出来
                        //   从右往左滑（dx < 0） -> 设置菜单从右边出来
                        if (dx > 0) openPanel() else toggleSettingsMenu()
                    }
                    Math.abs(dy) > slop && Math.abs(dy) > Math.abs(dx) * 1.5f -> {
                        // 上滑 = 下一个台，下滑 = 上一个台
                        switchReason = "触屏上下滑"
                        switchBy(if (dy < 0) +1 else -1)
                    }
                }
            }
        }
        return false
    }

    /** 当前窗口亮度；未显式设置过时返回系统亮度。 */
    private fun currentScreenBrightness(): Float {
        val v = window.attributes.screenBrightness
        if (v >= 0f) return v
        return try {
            android.provider.Settings.System.getInt(
                contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS
            ) / 255f
        } catch (t: Throwable) {
            0.5f
        }
    }

    /** 只改本窗口亮度，不动系统设置（退出播放页自动恢复）。 */
    private fun setScreenBrightness(v: Float) {
        val attrs = window.attributes
        attrs.screenBrightness = v
        window.attributes = attrs
    }

    /**
     * 遥控换台的入口。
     *
     * 为什么必须实现：PlayerActivity 在 manifest 里是 singleTask，
     * 已经在播时 startActivity 不会新建实例，只会回调 onNewIntent。
     * 没有这个方法，遥控指令虽然发出去了（服务端也显示已转发），
     * 电视却停在原来的台上——用户看到的就是"遥控换台没反应"。
     */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // 必须更新 Activity 持有的 intent，否则后续 getIntent() 还是旧的
        setIntent(intent)
        val targetId = intent?.getLongExtra(EXTRA_CHANNEL_ID, 0) ?: 0
        if (targetId <= 0) return
        Log.i(TAG, "onNewIntent: 遥控换台 -> $targetId")
        switchReason = "远控指令（服务端/App 转发）"
        switchToChannelById(targetId)
    }

    /**
     * 按 id 换台。频道列表可能还没就绪，这种情况先记账。
     *
     * 只接受列表里真实存在的频道：遥控传的是不可信输入，
     * 指向不存在的 id 应当安静忽略，而不是让播放器去请求一个空频道。
     */
    private fun switchToChannelById(id: Long) {
        val idx = channels.indexOfFirst { it.id == id }
        if (idx < 0) {
            if (channels.isEmpty()) {
                // 列表还没加载完：等 applyBootstrap 再处理
                pendingRemoteChannelId = id
                Log.i(TAG, "onNewIntent: 列表未就绪，暂存 $id")
            } else {
                // 列表已就绪但没有这个频道：拒绝，不改变当前播放
                Log.w(TAG, "onNewIntent: 频道 $id 不存在，忽略")
            }
            return
        }
        pendingRemoteChannelId = 0L
        index = idx
        playChannel(channels[idx])
    }

    /**
     * 按「渲染方式」设置选一套渲染目标并绑定播放器。
     *
     * 自动 = 优先 TextureView：实测这台 Amlogic 盒子用 SurfaceView 时
     * 解码器不往 Surface 写帧（DequeueBuffer time out），画面全黑。
     */
    private fun setupRenderTarget() {
        val mode = app.prefs.renderView
        // 默认改为 SurfaceView。
        //
        // 历史：这台 Amlogic 盒子用 SurfaceView 曾报 DequeueBuffer time out，
        // 于是改成优先 TextureView。但实测 TextureView 下解码器同样出不了帧
        // （wait timeout 刷屏，画面全黑），两条路都试过。
        // 现在以 SurfaceView 为默认——它是硬解的正常输出路径，
        // TextureView 需要 GPU 拷贝，在 Amlogic 上更容易出问题。
        // 设置里仍可切回 TextureView。
        val useTexture = mode == "texture"
        Log.i(TAG, "渲染方式=$mode 使用=" + if (useTexture) "TextureView" else "SurfaceView")

        // 渲染目标必须真正 VISIBLE。
        //
        // 这里曾经把 surfaceTex 设成 GONE，而 GONE 的视图**不参与布局**，
        // onSurfaceTextureAvailable 永远不会回调 —— videoSurface 一直是 null，
        // VLC / mpv 拿不到 Surface，画面全黑。
        // 这台电视的 Exo 硬解会失败并回退到 VLC，于是表现为「电视无法播放」。
        //
        // 两个目标互斥：按「渲染方式」只显示一个，另一个 GONE。
        surface.visibility = if (useTexture) android.view.View.GONE else android.view.View.VISIBLE
        surfaceTex.visibility = if (useTexture) android.view.View.VISIBLE else android.view.View.GONE

        // PlayerView 只给 Exo 用。它在布局里位于最上层，
        // 给 VLC / mpv 时必须隐藏，否则会盖住下面的渲染目标。
        // 初始显示它（默认链首选 Exo），真正的切换在 onEngineChanged 里做。
        // 渲染目标二选一：TextureView（GPU 合成，老盒子更稳）或 SurfaceView。
        // 两者都在 videoAspect 里，比例由它统一处理。
        surface.visibility = if (useTexture) android.view.View.GONE else android.view.View.VISIBLE
        surfaceTex.visibility = if (useTexture) android.view.View.VISIBLE else android.view.View.GONE

        if (useTexture) {
            surfaceTex.surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                    Log.i(TAG, "TextureView 就绪 ${w}x$h")
                    videoSurface = android.view.Surface(st)
                    player.attach(videoSurface, findViewById(android.R.id.content))
                    if (!player.isPlaying) current?.let { playChannel(it) }
                }

                override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) {}

                override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
                    player.onSurfaceDestroyed()
                    videoSurface?.release()
                    videoSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {}
            }
        } else {
            surface.holder.addCallback(object : android.view.SurfaceHolder.Callback {
                override fun surfaceCreated(h: android.view.SurfaceHolder) {
                    Log.i(TAG, "SurfaceView 就绪，绑定播放器")
                    // 不再给 VLC 传 VLCVideoLayout（见 onEngineChanged 的说明）
                    player.attachVideoLayout(null)
                    player.attach(surface.holder.surface, findViewById(android.R.id.content))
                    val pending = pendingAutoPlayChannel
                    if (pending != null) {
                        pendingAutoPlayChannel = null
                        Log.i(TAG, "Surface 就绪，补播挂起的台：${pending.name}")
                        playChannel(pending)
                    } else if (!player.isPlaying) {
                        current?.let { playChannel(it) }
                    }
                }

                override fun surfaceChanged(h: android.view.SurfaceHolder, f: Int, w: Int, hh: Int) {}

                override fun surfaceDestroyed(h: android.view.SurfaceHolder) {
                    // 必须通知内核松手：否则 libVLC 会拿着已销毁的 Surface
                    // 在自己的线程里抛 IllegalStateException，把播放页整个崩掉。
                    Log.i(TAG, "Surface 销毁，通知播放器断开")
                    player.onSurfaceDestroyed()
                }
            })
        }
    }

    private fun bindViews() {
        surface = findViewById(R.id.surface)
        surfaceTex = findViewById(R.id.surfaceTex)
        videoAspect = findViewById(R.id.videoAspect)
        curtain = findViewById(R.id.curtain)
        loading = findViewById(R.id.loading)
        loadingText = findViewById(R.id.loadingText)
        splashOverlay = findViewById(R.id.splashOverlay)
        // 12 秒撤不掉就强撤：起播卡住时不能让开屏层永远盖着
        main.postDelayed(splashTimeout, 12_000)
        // 每小时查一次跨天
        main.postDelayed(dayRolloverTick, 60 * 60 * 1000L)
        splashStage = findViewById(R.id.splashStage)
        switchTip = findViewById(R.id.switchTip)
        osd = findViewById(R.id.osd)
        osdName = findViewById(R.id.osdName)
        osdNow = findViewById(R.id.osdNow)
        osdNo = findViewById(R.id.osdNo)
        osdNext = findViewById(R.id.osdNext)
        osdLogo = findViewById(R.id.osdLogo)
        osdBadges = findViewById(R.id.osdBadges)
        osdRate = findViewById(R.id.osdRate)
        osdProgress = findViewById(R.id.osdProgress)
        replayBar = findViewById(R.id.replayBar)
        replayTitle = findViewById(R.id.replayTitle)
        replayClock = findViewById(R.id.replayClock)
        replayProgress = findViewById(R.id.replayProgress)
        rbBack = findViewById(R.id.rbBack)
        rbPlay = findViewById(R.id.rbPlay)
        rbFwd = findViewById(R.id.rbFwd)
        rbLive = findViewById(R.id.rbLive)
        rbBack.setOnClickListener { seekReplay(-ReplaySteps.BUTTON_STEP_MS) }
        rbFwd.setOnClickListener { seekReplay(+ReplaySteps.BUTTON_STEP_MS) }
        rbPlay.setOnClickListener { toggleReplayPause() }
        rbLive.setOnClickListener { backToLive() }
        // 进度条可拖。拖动时只改时间码，**松手才 seek**——
        // 拖一下就 seek 一次会把播放器拖垮（手机端同一条结论）。
        replayProgress.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val win = replayWindow ?: return
                replayScrubbing = true
                val target = if (win.durationMs > 0) win.durationMs * progress / 1000 else 0L
                replayClock.text = ClockText.pair(target, win.durationMs)
            }

            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {
                replayScrubbing = true
            }

            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                replayScrubbing = false
                val win = replayWindow ?: return
                val bar = sb ?: return
                val target = if (win.durationMs > 0) win.durationMs * bar.progress / 1000 else 0L
                seekReplayTo(target)
            }
        })
        panel = findViewById(R.id.channelPanel)
        panelTitle = findViewById(R.id.panelTitle)
        panelList = findViewById(R.id.panelList)
        panelEmpty = findViewById(R.id.panelEmpty)
        favBtn = findViewById(R.id.favBtn)
        // C1：收藏必须有**明确动作**。之前 Api.favorite 在本页零调用，
        // 「收藏」分组又只在非空时出现 —— 新用户既看不到也没法收藏。
        favBtn.setOnClickListener { toggleFavoriteOnFocused() }
        numberTip = findViewById(R.id.numberTip)
        setupPinPad()
        settingsMenu = findViewById(R.id.settingsMenu)
        subMenu = findViewById(R.id.subMenu)
        subMenuTitle = findViewById(R.id.subMenuTitle)
        subMenuRow = findViewById(R.id.subMenuRow)
        // 右侧设置菜单：一级 9 项，二级**焦点移过去就展开**（对齐参考实现）。
        //
        // 之前要按 OK 才展开，和参考实现不一致：光标在菜单里上下移动时，
        // 左边应该实时显示当前项的选项，不然用户得先"点进去"才知道有什么可调。
        val specs = mapOf(
            R.id.miAspect to SubSpec("画面比例", listOf("自动", "16:9", "4:3", "铺满"),
                { listOf("auto", "16:9", "4:3", "fill").indexOf(app.prefs.aspect).coerceAtLeast(0) }) { i ->
                app.prefs.aspect = listOf("auto", "16:9", "4:3", "fill")[i]
                toastTip("画面比例：" + listOf("自动", "16:9", "4:3", "铺满")[i])
            },
            // 界面模式：auto / 电视 / 手机。
            // 手机设置页早就有这一项，但**电视设置菜单里没有**——
            // 在手机上跑电视界面时，用户只能看到这个菜单，所以等于没有入口。
            R.id.miUiMode to SubSpec("界面模式", listOf("自动", "电视", "手机"),
                { listOf("auto", "tv", "phone").indexOf(app.prefs.uiMode).coerceAtLeast(0) }) { i ->
                app.prefs.uiMode = listOf("auto", "tv", "phone")[i]
                toastTip("界面模式：" + listOf("自动", "电视", "手机")[i] + "（重开应用生效）")
            },
            R.id.miDecode to SubSpec("解码方式", listOf("自动", "硬件解码", "软件解码"),
                { listOf("auto", "hard", "soft").indexOf(app.prefs.decode).coerceAtLeast(0) }) { i ->
                app.prefs.decode = listOf("auto", "hard", "soft")[i]
                toastTip("解码方式：" + listOf("自动", "硬件解码", "软件解码")[i])
            },
            // ★ 这里以前写的是 bufferMs ——「超时换源」改的是缓冲，不是超时，
            // 而且 toast 还写着"缓冲"，等于这一项完全没接线。
            // 真正该改的是「多久没数据就换源」= startTimeoutMs。
            R.id.miTimeout to SubSpec("超时换源", listOf("8 秒", "12 秒", "16 秒", "20 秒"),
                { listOf(8000, 12000, 16000, 20000).indexOf(app.prefs.startTimeoutMs).coerceAtLeast(0) }) { i ->
                app.prefs.startTimeoutMs = listOf(8000, 12000, 16000, 20000)[i]
                toastTip("无数据超过 " + listOf("8 秒", "12 秒", "16 秒", "20 秒")[i] + " 就换源")
            },
            // 这一项实际改的是界面缩放，标题写「列表配置」对不上，容易以为没接线
            R.id.miList to SubSpec("界面缩放",
                com.litv.tv.data.UiScaleOptions.all.map { it.label },
                { com.litv.tv.data.UiScaleOptions.keys.indexOf(app.prefs.uiScale).coerceAtLeast(0) }) { i ->
                app.prefs.uiScale = com.litv.tv.data.UiScaleOptions.keys[i]
                toastTip("界面缩放：" + com.litv.tv.data.UiScaleOptions.all[i].label + "（重开列表生效）")
            },
        )
        // 焦点落到有选项的项上就展开；移到没有选项的项上则收起
        listOf(R.id.miLine, R.id.miAspect, R.id.miDecode, R.id.miTimeout,
                R.id.miList, R.id.miUiMode, R.id.miDisplay, R.id.miPrefs, R.id.miOther)
            .forEach { id ->
                findViewById<TextView>(id).setOnFocusChangeListener { _, has ->
                    if (!has) return@setOnFocusChangeListener
                    // 焦点到就展开：参考实现里光标移到哪项，左边就显示哪项的选项，
                    // 不用先按 OK 进去看。
                    subMenuOwner = findViewById(id)
                    // 焦点回到一级菜单，说明用户离开了设置行——立刻停用，
                    // 否则下一次下移又会飘进左边的行里。
                    if (rowsActive) setRowsFocusable(false)
                    val spec = specs[id]
                    when {
                        spec != null -> openSubMenu(spec, findViewById(id))
                        id == R.id.miDisplay -> openInlineRows("play")
                        id == R.id.miPrefs -> openInlineRows("interact")
                        id == R.id.miOther -> openInlineRows("device")
                        id == R.id.miLine -> openLinePicker()    // 和别的项一致：聚焦就展开
                        else -> closeSubMenu(keepFocus = true)
                    }
                }
            }
        // OK：焦点进二级；没有二级的直接执行
        // 左键进入左边的选项列（选项在左边，用左键最直觉）。
        // OK 留给"在选项里确认"，不再兼做进入。
        val enterable = specs.keys + setOf(R.id.miDisplay, R.id.miPrefs, R.id.miOther, R.id.miLine)
        enterable.forEach { id ->
            findViewById<TextView>(id).setOnKeyListener { _, code, ev ->
                if (code != android.view.KeyEvent.KEYCODE_DPAD_LEFT) return@setOnKeyListener false
                // ★ DOWN 就要执行并消费：只处理 UP 的话，DOWN 会先被 Activity
                // 的按键分发拿走（左键=开频道面板），UP 根本到不了这里。
                if (ev.action == android.view.KeyEvent.ACTION_DOWN) enterSub()
                true
            }
        }
        // 触摸支持：spec 类项（画面比例/解码方式/超时换源/列表配置）的二级面板
        // 原来只在**聚焦**时展开，而触摸模式下点击不会让 View 获得焦点，
        // 于是手指点上去毫无反应——这就是"触摸没接上"。
        specs.forEach { (id, spec) ->
            findViewById<TextView>(id).setOnClickListener {
                subMenuOwner = findViewById(id)
                openSubMenu(spec, findViewById(id))
                enterSub()
            }
        }
        // 线路选择要拉接口，不能跟着焦点走（每次移动都请求一次），保持点击触发
        findViewById<TextView>(R.id.miLine).setOnClickListener { openLinePicker() }
        findViewById<TextView>(R.id.miDisplay).setOnClickListener {
            openInlineRows("play", findViewById(R.id.miDisplay))
            setRowsFocusable(true); focusFirstRow()
        }
        findViewById<TextView>(R.id.miPrefs).setOnClickListener {
            openInlineRows("interact", findViewById(R.id.miPrefs))
            setRowsFocusable(true); focusFirstRow()
        }
        findViewById<TextView>(R.id.miOther).setOnClickListener {
            openInlineRows("device", findViewById(R.id.miOther))
            setRowsFocusable(true); focusFirstRow()
        }
        epgPanel = findViewById(R.id.epgPanel)
        epgHandle = findViewById(R.id.epgHandle)
        panelRightGap = findViewById(R.id.panelRightGap)

        epgDayList = findViewById(R.id.epgDayList)
        epgDayList.layoutManager = LinearLayoutManager(this)
        epgDayList.adapter = epgDayAdapter
        rebuildDayList()
        epgDayAdapter.onPick = { day ->
            epgDayEpoch = day.epochDay
            refreshEpgColumn()
            // 焦点留在刚点的日期上：之前这里直接 epgList.requestFocus()，
            // 用户刚选完日期焦点就跑到右边节目列表，感觉是"乱跳"。
            focusDayList()
        }
        // 把手：聚焦后按 OK 展开节目单（参考实现里节目单默认是收起的一列）
        epgHandle.isFocusable = true
        epgHandle.isClickable = true
        epgHandle.setOnClickListener { openEpg() }
        epgTitle = findViewById(R.id.epgTitle)
        epgList = findViewById(R.id.epgList)
        infoLogo = findViewById(R.id.infoLogo)
        infoName = findViewById(R.id.infoName)
        infoNow = findViewById(R.id.infoNow)
        infoNext = findViewById(R.id.infoNext)
        infoLine = findViewById(R.id.infoLine)
        infoProgress = findViewById(R.id.infoProgress)
        infoTime = findViewById(R.id.infoTime)
    }

    private fun loadChannels() {
        val cached = app.prefs.cachedBootstrap
        if (cached.isNotBlank()) {
            runCatching {
                val b = Gson().fromJson(cached, Bootstrap::class.java)
                applyBootstrap(b)
            }
        }
        // 缓存里的 sources 可能不全（老版本只下发过部分源），所以不能只看
        // srcNames 是否为空——那样源 2、源 3 会一直显示成「源 2」「源 3」。
        // 判据改成：频道里出现过的 sourceId，只要有一个没有名字就补拉一次。
        val missingSrcName = channels.asSequence()
            .map { it.sourceId }
            .filter { it > 0 }
            .distinct()
            .any { !srcNames.containsKey(it) }
        if (channels.isEmpty() || missingSrcName) {
            if (channels.isEmpty()) setSplashStage("正在连接服务器…")
            app.api.bootstrap(onOk = { b ->
                Log.i(TAG, "bootstrap 完成: 频道=${b.channels.size} 源=${b.sources.size}")
                // 写缓存：不写的话下次冷启动还要等一次网络 bootstrap
                // （实测那是启动耗时里最大的 6.8 秒）
                runCatching { app.prefs.cachedBootstrap = Gson().toJson(b) }
                applyBootstrap(b)
            }, onErr = { e ->
                // 以前这里是空 lambda：解析失败、401、网络错全静默，
                // 于是界面一直用缓存，源名永远停在旧值也查不出原因。
                Log.w(TAG, "bootstrap 失败: $e")
            })
        }
        panelAdapter = ChannelAdapter(
            logoMaxPx = app.tier.logoMaxPx,
            onClick = { ch ->
                closePanel()
                val i = channels.indexOfFirst { it.id == ch.id }
                if (i >= 0) index = i
                if (ch.id == current?.id && player.isPlaying) {
                    Log.i(TAG, "选中当前正在播的台，跳过重播：${ch.name}")
                } else {
                    switchReason = "频道面板点击"
                    playChannel(ch)
                }
                // 面板里换台也要给一次 OSD 反馈：↑↓ 换台和数字键跳台都会 showOsd()，
                // 只有这条路漏了——面板一关就什么都不显示，用户不知道切到了哪个台。
                showOsd()
            },
            onLongClick = { ch -> toggleFavorite(ch) },
            // 焦点移到哪个台，右侧节目单就显示哪个台的节目（不是正在播的那个）
            onFocus = { ch ->
                panelLastFocusId = ch.id
                focusEpgChannelId = ch.id
                if (epgVisible) refreshEpg(ch.id)
            },
        )
        panelList.layoutManager = LinearLayoutManager(this)
        panelList.adapter = panelAdapter
        // 界面缩放档位在设置里改完立刻生效（下次进面板就能看到）
        panelAdapter.setUiScale(app.prefs.uiScale)

        // 最左侧源列表：全部源 / 自建源 / 内置源
        srcList = findViewById(R.id.srcList)
        srcList.layoutManager = LinearLayoutManager(this)
        srcList.adapter = srcAdapter
        // 源列用淡底选中态：分组列是亮蓝实底，两列同时高亮时不会混成一个。
        srcAdapter.subtleSelected = true
        srcAdapter.onPick = { name -> onPickSource(name) }

        // 左侧分类列表
        grpList = findViewById(R.id.grpList)
        grpList.layoutManager = LinearLayoutManager(this)
        grpList.adapter = grpAdapter
        grpAdapter.onPick = { name ->
            selGroup = name ?: ""
            applyChannelFilter()
            index = 0
            panelList.scrollToPosition(0)
        }
        submitPanelList(channels)
        panelTitle.text = "频道列表（${channels.size}）"

        epgAdapter = EpgAdapter()
        epgList.layoutManager = LinearLayoutManager(this)
        epgList.adapter = epgAdapter
        epgEmpty = findViewById(R.id.epgEmpty)
        // C3：点节目看详情。之前这个回调根本没接线，点节目毫无反应。
        epgAdapter.onProgramClick = { p -> onProgramAction(p) }
        // C4：点标题切换分类
        epgTitle.setOnClickListener { cycleEpgCategory() }
    }

    /**
     * 节目详情弹层（C3），顺带提供 C5 提醒 / C6 预约录制。
     *
     * 为什么放在这里而不是单独一页：电视上多一层页面就多一次"返回"，
     * 用户看完详情多半是要么设提醒、要么接着看，用弹层最省事。
     */
    /**
     * 回看某个频道（时移缓冲）。
     *
     * 服务端只在「有人看过这个台」时才有缓冲，所以先问 available_seconds；
     * 没有缓冲就明确告诉用户，而不是切过去黑屏。
     */
    /**
     * 内置源（央视频）回看。
     *
     * 播放地址指向本地代理的 /rp/ 路由，真实取流由代理用 Cronet/OkHttp 代发：
     * 那个回看 CDN 对 TLS 栈敏感，HttpURLConnection 一律 Connection reset。
     *
     * 节目单给的是 xmltv 时间（本地时区的 Unix 秒），正好就是央视频接口要的
     * starttime/endtime，不用换算。
     */
    private fun openYspReplay(ch: Channel, p: com.litv.tv.data.EpgProgram?) {
        val now = System.currentTimeMillis() / 1000
        val start = p?.startAt ?: return
        val end = p?.endAt ?: (start + 1800)
        // 央视频只提供 7 天内的回看
        if (start < now - 7 * 86400) {
            toastTip("央视频只提供最近 7 天的回看")
            return
        }
        val url = com.litv.tv.data.LocalHlsProxy.replayUrlFor(ch.id, start, end)
        if (url == null) {
            toastTip("回看不可用：本地代理未启动")
            return
        }
        toastTip("回看：" + (p?.title ?: "所选时段"))
        player.directMode = false
        session.play(
            PlaySource.Builtin(
                ch.id, url,
                mapOf("User-Agent" to "qqlive"),
                app.prefs.engine,
            ),
        )
        // 节目时长 = 这段回看的总长，控制条据此画进度。
        // 起播是异步的，但窗口信息不依赖播放器——先挂上，
        // 起播失败时 clearReplay 会在下次换台时兜掉。
        exitPanelForReplay()
        // 记住"这一段怎么重新打开"：VLC 一个分片抖动就报 ENDED，
        // 那时要靠它按播放头位置把同一段回看接上（见 onReplayFinished）。
        replayOrigin = ReplayOrigin(ch, start, end, "${ch.name} · ${p?.title ?: "回看"}")
        replayRetries = 0
        enterReplay(
            ch,
            ReplayWindow(
                durationMs = ((end - start) * 1000L).coerceAtLeast(1L),
                title = "${ch.name} · ${p?.title ?: "回看"}",
            ),
        )
    }

    private fun openTimeshiftFor(ch: Channel, p: com.litv.tv.data.EpgProgram? = null) {
        // 内置源（央视频）走自己的回看：服务端的 timeshift 只认它自己的频道表，
        // 央视频这 27 个台它根本不知道，调过去必然失败。
        if (com.litv.tv.data.YspClient.isYspChannel(ch.id)) {
            openYspReplay(ch, p)
            return
        }
        app.api.timeshift(ch.id,
            onOk = { info ->
                if (!info.enabled || info.availableSeconds <= 0) {
                    toastTip("这个台暂时没有可回看的缓冲")
                    return@timeshift
                }
                val abs = app.api.absolute(info.url)
                val minutes = info.availableSeconds / 60
                toastTip("回看中（可回看约 $minutes 分钟）")
                session.play(
                    PlaySource.Timeshift(
                        ch.id, abs,
                        mapOf("User-Agent" to LitvUA.ANDROID),
                        app.prefs.engine,
                    ),
                )
                exitPanelForReplay()
                enterReplay(
                    ch,
                    ReplayWindow(
                        durationMs = info.availableSeconds * 1000L,
                        title = "${ch.name} · 回看（约 $minutes 分钟）",
                    ),
                )
            },
            onErr = { toastTip("回看不可用：$it") })
    }


    /**
     * 点节目单里的某一档：**就地执行**，不弹对话框。
     *
     * 原来的做法是弹一个 AlertDialog（标题 + 时间 + 简介 + 三个按钮）。
     * 电视上弹层会整块盖住画面，用户按 OK 只是想"回看这一档"或"预约"，
     * 却被推进一个需要再按两次返回的模态框——这就是"太突兀"的来源。
     *
     * 现在：正在播 -> 提示；已播完 -> 直接回看；未播 -> 直接预约（再按取消）。
     */
    /**
     * 这个台的已播节目能不能回看。
     *
     * 内置源（央视频）：客户端本地代理直连回看 CDN，任何部署都能回看。
     * 其它源：只能走服务端 `/tv/timeshift`，边缘实例（`server.version=edge`）没有这个接口，
     * 点了必然失败——所以干脆不画按钮，别让用户对着一个死按钮点。
     * 服务端版本还没拿到时按「能」处理，避免刚进面板就用错结论把按钮藏起来。
     */
    private fun replayCapableOf(ch: Channel?): Boolean {
        // 查不到频道时按「能」处理：宁可多画一个按钮，也不能因为查不到就把
        // 内置源（央视频）本来就有的回看一起藏掉——真机反馈过一次。
        if (ch == null) return true
        return com.litv.tv.data.ReplayCapability.canReplay(
            isBuiltin = com.litv.tv.data.YspClient.isYspChannel(ch.id),
            serverVersion = serverVersion,
        )
    }

    /**
     * 记一次「回看失败」：冷却期内不再给这个台画「回看」角标。
     *
     * 判据只覆盖「部署方式支不支持」是不够的——央视频回看 CDN 抽风时角标照画、
     * 点进去必失败，用户只能反复进死路。这里把「刚失败过」也纳入显示判据，
     * 成功播一次即清除（见 session.listener 进 Playing 那段）。
     */
    private fun noteReplayFailure(why: String) {
        val id = replayOrigin?.channel?.id ?: current?.id ?: 0L
        com.litv.tv.data.ReplayFailureMemo.markFailed(id, System.currentTimeMillis())
        Log.w(TAG, "回看失败记账：ch=$id（$why），${com.litv.tv.data.ReplayFailureMemo.COOLDOWN_MS / 60000} 分钟内不再画这个台的回看角标")
        applyEpgCapability()
    }

    /** 按当前节目单所属频道，决定节目行要不要画「回看」。 */
    private fun applyEpgCapability() {
        // 播放层也会调它（回看失败/成功时刷新角标），那时面板可能一次都没打开过。
        if (!::epgAdapter.isInitialized) return
        // ★ 只按 id 判，不要查 allChannels：client_parse 模式下
        //   `allChannels = parsed.channels`（不含央视频），内置源频道查不到，
        //   一查空就把内置源本来就有的「回看」全藏了——真机上就是这么退化的。
        val id = epgProgramsChannelId
        val base = id == 0L || com.litv.tv.data.ReplayCapability.canReplay(
            isBuiltin = com.litv.tv.data.YspClient.isYspChannel(id),
            serverVersion = serverVersion,
        )
        val cooling = com.litv.tv.data.ReplayFailureMemo.isCoolingDown(id, System.currentTimeMillis())
        val capable = base && !cooling
        Log.i(TAG, "回看角标：ch=$id server=$serverVersion base=$base cooling=$cooling capable=$capable")
        epgAdapter.setReplayCapable(capable)
    }

    private fun onProgramAction(p: com.litv.tv.data.EpgProgram) {
        val ch = current ?: return
        val now = System.currentTimeMillis() / 1000
        // 点了没反应时唯一能分清「没点到」和「点了但走不到起播」的线索：
        // 面板开着时 switchTip 被浮层压住看不见，只能靠这行日志。
        Log.i(TAG, "点节目：${p.title} ${p.startAt}..${p.endAt} now=$now ch=${ch.name}(${ch.id})")
        // 记下当前焦点在节目列的位置：预约后要重新提交列表（星标/已预约要刷新），
        // 提交会清掉焦点，不还回去的话焦点会跳出节目列、落到日期列上。
        val keepPos = run {
            val f = epgList.focusedChild
            if (f != null) epgList.getChildAdapterPosition(f) else epgAdapter.currentPosition()
        }
        when {
            p.startAt <= now && p.endAt > now -> toastTip("正在播放：" + p.title)

            p.endAt in 1 until now -> {
                // 已播完：直接回看
                if (!replayCapableOf(ch)) {
                    // 按钮已经不画了，但键盘仍能聚焦到这一行，所以这里再兜一层：
                    // 给一句真话，不要静默发一个注定失败的请求。
                    Log.i(TAG, "该台不支持回看，忽略：${ch.name}(${ch.id}) server=$serverVersion")
                    toastTip("这个台不支持回看")
                    return
                }
                openTimeshiftFor(ch, p)
            }

            else -> {
                // 未播：预约 / 取消预约，就地切换
                if (reservedStarts.contains(p.startAt)) {
                    reservedStarts.remove(p.startAt)
                    // 服务端没有删除提醒的接口，这里只做本机标记撤销，
                    // 已经推送的提醒不受影响——如实提示，不假装已删。
                    toastTip("已取消本机标记（服务端已排的提醒不会撤回）")
                } else {
                    // 预约只在本地记录：到点提醒属于本机行为，不需要服务端参与
                    com.litv.tv.data.ReminderStore.add(this, p.startAt, ch.id, p.title)
                    reservedStarts.add(p.startAt)
                    toastTip("已预约：" + p.title)
                    refreshEpgColumn()
                    epgList.post {
                        val vh = epgList.findViewHolderForAdapterPosition(keepPos)
                        if (vh != null) vh.itemView.requestFocus() else epgList.requestFocus()
                    }
                }
            }
        }
    }


    /** 存全量频道 + 分组名 + 收藏，供「列表内左右键切分组」用。 */
    /**
     * 服务端频道 + 内置源（央视频）。
     *
     * 内置源的频道表在客户端本地，服务端完全不知道它们，
     * 所以只要拿到服务端频道列表，就得在这里补一次。
     * （client_parse 模式下 M3uClient.adopt 已经补过，那边不会走这里。）
     */
    /**
     * 取频道对应的 xmltv id。
     *
     * 内置源（央视频）的 Channel 构造时 xmltv 可能还没加载完，所以 epgId 是空的；
     * 这里在**用到的时候**再按频道名查一次：
     * 「CCTV-1 综合」→ normalizeName 去掉 -/空格 → `cctv1综合`，
     * 而 xmltv 里是 `CCTV1`，idByName 的前缀匹配能对上。
     * 查不到就返回空，不影响播放。
     */
    private fun epgIdOf(ch: Channel): String {
        if (ch.epgId.isNotBlank()) return ch.epgId
        if (!com.litv.tv.data.YspClient.isYspChannel(ch.id)) return ""
        val hit = runCatching { app.epg.idByName(ch.name) }.getOrDefault("")
        // 排障用（仅 debug）：区分「名字匹配不上」和「xmltv 里这个台真没节目」
        if (hit.isBlank()) {
            android.util.Log.d(TAG, "epgIdOf: name=${ch.name} 匹配不到 xmltv 频道")
        }
        return hit
    }

    private fun withBuiltin(list: List<Channel>): List<Channel> {
        // client_parse 模式下 M3uClient.adopt 已经补过一次，这里按 id 去重，
        // 避免「解析完成后又走一次 applyBootstrap」时出现两份央视频。
        val ids = list.mapTo(HashSet()) { it.id }
        val builtin = com.litv.tv.data.YspClient.toChannels()
            .filterNot { it.id in ids }
            // 这里**不**预先算 epgId：withBuiltin 往往在 xmltv 还没加载完时就执行了，
            // 那时 idByName 只会返回空，算出来的空值会被永久缓存进 Channel。
            // 改为渲染时懒查（见 epgIdOf）。
        return list + builtin
    }

    private fun applyBootstrap(b: Bootstrap) {
        // 记下服务端当前的频道指纹作为基线：之后心跳里发现不一样才重拉，
        // 避免每次心跳都白拉一次列表。
        if (b.channelsVersion.isNotBlank()) knownChannelsVersion = b.channelsVersion
        serverVersion = b.server.version
        lastListRefreshAt = System.currentTimeMillis()
        allChannels = withBuiltin(b.channels)
        // 源列按「每个源一行」显示：bootstrap 会下发 sources（id + 名称）。
        // 以前只分「自建源 / 内置源」两档，家里加到三个源之后没法单独看某一个。
        // 不清空：网络失败时缓存里已有的源名还能继续用
        b.sources.forEach { srcNames[it.id] = it.name }
        // 源名变了就要重刷源列。refreshSourceList 只挂在 refreshCategories 末尾，
        // 而 applyBootstrap 不走那条路——网络 bootstrap 回来后源列会一直停在
        // 缓存里那份（源 2、源 3 显示成兜底名）。
        refreshSourceList()
        favoriteIds.clear()
        favoriteIds.addAll(b.favorites)
        // 当前节目：列表行右边显示"正在播什么"，数据本来就在响应里
        nowMap.clear()
        b.now.forEach { nowMap[it.channelId] = it }

        // 节目单：服务端只下发 xmltv 地址，客户端自己下载解析（不占 D1 额度）。
        // 解析在后台线程跑，完成后拿当前频道刷一次 OSD/节目单列。
        if (b.epgUrl.isNotBlank()) {
            lastEpgUrl = b.epgUrl
            epgLoadedEpochDay = todayEpochDay()
            // ★ 推迟解析：xmltv 有 3.7 万条，解析期间 GC 每 2 秒一次、
            // 每次释放 17~25 万对象，会把刚开始的播放抖成幻灯片。
            // 解析是后台线程，但 GC 是全进程的——只能错开时间。
            // 8 秒后再拉，此时首帧早就出来了。
            // 有解析缓存时读盘只要几百毫秒，不必等 8 秒；
            // 没缓存要解析 3.7 万条 XML，解析期间的 GC 会把起播抖成幻灯片，
            // 所以错开到首帧之后再拉。
            val epgDelay = if (app.epg.hasParsedCache()) 1_500L else 8_000L
            main.postDelayed({
                app.epg.ensure(b.epgUrl) { ok ->
                    if (ok) main.post { current?.let { refreshEpg(it.id) } }
                }
            }, epgDelay)
        }
        groups = allChannels.map { it.group }.filter { it.isNotBlank() }.distinct()

        // C2：先从**全量**里定位"上次看的台"，再决定默认分组。
        //
        // 顺序不能反：先设 selGroup → applyGroupFilter() 重建 channels →
        // 再在 channels 里取 index。反过来先算 index 再改分组，index 会指到别的台上。
        //
        // 另外：从桌面正常启动时 pendingChannelId 是 0（只有通知/外部跳转才带），
        // 所以必须回落到 app.prefs.lastChannelId —— 这个坑以前踩过（永远播第一个台）。
        val wantId = if (pendingChannelId > 0) pendingChannelId else app.prefs.lastChannelId
        val hit = LastChannelResolver.resolve(
            allChannels, wantId, app.prefs.lastChannelTvgId, app.prefs.lastChannelName,
        )
        val want = hit?.channel
        if (want != null) {
            Log.i(TAG, "恢复上次频道：${want.name}（依据=${hit.via} id=${want.id}）")
        } else {
            Log.i(TAG, "上次频道找不到（id=$wantId tvg=${app.prefs.lastChannelTvgId} " +
                "name=${app.prefs.lastChannelName}），回落到第一个台")
        }

        // 恢复"上次所在分组"。存的是**分组名**，不是索引 —— 索引会随分组数量变化而错位
        // （C1 让收藏行常显之后，所有索引整体后移一位，老用户升级就会落到隔壁分组）。
        // 上次那个台还在就按它的分组；彻底不在了才退回 lastGroup。
        val wantGroup = want?.group?.takeIf { it.isNotBlank() } ?: app.prefs.lastGroup
        selGroup = if (wantGroup.isNotBlank() && groups.contains(wantGroup)) wantGroup else ""
        applyGroupFilter()
        // 分组名在上游被改掉时过滤结果可能为空：退回「全部」，否则界面会是一片空白。
        if (channels.isEmpty() && selGroup.isNotEmpty()) {
            Log.i(TAG, "分组 $selGroup 已不存在或为空，退回全部频道")
            selGroup = ""
            applyGroupFilter()
        }

        // 冷启动走缓存时，applyBootstrap 在 panelAdapter 创建之前执行，
        // 过滤后的 channels 还是空的 -> 下面的自动播放分支直接跳过，
        // 结果要等第二次（网络）bootstrap 才起播，白等好几秒。
        // 这里直接算一遍，不依赖任何视图。
        if (channels.isEmpty()) {
            channels = when {
                selGroup == "收藏" -> allChannels.filter { favoriteIds.contains(it.id) }
                selGroup.isNotEmpty() -> allChannels.filter { it.group == selGroup }
                else -> allChannels
            }
        }
        Log.i(TAG, "bootstrap 完成: 频道=${allChannels.size} 过滤后=${channels.size} 待播=$pendingChannelId 待自动播放=$autoPlayPending")
        if (autoPlayPending && channels.isNotEmpty()) {
            autoPlayPending = false
            // 想播的台可能不在当前分组里（比如上次在 A 组、这次恢复到了 B 组）：
            // 这时在 channels 里找不到就退到确定性排序的第一个台，而不是 channels[0] 的偶然顺序。
            val idx = channels.indexOfFirst { it.id == (want?.id ?: -1L) }
            val pos = if (idx >= 0) idx else 0
            index = pos
            Log.i(TAG, "开始自动播放: ${channels[pos].name}（想要=${want?.id ?: 0} 命中=${idx >= 0} playerReady=${::player.isInitialized}）")
            // 让用户一眼看到自己的台在哪：滚动到它 + 打上"正在播"标记
            if (channels.isNotEmpty()) panelList.scrollToPosition(pos)
            // 注意：这里可能发生在 panelAdapter 创建之前（有本地缓存的冷启动路径），
            // 所以必须判 initialized，否则直接 UninitializedPropertyAccessException。
            if (::panelAdapter.isInitialized) panelAdapter.setPlayingId(channels[pos].id)
            // ★ loadChannels() 在 onCreate 里先于 PlayerManager 创建执行，
            // 这时直接 playChannel 会因为播放器不存在而失效（日志都没有）。
            // 先挂起，等 Surface 就绪再播。
            if (::player.isInitialized) {
                switchReason = "启动续播上次的台"
                playChannel(channels[pos])
            } else pendingAutoPlayChannel = channels[pos]
        } else if (pendingRemoteChannelId > 0) {
            // 遥控指令在 bootstrap 完成前就到了：现在补执行。
            // 不补的话，用户开机瞬间按遥控换台会"按了没反应"。
            val want = pendingRemoteChannelId
            pendingRemoteChannelId = 0L
            Log.i(TAG, "bootstrap 后补执行遥控换台: $want")
            switchReason = "远控指令（bootstrap 后补执行）"
            switchToChannelById(want)
        }

        // 客户端解析模式（channels_mode=client）：
        // 服务端只下发源地址信封，频道表和播放地址由客户端自己拉、自己解析。
        // TV 端以前没实现（只有手机界面有），这里补上。
        // 只在**网络**那次 bootstrap 触发：缓存里没有 client_parse 字段（读出来是 0），
        // 否则冷启动会重复下载整份 m3u。
        if (b.clientParseFlag != 0) {
            app.prefs.clientParseSeen = true
            com.litv.tv.data.M3uClient.load(this, app.api, app.prefs.dlKey, app.epg) { parsed ->
                if (parsed != null && parsed.channels.isNotEmpty()) {
                    Log.i(TAG, "客户端解析完成：${parsed.channels.size} 个频道")
                    allChannels = parsed.channels
                    groups = allChannels.map { it.group }.filter { it.isNotBlank() }.distinct()
                    applyGroupFilter()
                    if (::panelAdapter.isInitialized) panelAdapter.notifyDataSetChanged()
                    // 自动播放往往在解析完成**之前**就发生了，那时只能用服务端
                    // /tv/play 的地址（构建时抓的域名，可能已被污染）。拿到本地
                    // 地址后重播一次，把地址切到客户端自己拉到的那个。
                    current?.let { cur ->
                        if (com.litv.tv.data.M3uClient.urlOf(cur.id) != null) {
                            Log.i(TAG, "解析完成，用本地地址重播 ${cur.name}")
                            playChannel(cur)
                        }
                    }
                }
            }
        }
    }

    /** 服务端是否处于「客户端解析」模式（频道表由本地 M3uClient 提供） */
    private fun clientParseEnabled(): Boolean =
        app.prefs.clientParseSeen || app.prefs.channelSource == "client"

    // ---------------------------------------------------------------- 源层

    /** 源列当前应显示的名字（用于适配器选中态）。 */
    private fun sourceLabel(src: Long): String = when {
        src == 0L -> "全部源"
        src == com.litv.tv.data.YspClient.SOURCE_ID -> "内置源"
        else -> srcNames[src] ?: "源 $src"
    }

    /**
     * 刷新源列：全部源 + 服务端的每个源 + 内置源。
     *
     * 以前只分「自建源 / 内置源」两档。家里加到三个源（自建 m3u、广东组播、
     * IPTV神器Pro）之后，想只看其中一个源根本点不到，只能在全量里翻。
     * 现在按 bootstrap 下发的 sources 逐个列，按台数降序，空源不列。
     */
    private fun refreshSourceList() {
        if (!::srcList.isInitialized) return
        val rows = ArrayList<GroupAdapter.Row>()
        rows.add(GroupAdapter.Row("全部源", allChannels.size))
        allChannels.filter { it.sourceId > 0 }
            .groupBy { it.sourceId }
            .entries
            .sortedByDescending { it.value.size }
            .forEach { (sid, list) ->
                rows.add(GroupAdapter.Row(srcNames[sid] ?: "源 $sid", list.size))
            }
        val yspCount = allChannels.count { it.sourceId == com.litv.tv.data.YspClient.SOURCE_ID }
        if (yspCount > 0) rows.add(GroupAdapter.Row("内置源", yspCount))
        srcAdapter.submit(rows, sourceLabel(selSource))
    }

    /** 点了源列某一行。 */
    private fun onPickSource(name: String?) {
        selSource = when {
            name == null || name == "全部源" -> 0L
            name == "内置源" -> com.litv.tv.data.YspClient.SOURCE_ID
            else -> srcNames.entries.firstOrNull { it.value == name }?.key ?: 0L
        }
        // 换源后原来的分组多半不存在了，不清掉会出现「这个分组里没有频道」的假空列表
        selGroup = ""
        refreshCategories()
        applyChannelFilter()
        index = 0
        if (::panelList.isInitialized) panelList.scrollToPosition(0)
    }

    /** 刷新左侧分类列表：全部 / 收藏 / 各分组，并带上数量。 */
    private fun refreshCategories() {
        if (!::grpList.isInitialized) return
        val rows = ArrayList<GroupAdapter.Row>()
        // 分组只在**当前源范围内**统计：
        // 选了「内置源」却还列出自建源的分组，点进去必然是空列表。
        val scope = when {
            selSource == 0L -> allChannels
            selSource == SRC_SELF -> allChannels.filter { it.sourceId >= 0 }
            else -> allChannels.filter { it.sourceId == selSource }
        }
        rows.add(GroupAdapter.Row("全部", scope.size))
        // C1：收藏行**始终显示**。
        // 以前是 if (favoriteIds.isNotEmpty()) 才加：全新设备上这一行根本不存在，
        // 用户既看不到「收藏」这个分类，也不知道有这个功能（反馈原话"没有收藏"）。
        rows.add(GroupAdapter.Row("收藏", scope.count { favoriteIds.contains(it.id) }))
        scope.map { it.group }
            .filter { it.isNotBlank() }
            .distinct()
            .forEach { g -> rows.add(GroupAdapter.Row(g, scope.count { it.group == g })) }
        grpAdapter.submit(rows, if (selGroup.isEmpty()) "全部" else selGroup)
        refreshSourceList()
    }

    private fun applyGroupFilter() {
        // 四列模式下，过滤交给 rebuildColumns() + applyChannelFilter()。
        //
        // 这里原来还有一段单列时代的分组逻辑，其中 `allChannels = channels`
        // 会把全量列表覆盖成过滤后的结果（越点越少），
        // 后面再用 groupLabelText() 把四列的标题盖回去。整段删掉。
        refreshCategories()
        if (::panelAdapter.isInitialized) {
            applyChannelFilter()
        }
    }

    /**
     * 收藏行是否在分组索引里占位。
     *
     * C1 之后它**恒为 true**（收藏行常显）。`groupLabelText()` 与 `switchGroup()`
     * 里的 `groupIdx - 2 / - 1` 偏移都依赖这个值，所以只能改这一处定义，
     * 不要在别处硬编码偏移量。
     */
    private val hasFavGroup: Boolean get() = true

    private fun groupLabelText(): String {
        val name = when {
            groupIdx <= 0 -> "全部"
            hasFavGroup && groupIdx == 1 -> "收藏"
            else -> {
                val gi = if (hasFavGroup) groupIdx - 2 else groupIdx - 1
                groups.getOrNull(gi) ?: "全部"
            }
        }
        return "分组：$name（${channels.size}）  ←→ 切换"
    }


    private fun switchGroup(delta: Int) {
        val total = groups.size + 1 + if (hasFavGroup) 1 else 0
        groupIdx = ((groupIdx + delta) % total + total) % total
        applyGroupFilter()
        if (channels.isNotEmpty()) {
            index = 0
            panelList.scrollToPosition(0)
        }
    }

    // ---------------------------------------------------------------- 播放

    /**
     * @param forceRebuild 强制重建播放器（跳过「缓存已起播就不要再 prepare」的短路）。
     *
     *   **失败重试必须传 true。** 起播时为了省一次网络往返，会先用本地缓存的地址
     *   直接 prepare（PlayCacheStore 一小时有效）；拿到新地址后为了不打断刚出的
     *   画面，会用 `if (!cacheUsable)` 跳过第二次 prepare。
     *
     *   但重试走的正是同一条路径：缓存还在 → cacheUsable 为 true → 那次
     *   player.play() 被跳过 → **重试等于什么都没做**，画面就一直卡着。
     *   换台反而能恢复，因为换了 channel id、缓存 miss、真的重建了播放器。
     *
     *   这类源的播放会话是**短时效**的（面板地址长期有效，但它 302 出去的上游
     *   m3u8 带时间戳），卡住就是上游会话过期；只有重新 prepare（重走一次 302
     *   换取新会话）才能恢复。
     */
    /**
     * 等外部网络恢复再重试取地址。
     *
     * 用 [com.litv.tv.data.NetState] 的**持续监听**：网络一旦变成"已验证可上网"
     * 就立刻重试，不靠定时轮询去猜。重试本身仍是 5 次 × 5 秒。
     * 用户中途换台就放弃这条等待，不复活旧台。
     */
    private fun waitNetworkThenRetry(ch: Channel, streamId: Long, forceRebuild: Boolean) {
        if (addrListener != null) return
        switchTip.text = "网络未就绪，等待恢复…"
        switchTip.visibility = View.VISIBLE

        val listener: (Boolean) -> Unit = { ok ->
            main.post {
                if (isFinishing || current?.id != ch.id) {
                    com.litv.tv.data.NetState.removeListener(addrListener!!)
                    addrListener = null
                    return@post
                }
                if (!ok) return@post
                com.litv.tv.data.NetState.removeListener(addrListener!!)
                addrListener = null
                if (addrRetry >= ADDR_RETRY_MAX) {
                    switchTip.text = "无法连接服务器（已重试 ${ADDR_RETRY_MAX} 次）"
                    switchTip.visibility = View.VISIBLE
                    return@post
                }
                addrRetry++
                Log.i(TAG, "网络已恢复，重试取地址第 $addrRetry/${ADDR_RETRY_MAX} 次")
                switchTip.text = "正在重新连接…（第 $addrRetry/${ADDR_RETRY_MAX} 次）"
                switchTip.visibility = View.VISIBLE
                // 重试之间隔 5 秒，避免服务端还没准备好就被连打
                main.postDelayed({
                    if (!isFinishing && current?.id == ch.id) playChannel(ch, streamId, forceRebuild)
                }, ADDR_RETRY_INTERVAL_MS)
            }
        }
        addrListener = listener
        com.litv.tv.data.NetState.addListener(listener)
    }

    private fun playChannel(
        ch: Channel,
        streamId: Long = 0,
        forceRebuild: Boolean = false,
        isFallback: Boolean = false,
    ) {
        // 用户主动换台（含切回同一个内置源）就清掉「已降级」记录，
        // 否则切回内置源再卡住时不会重新降级。
        if (!isFallback) fallbackDoneFor = 0L
        // 用户主动换台就退出回看态：直播流没有时间轴，
        // 控制条留在这里会让「快进」按到一个不可 seek 的内容上。
        if (!isFallback) clearReplay()
        // 儿童锁：锁住了就只能看这一台。重连、换线路、回看重开也会走这里，
        // 所以判据是「目标台不是锁定的台」，不是「这次不是用户操作」。
        // 例外：同一个台的另一条源（央视频 403 后自动降级到 cctv1-MCP 那种）
        // 名字相同、属于兜底重建，放行；否则一降级就黑屏，比不锁还糟。
        if (lockedOutOf(ch, isFallback)) {
            val locked = allChannels.firstOrNull { it.id == app.prefs.lockChannelId }
            val line = "儿童锁：忽略起播「${ch.name}」(${ch.id})，锁定在 ${app.prefs.lockChannelId}"
            Log.i(TAG, line)
            com.litv.tv.data.PlayLog.w(TAG, line)
            if (current == null && locked != null) {
                // 冷启动自动续播到别的台时直接改播锁定台，别留一个黑屏
                playChannel(locked, isFallback = true)
            } else if (!isFallback) {
                toastTip(KioskLock.hint(app.prefs.lockChannelName))
            }
            return
        }
        // 取走本次的转场方向并立刻清零：只有 switchBy 会写它，
        // 其余入口（点列表/数字键/恢复/重试）拿到的都是 0 = 只淡出。
        slideDir = pendingSlideDir
        pendingSlideDir = 0f
        // 记下换台前的台：只有 id 变了才算「换台」，重连/重试/换线路都不算。
        val prevChannel = current
        Log.i(TAG, "playChannel: ${ch.name} streamId=$streamId rebuild=$forceRebuild slide=$slideDir direct=${app.prefs.directMode}")
        // ★ 2026-11-22：落盘"这次播的是哪个台、哪个源"。
        //   没有这一条，事后看 play.log 根本分不清测的是内置源还是自建源 ——
        //   昨天就是靠数 HlsProxy 行数才看出来，差点又拿自建源的数据当内置源的结论。
        run {
            val srcKind = if (com.litv.tv.data.YspClient.isYspChannel(ch.id)) "内置" else "自建"
            com.litv.tv.data.PlayLog.w(TAG, "起播「${ch.name}」id=${ch.id} 源=$srcKind")
        }
        // 只有「换到另一个台」才记这一行：重连、重试、换线路都会重进 playChannel，
        // 但它们不是换台，混进来反而看不清。原因由各入口在调用前写入 switchReason。
        if (prevChannel?.id != ch.id) {
            val line = "换台：${prevChannel?.name ?: "（无）"} → ${ch.name}（原因：$switchReason）"
            Log.i(TAG, line)
            com.litv.tv.data.PlayLog.w(TAG, line)
            switchReason = "未标注"
        }
        setSplashStage("正在起播…")
        // 立刻停掉上一次的起播计时器：下面要等签名地址（0.8~1.4 秒），
        // 这段时间上一次的"4 秒无数据"看门狗会把还没开始的新台判死。
        if (::player.isInitialized) player.cancelPendingStart()
        main.removeCallbacks(prefetchRunnable)
        // 先把当前画面冻住：换台期间显示上一帧，不黑屏
        freezeFrame()
        // 取一个换台代际号。下面的回调只有在它仍然是"最后一次换台"时才允许生效。
        val seq = playGate.begin()
        current = ch        // 换到别的台就重置"已试线路"记录
        if (triedForChannel != ch.id) {
            triedStreams.clear()
            triedForChannel = ch.id
            relayRetried = false
            forceRelayOnce = false
            // 换台 = 重新给两次静默重试的机会（不同台/不同线路的失败互不牵连）
            directRetryLeft = DIRECT_RETRY_MAX
            playFailedPending = false
            // 换了台就重新给满取地址的重试额度（同一个台的重试不清零）
            addrRetry = 0
        }
        triedStreams += streamId
        currentStreamId = streamId
        app.prefs.lastChannelId = ch.id
        // C2：id 会随上游重建失效，把 tvg_id/名字一起存下来当兜底锚点
        app.prefs.lastChannelTvgId = ch.tvgId
        app.prefs.lastChannelName = ch.name
        // 分组按**名字**存（存索引会在分组增减后整体错位）
        app.prefs.lastGroup = ch.group
        // 起播计时：从按下换台到出第一帧，这是用户唯一能感知的"快不快"
        startAt = System.currentTimeMillis()
        // QoE：换台即重置本台观看窗口，stop 尚未上报
        watchStartAt = 0L
        reportedStop = false
        if (::panelAdapter.isInitialized) panelAdapter.setPlayingId(ch.id)

        // 换台转场：幕布从切换方向扫进来，新画面出来后由 endCurtain 擦走。
        //
        // 不再尝试抓旧画面：这台电视的视频走独立硬件层，
        // screencap / MediaProjection / PixelCopy 全都取不到帧（实测过），
        // 抓一次要白等 100ms 超时，反而拖慢换台，还会让幕布晚 100ms 才出现。
        startCurtain()

        // 加载圈只在「确实等太久」时出现，不是一换台就转。
        //
        // 用户反馈过两次「还是有加载中的圈圈」。根因是这里原来 300ms 就转 ——
        // 正常换台 1 秒内就出画面，圈还没来得及消失就先闪了一下，
        // 观感比"黑一下"更糟。
        // 现在改成 3 秒：绝大多数换台根本看不到圈，只有真的卡住才提示。
        main.removeCallbacks(showLoadingRunnable)
        main.postDelayed(showLoadingRunnable, LOADING_DELAY_MS)
        // 换台不再弹「正在切换…」：画面已经是冻结的上一帧，OSD 也换成了新台信息，
        // 再挂一行字是第三套提示。这行现在只留给错误/提醒类文案。
        if (switchTip.text?.startsWith("亮度") != true) switchTip.visibility = View.GONE
        osdName.text = osdNameText(ch)

        // 走直连还是中转。
        //
        // 只有两种情况强制中转：设置里选了 relay，或用户刚点了「用 NAS 中转试试」。
        // 以前还有第三个条件 `ch.id !in directBrokenChannels` —— 那等于"直连失败过的台
        // 以后一律走中转"，正好是用户要求取消的自动行为。现在那个集合只用来改进提示文案。
        val wantDirect = app.prefs.directMode != "relay" && !forceRelayOnce
        player.directMode = wantDirect

        // ---- 先用缓存地址起播，把 /tv/play 的往返从关键路径上摘掉 ----
        // 低端盒子上这一趟网络往返能占到起播时间的三分之一。
        // 只在「自动选线路 + 不是中转重试」时用，避免干扰已有的线路回退逻辑。
        val nowSec = System.currentTimeMillis() / 1000
        val cached = if (streamId == 0L && !forceRelayOnce) {
            PlayCacheStore.get(
                app.prefs, ch.id,
                PlayCacheStore.identity(app.prefs, streamId, if (forceRelayOnce) "relay" else "auto"),
                nowSec,
            )
        } else null
        val cacheUsable = cached != null && !forceRebuild
        if (cacheUsable) {
            Log.i(TAG, "缓存起播 ${ch.name}，签名还剩 ${cached!!.expires - nowSec}s")
            session.play(PlaySource.Cached(ch.id, app.api.absolute(cached.url), cached.headers, app.prefs.engine))
        }

        // 内置源（央视频）：地址由客户端现算（cKey 签名 + bkliveinfo 换流），
        // 既没有本地缓存地址、也没有 /tv/play 可用，所以必须在这里单独分支。
        //
        // 取流是一整轮 DNS + TLS + HTTP，必须放后台线程：主线程上做会直接把
        // 换台卡住（用户看到的是「按了没反应」）。
        if (com.litv.tv.data.YspClient.isYspChannel(ch.id)) {
            val yspCh = com.litv.tv.data.YspClient.channelOf(ch.id)
            if (yspCh == null) {
                hideLoading()
                switchTip.text = "内置源频道信息缺失，请重启 App"
                switchTip.visibility = View.VISIBLE
                return
            }
            companionIo.execute {
                // 不走直连：该 CDN 对播放器发的请求一律 403（Exo/VLC 都试过），
                // 但 App 自己的 HttpURLConnection 能拉（m3u8 200、分片 2135KB 实测）。
                // 所以把播放地址指向本地代理，真实请求由代理代发。
                val proxyUrl = runCatching { com.litv.tv.data.LocalHlsProxy.urlFor(ch.id) }
                    .getOrNull()
                // 代理起不来就退回直连，至少不会比现在更差
                val line = proxyUrl ?: runCatching { com.litv.tv.data.YspClient.firstLine(yspCh) }
                    .getOrElse { e ->
                        Log.w(TAG, "YSP 取流失败: ${e.message}")
                        null
                    }
                runOnUiThread {
                    if (!playGate.isCurrent(seq)) return@runOnUiThread
                    if (line == null) {
                        hideLoading()
                        switchTip.text = "央视频取流失败（网络或 IP 限制），可换其他源"
                        switchTip.visibility = View.VISIBLE
                    } else {
                        Log.i(TAG, "内置源起播 ${ch.name}（" + (if (proxyUrl != null) "本地代理" else "直连") + "）")
                        // 走本地代理时不置 directMode：那条标志的语义是「播放器直接连源站」，
                        // 一旦为 true，停滞两次就会判「直连失败」并跳过其余内核，
                        // 而代理链路偶发取流失败会被误判成源站连不上。
                        player.directMode = proxyUrl == null
                        // 央视频按 URL 签名校验：不能加 _t 缓存参数，否则 CDN 直接 403
                        session.play(PlaySource.Builtin(ch.id, line, mapOf("User-Agent" to "qqlive"), app.prefs.engine))
                        // ★ 内置源不走 app.api.play 的 onOk 回调，而 refreshEpg 只挂在那条路上 ——
                        //   漏了这一句，换台后节目单会一直留着上一个台的（真机反馈「每个节目单内容都一样」）。
                        //   先清空再重取，避免重取完成前旧数据继续显示；OSD 也一并刷。
                        programs = emptyList()
                        epgProgramsChannelId = ch.id
                        refreshEpg(ch.id)
                        renderInfoBar()
                    }
                }
            }
            return
        }

        // 客户端解析模式：地址就在本地（M3uClient 解析出来的），直接播，
        // 省掉 /tv/play 的往返；没有本地地址时回落到服务端取址。
        val localUrl = if (clientParseEnabled()) com.litv.tv.data.M3uClient.urlOf(ch.id) else null
        if (localUrl != null && streamId == 0L && !forceRelayOnce) {
            Log.i(TAG, "客户端直连起播 ${ch.name}（本地解析）")
            player.directMode = true
            session.play(PlaySource.Local(ch.id, localUrl, com.litv.tv.data.M3uClient.headersOf(ch.id), app.prefs.engine))
        } else app.api.play(ch.id, streamId,
            direct = wantDirect,
            onOk = { info ->
                // 过期回调整段丢弃：连按换台时旧响应可能晚到，
                // 让它继续往下走就会把播放器切回旧台（"台名 C、画面 A"）。
                if (!playGate.isCurrent(seq)) {
                    Log.i(TAG, "换台回调已过期(#$seq)，忽略：${ch.name}")
                    return@play
                }
                // R09：用服务端下发的整份线路头（已清洗），不再只带 UA。
                // 要求 Referer / Origin 校验的源，只带 UA 会直接 403。
                // 默认 UA 必须和手机端完全一致（LITV/1.0 (Android)）。
                // 之前电视端多带了个 " TV" 后缀，很多 IPTV 服务商做 UA 白名单，
                // 结果同一份源手机能播、电视被挡——排查了很久才发现是这个。
                val headers = info.playHeaders(LitvUA.ANDROID)
                val abs = app.api.absolute(info.url)

                // 时钟偏移检查：签名地址的过期时间是服务端按**自己的时钟**算的。
                // 如果设备时间比服务器快，地址拿到手就已经过期，服务端会 403，
                // 三个内核全部起不来——表现就是"所有播放内核都无法播放"。
                // 这种情况换内核、换线路都没用，必须校准时间。
                val nowSec = System.currentTimeMillis() / 1000
                if (info.expires in 1 until nowSec) {
                    val skewMin = (nowSec - info.expires) / 60
                    hideLoading()
                    switchTip.text = "设备时间比服务器快约 ${skewMin} 分钟，播放地址已过期，请校准时间"
                    switchTip.visibility = View.VISIBLE
                    toastTip("请在系统设置里开启自动校准时间")
                    return@play
                }
                currentPlayMode = info.mode
                // QoE 的 path 是**封装类型**（ts/hls/remux），和 direct/relay 是两个正交维度，
                // 不能拿 currentPlayMode 冒充（那是链路，不是封装）。
                currentPlayKind = info.kind
                // 刷新缓存，供下次起播/换台直接命中
                PlayCacheStore.put(app.prefs, PlayCache(
                    // 必须和上面 get 用**同一个表达式**：identity 是请求侧身份（想要直连还是中转），
                    // 不是服务端最后返回的 mode。两边不一致的话缓存永远命不中。
                    identity = PlayCacheStore.identity(app.prefs, streamId, if (forceRelayOnce) "relay" else "auto"),
                    channelId = ch.id,
                    url = abs,
                    headers = headers,
                    mode = info.mode,
                    ua = info.ua,
                    expires = info.expires,
                ))
                // 播放 URL 可能含签名、设备标识或上游凭据，Release 日志不得记录。
                Log.i(TAG, "play 返回: mode=${info.mode} kind=${info.kind} 请求头=${headers.keys}")
                // 缓存已经起播过就不要再来一次：重复 prepare 会打断刚出的画面
                // （表现为"换台先亮一下又黑一下"）。手机首页早就这么做了
                // （PhoneHomeActivity 的 if (!cacheUsable)），电视端漏了。
                //
                // 但 forceRebuild（失败重试）时必须走到这里：否则缓存命中 →
                // 上面那次 prepare 被跳过 → 这里也被跳过 → 重试什么也没做。
                if (!cacheUsable || forceRebuild) {
                    session.play(PlaySource.Remote(ch.id, abs, headers, app.prefs.engine))
                }
                refreshEpg(ch.id)
                // 底部信息条：线路 x/y 与延迟
                refreshLineInfo(ch.id, info.streamId)
                renderInfoBar()
                // 心跳不在这里发：它挂在会话状态上（见 session.listener 里进 Playing 那段）。
                // 挂在这里等于只有走 `/tv/play` 的路径才有心跳，缓存/内置源/本地解析全漏。
            },
            onErr = { msg ->
                // 过期请求的失败提示同样要丢：它会把新台的信息盖成旧台的错误。
                if (!playGate.isCurrent(seq)) return@play
                // 唤醒/切网瞬间取不到地址是常态：先等**外部网络恢复**再重试，
                // 别拿无效的重试把额度耗光（那样只会黑屏 + 一句「无法播放」）。
                Log.w(TAG, "取播放地址失败（$msg），进入等待网络恢复")
                hideLoading()
                waitNetworkThenRetry(ch, streamId, forceRebuild)
            })
    }

    private fun switchBy(delta: Int) {
        if (channels.isEmpty()) return
        val n = channels.size
        val step = if (app.prefs.reverseChannelKeys) -delta else delta
        // 换台方向决定转场方向：切下一个台时旧画面向上滑走，上一个则向下。
        // 用 step 而不是 delta —— 用户开了「反转频道键」时 step 才是实际方向。
        pendingSlideDir = if (step > 0) 1f else -1f
        index = ((index + step) % n + n) % n
        // 合并连按。
        //
        // /tv/play 是瓶颈：实测连按 5 次换台，最后一个台等了 14 秒才拿到签名地址
        // （5 个并发请求打到边缘服务端，排队）。所以这里不在按键瞬间发请求，
        // 而是 250ms 内只保留最后一次目标 —— 连按 5 次只发 1 个请求。
        // 单次按下的代价是多等 250ms，但有了相邻台预取，总耗时仍远低于改之前。
        pendingSwitchTarget = channels[index]
        main.removeCallbacks(switchDebounceRunnable)
        main.postDelayed(switchDebounceRunnable, 150)
        // ⚠ 这里**不能** showOsd()。
        // showOsd 渲染的是 channels[index]，而 index 已经指向了"还没播的"目标台。
        // 连按时 OSD 一直在变、画面却停在旧台，看起来就是卡死。
        // 真正的切换和 OSD 都放到 switchDebounceRunnable 里，等真的开始了再显示。
    }

    /**
     * 这一次换台是「谁」引起的：遥控上下键 / 遥控频道键 / 触屏上下滑 / 数字键 /
     * 频道面板点击 / 远控指令。只在 playChannel 里真正换了台时落盘一行，
     * 落完立刻复位成「未标注」。
     *
     * 为什么需要：2026-11-26 用户问「电视为什么自己换台了」，
     * 当时的 play.log 只有 `起播「cctv2-MCP」`，看不出是遥控、触屏还是程序自己换的，
     * 谁也说不清。有这一行就能一口咬定来源。
     */
    private var switchReason = "未标注"

    /** 连按换台的合并：150ms 内只对最后一个目标发起播放。 */
    private var pendingSwitchTarget: Channel? = null
    private val switchDebounceRunnable = Runnable {
        val target = pendingSwitchTarget ?: return@Runnable
        pendingSwitchTarget = null
        playChannel(target)
        showOsd()
    }

    private fun jumpByNumber() {
        val text = numberBuffer.toString()
        numberBuffer.setLength(0)
        numberTip.visibility = View.GONE
        if (text.isBlank()) return
        val want = text.toIntOrNull() ?: return

        // 先按频道号找，再退化为列表序号
        var i = channels.indexOfFirst { it.number == want }
        if (i < 0) i = want - 1
        if (i in channels.indices) {
            index = i
            switchReason = "数字键直跳"
            playChannel(channels[i])
            showOsd()
        }
    }

    // ---------------------------------------------------------------- EPG


    /**
     * 多天节目单：先取今天，再补明天/后天。
     *
     * 服务端 `day` 参数按天分页，某一天返回空就说明源里没有更远的数据，直接停。
     * 这样源只有今天时不会白发请求，有多天时也能一次补全。
     */
    private fun loadEpgMultiDay(channelId: Long, day: Int, acc: MutableList<EpgProgram>) {
        // 命中缓存：直接刷，不发请求
        val today = todayEpochDay()
        if (day == 0) {
            if (serverEpgCacheDay != today) { serverEpgCache.clear(); serverEpgCacheDay = today }
            serverEpgCache[channelId]?.let { cached ->
                if (cached.isNotEmpty()) { applyEpgList(cached, channelId); return }
            }
        }
        if (day > 1) { applyEpgList(acc, channelId); return }   // 只补今天+明天，源里通常没有第三天
        app.api.epg(channelId, day, onOk = { list ->
            if (list.isEmpty()) {
                applyEpgList(acc, channelId)
            } else {
                acc.addAll(list)
                loadEpgMultiDay(channelId, day + 1, acc)
            }
        }, onErr = { applyEpgList(acc, channelId) })
    }

    /** 合并去重后刷到界面。 */
    private fun applyEpgList(list: List<EpgProgram>, channelId: Long) {
        // ★ 缓存键必须用"被请求的那个台"，不能用 current（正在播的台）——
        // 否则 A 台的节目单会被存到 B 台名下，之后查 B 台拿到的就是 A 的数据。
        if (list.isEmpty()) {
            // ★ 判据必须是「这个台是不是**现在正在播**的台」，不能拿 epgProgramsChannelId 比。
            //   换台时 epgProgramsChannelId 还停在上一个台，于是「新台没有节目单」这条分支
            //   永远不成立 → 上一个台的节目继续挂在界面上（真机反馈「每个节目单内容都一样」）。
            if (current?.id == channelId) {
                programs = emptyList()
                epgProgramsChannelId = channelId
                renderOsdNow()
                if (panelVisible || epgVisible) refreshEpgColumn()
            }
            return
        }
        // 同理：异步结果回来时可能已经换台了，不是当前台就直接丢掉，
        // 否则 A 台的节目单会覆盖到 B 台上。
        if (current?.id != channelId) return
        programs = list.distinctBy { it.startAt }.sortedBy { it.startAt }
        epgProgramsChannelId = channelId
        if (channelId > 0) serverEpgCache[channelId] = programs.toMutableList()
        renderOsdNow()
        if (panelVisible || epgVisible) refreshEpgColumn()
        main.post { renderInfoBar() }
    }

    private fun refreshEpg(channelId: Long) {
        epgProgramsChannelId = channelId
        // 优先用**本地解析的 xmltv**（服务端只下发地址，不存节目数据）。
        // 本地还没就绪时才回落到服务端接口——那条路在旧的灌库模式下仍然有效，
        // 也覆盖「客户端刚装上、xmltv 还没下完」的那几秒。
        val curCh = allChannels.firstOrNull { it.id == channelId }
            ?: current?.takeIf { it.id == channelId }
        val epgId = curCh?.let { epgIdOf(it) } ?: ""

        val local = app.epg.programsFor(epgId)
        if (local != null && local.isNotEmpty()) {
            programs = local.map {
                com.litv.tv.data.EpgProgram(
                    startAt = it.start,
                    endAt = it.end,
                    title = it.title,
                    description = it.description,
                    category = it.category,
                )
            }
            renderOsdNow()
            if (panelVisible) refreshEpgColumn()
            main.post { renderInfoBar() }

            // ★ 有本地数据就直接用，**不再按天回源**。
            // 之前每次换台都发 1~3 个请求 + Gson 解析，纯属浪费：
            // 节目单是启动时一次性下载的 xml/gz，换台只是换一个 channel 的切片。
            return
        }

        loadEpgMultiDay(channelId, 0, mutableListOf())
    }


    /**
     * OSD 角标：只放**真的能拿到**的信息。
     *
     * 机顶盒 OSD 上那排 [FHD][立体声][IPV4] 需要播放器上报分辨率/声道数/连接协议，
     * 目前 PlayerManager 只暴露了引擎标签和线路数，所以只画这两个——
     * 编造一个 "FHD" 出来比不画更糟。
     */
    private fun renderOsdBadges() {
        if (!::osdBadges.isInitialized) return
        osdBadges.removeAllViews()

        val st = runCatching { player.stats() }.getOrNull()
        val items = mutableListOf<String>()

        // 分辨率：ExoPlayer / VLC / mpv 都能给到宽高，按实际值分档
        val h = st?.height ?: 0
        if (h > 0) {
            items.add(
                when {
                    h >= 1080 -> "FHD"
                    h >= 720 -> "HD"
                    else -> "SD"
                }
            )
        }
        // 音频编码：拿不到声道数，就报编码格式，不硬写"立体声"
        st?.audioCodec?.takeIf { it.isNotBlank() }?.let { items.add(friendlyAudio(it)) }
        // 引擎：libVLC 这种英文标签换成人话
        player.engineLabel().takeIf { it.isNotBlank() }?.let { label ->
            items.add(label.replace("libVLC", "VLC 兜底").replace("libmpv", "mpv"))
        }
        if (streamTotal > 0) items.add("线路 $streamIndex/$streamTotal")

        val padH = (8 * resources.displayMetrics.density).toInt()
        val padV = (3 * resources.displayMetrics.density).toInt()
        items.forEachIndexed { i, text ->
            val tv = TextView(this).apply {
                this.text = text
                textSize = 13f
                setPadding(padH, padV, padH, padV)
                setTextColor(getColor(R.color.text_primary))
                background = getDrawable(R.drawable.bg_osd_chip)
            }
            val lp = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            if (i > 0) lp.marginStart = padH
            osdBadges.addView(tv, lp)
        }

        // 码率：MB/s，和机顶盒 OSD 一个口径
        if (::osdRate.isInitialized) {
            val kbps = st?.bitrateKbps ?: 0
            osdRate.text = if (kbps > 0) String.format("%.2fMB/s", kbps / 8.0 / 1000.0) else ""
        }
    }

    /** 音频编码换成人话：机顶盒 OSD 上写的是"立体声/AAC"，不是 MP4A.40.2 这种。 */
    private fun friendlyAudio(codec: String): String = when {
        codec.startsWith("mp4a", ignoreCase = true) -> "AAC"
        // VLC 给的是长描述（如 "MPEG AAC Audio"），Exo 给的是 mime（audio/mp4a-latm）。
        // 不认长描述的话会原样大写显示成 "MPEG AAC AUDIO"。
        codec.contains("aac", ignoreCase = true) -> "AAC"
        codec.contains("ac-3", ignoreCase = true) || codec.contains("ac3", ignoreCase = true) -> "AC3"
        codec.contains("e-ac-3", ignoreCase = true) || codec.contains("eac3", ignoreCase = true) -> "E-AC3"
        codec.contains("ac-4", ignoreCase = true) || codec.contains("ac4", ignoreCase = true) -> "AC4"
        codec.equals("ac-3", true) -> "AC3"
        codec.equals("ec-3", true) -> "E-AC3"
        codec.equals("ac-4", true) -> "AC4"
        codec.contains("opus", true) -> "Opus"
        codec.contains("av3a", true) -> "AV3A"
        else -> codec.uppercase()
    }

    private fun renderOsdNow() {
        val now = System.currentTimeMillis() / 1000
        val cur = programs.firstOrNull { it.startAt <= now && it.endAt > now }
        val next = programs.firstOrNull { it.startAt > now }
        if (cur != null) {
            // 带结束时间：只给开始时间的话，"现在播到哪儿了"还得自己算
            osdNow.text = "${fmt(cur.startAt)}-${fmt(cur.endAt)}  ${cur.title}"
            val span = (cur.endAt - cur.startAt).coerceAtLeast(1)
            val pct = (((now - cur.startAt).toFloat() / span) * 100).toInt().coerceIn(0, 100)
            osdProgress.progress = pct
            osdProgress.visibility = View.VISIBLE
        } else {
            // 区分两种"没有节目"：xmltv 还没下载解析完 vs 这个台确实没数据。
            // 之前一律写"暂无节目单"，而实测 xmltv 在模拟器上要 25 秒才就绪，
            // 这段时间用户看到的是误导性的"暂无节目单"。
            osdNow.text = if (app.epg.ready) getString(R.string.no_epg) else "节目单加载中…"
            osdProgress.visibility = View.GONE
        }
        osdNext.text = next?.let { "${fmt(it.startAt)}-${fmt(it.endAt)}  ${it.title}" } ?: ""
        renderOsdBadges()

        // 台号必须和频道面板里显示的**同一个号**。
        //
        // 面板用的是 ch.number（真实频道号），这里原来用的是"当前过滤列表里的序号"，
        // 于是同一个台：面板显示 36，OSD 显示 034 —— 两个号对不上。
        // 现在同样优先 ch.number，没有编号时才退回序号；仍补成三位（036 这种）。
        val c = current
        val no = when {
            c == null -> 0
            c.number > 0 -> c.number
            else -> channels.indexOfFirst { it.id == c.id } + 1
        }
        osdNo.text = if (no > 0) no.toString() else ""
    }

    /**
     * 刷新底部信息条：台标 / 台号+名称 / 正在播 / 下一档 / 线路 / 进度 / 时间。
     *
     * 参考 DIYP 与群晖电视：两个实现都在底部放这样一条信息卡，
     * 好处是不用呼出 OSD 就能看到「这个台在播什么、还有几条线路」。
     */
    private fun renderInfoBar() {
        val ch = current ?: return
        val now = System.currentTimeMillis() / 1000

        infoName.text = if (ch.number > 0) "${ch.number}  ${ch.name}" else ch.name
        // 复用频道列表那套台标加载（内存 LRU + 降采样），不额外引图片库
        infoLogo.setImageDrawable(null)
        if (ch.logo.isNotBlank() && ::panelAdapter.isInitialized) {
            panelAdapter.loadLogoFor(infoLogo, ch.logo)
        }
        // OSD 左侧台标卡：之前漏了这一步，卡片一直是空的
        if (::osdLogo.isInitialized) {
            osdLogo.setImageDrawable(null)
            if (ch.logo.isNotBlank() && ::panelAdapter.isInitialized) {
                panelAdapter.loadLogoFor(osdLogo, ch.logo)
            }
        }

        val cur = programs.firstOrNull { it.startAt <= now && it.endAt > now }
        val next = programs.firstOrNull { it.startAt > now }
        if (cur != null) {
            infoNow.text = "正在播放：" + cur.title
            val span = (cur.endAt - cur.startAt).coerceAtLeast(1)
            val pct = (((now - cur.startAt).toFloat() / span) * 100).toInt().coerceIn(0, 100)
            infoProgress.progress = pct
            infoProgress.visibility = View.VISIBLE
        } else {
            infoNow.text = "正在播放：" + getString(R.string.no_epg)
            infoProgress.visibility = View.GONE
        }
        infoNext.text = if (next != null) "下一节目：" + next.title else ""

        // 线路 x/y · 延迟
        infoLine.text = if (streamTotal > 0) {
            val base = "线路 " + streamIndex + "/" + streamTotal
            if (streamLatency > 0) base + "  ·  " + streamLatency + "ms" else base
        } else ""

        // 时间 + 星期
        val cal = java.util.Calendar.getInstance()
        val days = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
        infoTime.text = String.format("%02d:%02d %s",
            cal.get(java.util.Calendar.HOUR_OF_DAY),
            cal.get(java.util.Calendar.MINUTE),
            days[cal.get(java.util.Calendar.DAY_OF_WEEK) - 1])
    }

    /** 拉一次线路列表，算出「第几条 / 共几条 / 延迟」。 */
    private fun refreshLineInfo(channelId: Long, usedStreamId: Long) {
        app.api.streams(channelId,
            onOk = { list ->
                main.post {
                    streamTotal = list.size
                    val idx = list.indexOfFirst { it.id == usedStreamId }
                    streamIndex = if (idx >= 0) idx + 1 else if (list.isNotEmpty()) 1 else 0
                    streamLatency = list.getOrNull((streamIndex - 1).coerceAtLeast(0))?.latencyMs ?: 0
                    renderInfoBar()
                }
            },
            onErr = {
                main.post {
                    streamTotal = 0; streamIndex = 0; streamLatency = 0
                    renderInfoBar()
                }
            })
    }

    private fun fmt(ts: Long): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ts * 1000))

    // ---------------------------------------------------------------- OSD / 面板

    // ---------------------------------------------------------------- 换台过渡
    //
    // 换台时的观感问题：
    //   - 加载圈瞬间出现、瞬间消失，很突兀
    //   - 换台本来就快的时候，圈只闪一下，反而显得卡
    //
    // 做法：
    //   1. 加载圈延迟 220ms 才淡入——快换台根本不会出现
    //   2. 淡入淡出各 150~180ms，不是硬切
    //   3. 旧画面快照一直盖着，等第一帧真的画出来再淡出

    private val showLoadingRunnable = Runnable {
        if (!::loading.isInitialized) return@Runnable
        // 开屏层自己就写着"正在起播…"，再叠一个转圈就是两套加载提示，
        // 观感像"转完又转"。开屏层在场时不再显示小转圈。
        if (splashOverlay?.visibility == View.VISIBLE) return@Runnable
        // 首帧还没出现过 = 这是冷启动的第一次起播。开屏层就是这一阶段的加载提示，
        // 再叠一个小转圈就成了"开屏撤掉 -> 又转圈 -> 才出画面"。
        if (!hasRenderedFrame) return@Runnable

        if (loading.visibility == View.VISIBLE) return@Runnable
        loading.alpha = 0f
        loading.visibility = View.VISIBLE
        loading.animate().alpha(1f).setDuration(180).start()
        loadingText?.apply {
            text = "正在起播…"
            alpha = 0f
            visibility = View.VISIBLE
            animate().alpha(1f).setDuration(180).start()
        }
        // 起播总预算 29 秒。这么长时间只转圈不说话，用户会以为死机了。
        // 8 秒还没起来就换成明确的"慢"提示。
        main.removeCallbacks(loadingSlowRunnable)
        main.postDelayed(loadingSlowRunnable, 8_000)
    }

    /** 转圈超过 8 秒时换文案，让人知道还在等而不是卡死。 */
    private val loadingSlowRunnable = Runnable {
        if (!::loading.isInitialized || loading.visibility != View.VISIBLE) return@Runnable
        loadingText?.text = "起播较慢，正在重试…（按返回可取消）"
    }

    /** 起播成功/失败时调用：把加载圈淡出，而不是直接 GONE。 */

    /**
     * 冷启动开屏层：首帧到达或确定失败后淡出。
     *
     * 文案要跟着阶段走——只放一个转圈，用户不知道在等什么，
     * 超过十几秒就会以为卡死。见 setSplashStage。
     */

    // ------------------------------------------------------------ 二级设置项
    //
    // 这些原来是直接挂在一级菜单上的，现在由「画面 / 播放」二级菜单调起。
    // 比例和解码不再「按一下循环到下一个值」——改完不知道变成了什么。


    // ------------------------------------------------------------ 二级面板

    /**
     * 从一级菜单左侧展开选项面板。
     *
     * 对齐参考实现的做法：二级不弹居中 Dialog，而是贴在菜单左边展开，
     * 画面不被盖住，改完立刻能看到效果。选中即生效并收起。
     */
    /** 二级面板的内容定义。 */
    private data class SubSpec(
        val title: String,
        val labels: List<String>,
        /** 实时算当前值：写成固定 Int 的话，改完之后再打开还是旧的。 */
        val selected: () -> Int,
        val onPick: (Int) -> Unit,
    )

    /**
     * 从一级菜单左侧展开选项面板。
     *
     * 对齐参考实现：焦点移到某一项就展开它的选项，不用先按 OK 进去看。
     * 选中即生效并收起，画面不被盖住。
     */
    private fun openSubMenu(spec: SubSpec, owner: TextView? = null) {
        if (owner != null) subMenuOwner = owner
        val row = subMenuRow ?: return
        subMenuTitle?.visibility = android.view.View.GONE
        row.removeAllViews()
        // 竖排：参考实现的二级是一列选项，不是横向一条
        row.orientation = android.widget.LinearLayout.VERTICAL
        val padH = (16 * resources.displayMetrics.density).toInt()
        val padV = (10 * resources.displayMetrics.density).toInt()
        spec.labels.forEachIndexed { i, label ->
            val sel = spec.selected()
            currentSubSelected = sel
            val selected = i == sel
            val tv = TextView(this).apply {
                // 选中项带 › ‹：表示"当前值，可左右切换"（对齐参考实现）
                text = if (selected) "› $label ‹" else label
                // 13sp：选项框固定 130dp，「› 线路 1·未检测 ‹」14sp 仍会把右侧箭头挤到第二行
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                minHeight = (44 * resources.displayMetrics.density).toInt()
                setPadding(padH, padV, padH, padV)
                setTextColor(getColor(if (selected) android.R.color.white else R.color.text_primary))
                background = getDrawable(
                    if (selected) R.drawable.bg_select_solid else R.drawable.bg_setting_row
                )
                isFocusable = false   // 默认不参与遍历，按左键进入后才激活
                isClickable = true
                setOnClickListener {
                    spec.onPick(i)
                    exitSub()
                }
                setOnKeyListener { _, code, ev ->
                    if (code != android.view.KeyEvent.KEYCODE_DPAD_RIGHT) return@setOnKeyListener false
                    if (ev.action == android.view.KeyEvent.ACTION_DOWN) exitSub()
                    true
                }

            }
            val lp = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            if (i > 0) lp.topMargin = padV / 2
            row.addView(tv, lp)
        }
        subMenu?.visibility = android.view.View.VISIBLE
    }

    /** 按 OK：把焦点送进二级，落在当前值上。 */

    // ---------------------------------------------------- 内联设置行（不弹窗、不整页）

    /** 选项集合与设置页保持一致，避免两处各写一套。 */

    /**
     * 把设置项就地铺在二级面板里，**不弹窗、不跳整页**。
     *
     * 参考实现的做法：所有设置都在右侧这一列里展开，画面始终可见。
     * 弹窗和整页都会遮住画面，调画面相关的项时等于盲调。
     * 行的交互是「OK 就地切到下一个值」，电视上最省按键。
     */
    /** 当前展开的设置行属于哪一项；以及是否已经"进入"（可聚焦）。 */
    private var rowsOwner: TextView? = null
    private var rowsActive = false

    /** 左键进入左边的选项列。 */
    private fun enterSub() {
        val row = subMenuRow ?: return
        // 线路探测会真的去拉流测速，和正在播的流抢带宽。
        // 之前绑在"聚焦即展开"上，于是每次打开设置菜单（第一项就是线路选择）
        // 都会在后台发起 3 次请求 + N 次 Range 探测，播放就随机变卡。
        // 现在只在用户明确按左键进入线路选项时才测。
        if (subMenuOwner?.id == R.id.miLine) {
            current?.let { ch -> lineCache[ch.id]?.let { list -> probeLines(ch, list) } }
        }
        if (subMenu?.visibility != android.view.View.VISIBLE) return
        setRowsFocusable(true)
        val sel = currentSubSelected
        row.post {
            if (row.childCount == 0) return@post
            // 从 sel 开始找第一个**可聚焦**的子项。
            // 原来直接 getChildAt(sel)：像「其他设置」这种面板前几行是纯信息
            // （设备名称/服务器/渲染档位，isClickable=false 所以不可聚焦），
            // requestFocus 会静默失败，焦点留在右边一级菜单上，
            // 表现就是"最下面那项按左键进不去子菜单"。
            val start = sel.coerceIn(0, row.childCount - 1)
            for (i in 0 until row.childCount) {
                val v = row.getChildAt((start + i) % row.childCount)
                if (v.isFocusable) { v.requestFocus(); return@post }
            }
            row.getChildAt(start)?.requestFocus()
        }
    }

    /** 从选项列退回一级菜单。 */
    private fun exitSub() {
        val owner = subMenuOwner
        setRowsFocusable(false)
        owner?.requestFocus()
    }

    /** 当前二级的选中下标（进入时用来定位焦点）。 */
    private var currentSubSelected = 0

    /** 激活/停用左侧设置行/选项的焦点。未激活时不参与方向键遍历，避免焦点乱飘。 */
    private fun setRowsFocusable(active: Boolean) {
        rowsActive = active
        val row = subMenuRow ?: return
        for (i in 0 until row.childCount) {
            val v = row.getChildAt(i)
            v.isFocusable = active && v.isClickable
        }
        // 在行内按上键要回到"打开这组的那一项"，而不是菜单第一项
        if (active) {
            val ownerId = rowsOwner?.id ?: android.view.View.NO_ID
            for (i in 0 until row.childCount) {
                val v = row.getChildAt(i)
                if (v.isFocusable) { v.nextFocusUpId = ownerId; break }
            }
        }
    }

    // 选项集合：与设置页保持一致，避免两处各写一套
    private val rowEngines = EngineKind.SELECTABLE
    private val rowBuffers = listOf(2000, 3000, 5000, 10000, 15000)
    private val rowOffsets = listOf(3000, 6000, 10000, 20000, 30000)
    private val rowNumTimeouts = listOf(1500, 2000, 2500, 3000)

    private fun openInlineRows(group: String, owner: TextView? = null) {
        if (owner != null) rowsOwner = owner
        val row = subMenuRow ?: return
        row.removeAllViews()
        row.orientation = android.widget.LinearLayout.VERTICAL
        when (group) {
            "play" -> {
                subMenuTitle?.visibility = android.view.View.GONE
                cycleRow(row, "播放内核", rowEngines, app.prefs.engine) { v -> app.prefs.engine = v }
                cycleRow(row, "解码方式", listOf("auto", "hard", "soft"), app.prefs.decode) { v -> app.prefs.decode = v }
                cycleRow(row, "缓冲", rowBuffers.map { it.toString() }, app.prefs.bufferMs.toString()) { v ->
                    app.prefs.bufferMs = v.toIntOrNull() ?: 2000
                }
                cycleRow(row, "直播延迟", rowOffsets.map { it.toString() }, app.prefs.liveOffsetMs.toString()) { v ->
                    app.prefs.liveOffsetMs = v.toIntOrNull() ?: 20000
                }
                cycleRow(row, "画面比例", listOf("auto", "16:9", "4:3", "fill"), app.prefs.aspect) { v ->
                    app.prefs.aspect = v
                }
                // 息屏处理：电视按电源键只关面板，不走生命周期，所以要单独给一档
                // 「息屏还放声音」的选择；默认静音（不停播）。
                val screenOffLabel = com.litv.tv.player.ScreenOffPlan.label(
                    com.litv.tv.player.ScreenOffPlan.of(app.prefs.screenOffAction)
                )
                cycleRow(row, "息屏处理", listOf("静音", "无动作"), screenOffLabel) { v ->
                    app.prefs.screenOffAction = com.litv.tv.player.ScreenOffPlan.valueOf(v)
                }
                // 儿童锁：开 = 锁在当前正在播的台；关锁要输密码，所以点它一律走解锁键盘。
                // 这行不用 toggleRow —— 解锁后要能把文字从「开」刷回「关」，得留住这个 View。
                // （用户 2026-11-26 反馈：打开童锁之后设置页没法关闭）
                lockRow = TextView(this).apply {
                    text = lockRowText()
                    textSize = 16f
                    setPadding(dpRow(18), dpRow(12), dpRow(18), dpRow(12))
                    setTextColor(getColor(R.color.text_primary))
                    background = getDrawable(R.drawable.bg_setting_row)
                    isFocusable = true
                    isClickable = true
                    setOnClickListener {
                        if (lockActive()) showPinPad() else enableLockNow()
                        lockRow?.text = lockRowText()
                    }
                }
                row.addView(lockRow, rowLp())
            }
            "interact" -> {
                subMenuTitle?.visibility = android.view.View.GONE
                toggleRow(row, "换台方向反转", app.prefs.reverseChannelKeys) { app.prefs.reverseChannelKeys = it }
                cycleRow(row, "数字键跳台等待", rowNumTimeouts.map { it.toString() },
                    app.prefs.numberJumpTimeoutMs.toString()) { v ->
                    app.prefs.numberJumpTimeoutMs = v.toIntOrNull() ?: 2500
                }
                toggleRow(row, "开机自动播放上次频道", app.prefs.autoPlayLast) { app.prefs.autoPlayLast = it }
            }
            else -> {
                subMenuTitle?.visibility = android.view.View.GONE
                infoRow(row, "设备名称", app.prefs.deviceName.ifBlank { "未命名" })
                infoRow(row, "服务器", app.prefs.serverBase.ifBlank { "未配置" })
                infoRow(row, "渲染档位", app.tier.name)
                // 导出播放日志：TV 界面在 Android 13 手机上也跑，
                // adb 读不到 Android/data，必须给用户一个可访问的出口。
                infoRow(row, "导出播放日志", "按 OK 导出")
                row.getChildAt(row.childCount - 1).apply {
                    isFocusable = true
                    setOnClickListener {
                        val p = com.litv.tv.data.PlayLog.exportTo(this@PlayerActivity)
                        android.widget.Toast.makeText(this@PlayerActivity,
                            p ?: "没有可导出的日志",
                            android.widget.Toast.LENGTH_LONG).show()
                    }
                }
                // 解除绑定要二次确认：遥控器上 OK 和方向键挨得近，
                // 一次误触就得重新绑定才能看。第一次 OK 只是把行变成"再按一次确认"。
                var armed = false
                val unbind = TextView(this).apply {
                    text = "解除绑定"
                    textSize = 16f
                    setPadding(dpRow(18), dpRow(12), dpRow(18), dpRow(12))
                    setTextColor(getColor(R.color.text_primary))
                    background = getDrawable(R.drawable.bg_setting_row)
                    isFocusable = true
                    isClickable = true
                    setOnClickListener {
                        if (!armed) {
                            armed = true
                            text = "再按一次确认解除绑定"
                            setTextColor(getColor(R.color.accent))
                        } else {
                            app.prefs.clearSession()
                            closeSettingsMenu()
                            recreate()
                        }
                    }
                    setOnFocusChangeListener { _, has -> if (!has && armed) { armed = false; text = "解除绑定"; setTextColor(getColor(R.color.text_primary)) } }
                }
                row.addView(unbind, rowLp())
            }
        }
        subMenu?.visibility = android.view.View.VISIBLE
        setRowsFocusable(false)   // 先不参与遍历，按 OK 才进去
    }

    /** 按 OK 后把焦点送进内联行，落在第一行。 */
    private fun focusFirstRow() {
        subMenuRow?.post { subMenuRow?.getChildAt(0)?.requestFocus() }
    }

    private fun rowLp() = android.widget.LinearLayout.LayoutParams(
        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
    )

    private fun dpRow(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun cycleRow(
        parent: android.widget.LinearLayout,
        label: String,
        options: List<String>,
        current: String,
        apply: (String) -> Unit,
    ) {
        var cur = current
        fun render(v: String) = "$label    $v"
        val tv = TextView(this).apply {
            text = render(cur)
            textSize = 16f
            setPadding(dpRow(18), dpRow(12), dpRow(18), dpRow(12))
            setTextColor(getColor(R.color.text_primary))
            background = getDrawable(R.drawable.bg_setting_row)
            isFocusable = true
            isClickable = true
            setOnClickListener {
                val i = options.indexOf(cur)
                cur = options[(i + 1).mod(options.size)]
                apply(cur)
                text = render(cur)
            }
        }
        parent.addView(tv, rowLp())
    }

    private fun toggleRow(
        parent: android.widget.LinearLayout,
        label: String,
        value: Boolean,
        apply: (Boolean) -> Unit,
    ) {
        var cur = value
        fun render(v: Boolean) = "$label    " + if (v) "开" else "关"
        val tv = TextView(this).apply {
            text = render(cur)
            textSize = 16f
            setPadding(dpRow(18), dpRow(12), dpRow(18), dpRow(12))
            setTextColor(getColor(R.color.text_primary))
            background = getDrawable(R.drawable.bg_setting_row)
            isFocusable = true
            isClickable = true
            setOnClickListener {
                cur = !cur
                apply(cur)
                text = render(cur)
            }
        }
        parent.addView(tv, rowLp())
    }

    private fun infoRow(parent: android.widget.LinearLayout, label: String, value: String) {
        val tv = TextView(this).apply {
            text = "$label    $value"
            textSize = 15f
            setPadding(dpRow(18), dpRow(10), dpRow(18), dpRow(10))
            setTextColor(getColor(R.color.text_secondary))
            isFocusable = false
        }
        parent.addView(tv, rowLp())
    }

    private fun focusSubMenu(spec: SubSpec) {
        val row = subMenuRow ?: return
        if (subMenu?.visibility != android.view.View.VISIBLE) openSubMenu(spec)
        row.post {
            row.getChildAt(spec.selected().coerceIn(0, spec.labels.size - 1))?.requestFocus()
        }
    }

    /** 收起二级面板，焦点还给一级菜单。 */
    private fun closeSubMenu(keepFocus: Boolean = false) {
        val m = subMenu ?: return
        if (m.visibility != android.view.View.VISIBLE) return
        // ★ 先把 owner 存下来再收面板。
        // 直接 subMenu.visibility = GONE 会让系统立刻把焦点丢给第一个可聚焦项，
        // 那一项获得焦点时会覆盖 subMenuOwner，导致焦点回到错误的菜单项。
        val owner = subMenuOwner
        m.visibility = android.view.View.GONE
        if (!keepFocus) owner?.requestFocus()
    }





    /**
     * 开屏层兜底：起播卡住 / 首帧一直不来时也要撤掉。
     *
     * 没有这个兜底时，只要 first frame 到不了，开屏层就一直盖在最上层——
     * 用户按键能操作下面的界面（面板还会展开），但看到的永远是"正在起播…"。
     * 这个现象实测遇到过：频道面板已经展开、截图却还是开屏层。
     */
    /** VLC 用：onPlaying 之后稍等再撤启动画面（它不发 onFirstFrame）。 */
    private val splashOnPlaying = Runnable { hideSplashOverlay() }

    private val splashTimeout = Runnable {
        android.util.Log.w("LITV", "开屏层等不到首帧，超时撤掉")
        hideSplashOverlay()
    }

    private fun hideSplashOverlay() {
        main.removeCallbacks(splashTimeout)
        splashOverlay?.let { v ->
            if (v.visibility != View.VISIBLE) return
            v.animate().alpha(0f).setDuration(220).withEndAction {
                v.visibility = View.GONE
                v.alpha = 1f
            }.start()
        }
    }

    /** 更新开屏层上的阶段说明。只在主线程调用。 */
    private fun setSplashStage(text: String) {
        splashStage?.text = text
    }

    private fun hideLoading() {
        if (!::loading.isInitialized) return
        main.removeCallbacks(showLoadingRunnable)
        main.removeCallbacks(loadingSlowRunnable)
        if (loading.visibility != View.VISIBLE) return
        loadingText?.animate()?.alpha(0f)?.setDuration(150)?.withEndAction {
            loadingText?.visibility = View.GONE
            loadingText?.alpha = 1f
        }?.start()
        loading.animate().alpha(0f).setDuration(150).withEndAction {
            loading.visibility = View.GONE
            loading.alpha = 1f
        }.start()

    }

    /**
     * 显示 OSD。
     *
     * @param level 默认 2 = 完整信息（台号/台名/当前节目/下一档/徽标/码率）。
     *              原来默认 1、再按一次 OK 才到 2，用户要按两次才看到想看的东西。
     */
    private fun showOsd(level: Int = 2) {
        renderOsdBadges()
        // 面板/设置菜单打开时不显示 OSD：面板底部已经有完整信息条，
        // 两个同时出现会叠在一起（截图里就是 OSD 压在设置菜单下面）。
        if (panelVisible || menuVisible) return
        osdVisible = true
        osd.visibility = View.VISIBLE
        osdName.text = osdNameText(current ?: return)
        renderOsdNow()
        setOsdLevel(level)
        main.removeCallbacks(hideOsdRunnable)
        main.postDelayed(hideOsdRunnable, 5000)
    }

    private fun hideOsd() {
        osdVisible = false
        osd.visibility = View.GONE
    }

    /**
     * OSD 层级可见性。
     *
     * @param level 1 = 只要台号 + 台名 + 收藏态；2 = 加上节目/进度/下一档/线路/内核
     */
    private fun setOsdLevel(level: Int) {
        osdLevel = level
        val detail = level >= 2 && app.prefs.showPlayStatus
        osdNo.visibility = View.VISIBLE
        osdName.visibility = View.VISIBLE
        // 节目名在第一层也给：它是"这个台在演什么"，不是排障信息
        osdNow.visibility = View.VISIBLE
        osdProgress.visibility = if (detail) View.VISIBLE else View.GONE
        osdNext.visibility = if (detail) View.VISIBLE else View.GONE
        // 角标和码率也是排障信息，跟线路/内核一样只在第二层出现
        if (::osdBadges.isInitialized) osdBadges.visibility = if (detail) View.VISIBLE else View.GONE
        if (::osdRate.isInitialized) osdRate.visibility = if (detail) View.VISIBLE else View.GONE
        // 底部信息条（线路 x/y、延迟、时间）同样只在第二层出现
        infoLine.visibility = if (detail) View.VISIBLE else View.GONE
        infoTime.visibility = if (detail) View.VISIBLE else View.GONE
        infoProgress.visibility = if (detail) View.VISIBLE else View.GONE
    }

    /** OK 键循环：隐 → 第一层 → 第二层 → 隐。 */
    private fun toggleOsd() {
        // 两态：隐藏 <-> 完整信息。原来中间还有一档"精简"，要按两次 OK 才看到
        // 当前节目/下一档，用户反馈多余。
        if (osdVisible) hideOsd() else showOsd()
    }

    // ------------------------------------------------------------ 回看控制条

    /** 单调时钟：进度必须按 elapsedRealtime 走，不能用 System.currentTimeMillis（会跳）。 */
    private fun now(): Long = android.os.SystemClock.elapsedRealtime()

    /**
     * 起播回看后把频道面板/节目单收起来。
     *
     * 从节目单点「回看」时，节目单本身是盖在播放器上面的——不收起来，
     * 用户看到的就是"点了回看，画面没变"，控制条也被面板挡在下面。
     * 节目单带收起动画，所以用它的回调关面板，避免两段动画打架。
     */
    private fun exitPanelForReplay() {
        if (epgVisible) {
            closeEpg { if (panelVisible) closePanel() }
        } else if (panelVisible) {
            closePanel()
        }
    }

    /**
     * 进入回看/时移。
     *
     * 必须在起播**之后**调：窗口时长只有 EPG / 服务端知道，
     * 播放器自己拿不到——回看是 HLS 分片，没有 EXT-X-ENDLIST，`durationMs()` 恒为 -1。
     *
     * @param startAtMs 起播位置。央视频回看从节目开头起（0）；
     *                  服务端时移是"最近 N 分钟"的滑动缓冲，也从 0 开始。
     */
    private fun enterReplay(ch: Channel, window: ReplayWindow, startAtMs: Long = 0L) {
        replayWindow = window
        replayChannelId = ch.id
        replayPaused = false
        // 回看的 ENDED 是「节目播完了」，不是「直播断流」——交给 onReplayFinished。
        player.replayMode = true
        replayHead = ReplayClock(window.durationMs).also {
            it.reset(nowMs = now(), positionMs = startAtMs)
        }
        replayTitle.text = window.title.ifBlank { ch.name }
        rbPlay.text = "暂停"
        main.removeCallbacks(replayTicker)
        main.post(replayTicker)
        showReplayBar()
        // 先亮 4 秒再收起：让用户知道"这里能调进度"，
        // 又不会永远压在画面上——电视用户主要还是要看画面。
        main.postDelayed({ if (replayWindow != null) hideReplayBar() }, 4000)
        Log.i(TAG, "进入回看：${window.title} 时长 ${window.durationMs / 1000}s")
    }

    /** 回到直播态：清空回看窗口，键位与 OSD 都恢复成直播语义。 */
    private fun clearReplay() {
        if (replayWindow != null) Log.i(TAG, "退出回看，回到直播")
        replayWindow = null
        replayHead = null
        replayChannelId = 0L
        replayPaused = false
        replayOrigin = null
        replayRetries = 0
        if (::player.isInitialized) player.replayMode = false
        main.removeCallbacks(replayTicker)
        hideReplayBar()
    }

    /**
     * 暂停太久再回来：直播已经往前走了，别续播旧缓冲。
     *
     * 由 `PlayerManager.resume()` 在「暂停超过 30 秒且不是回看」时调用。
     * 这里用 `playChannel` 重新起播当前台 —— 走的是同一条正常起播链路
     * （重新取地址、重新绑 Surface、会话记账），比在内核里 seek 到边缘更可靠：
     * 内置源的分片地址带 15 秒签名，旧缓冲里的那些早就过期了。
     */
    override fun onResumeStale(): Boolean {
        val ch = current ?: return false
        Log.i(TAG, "暂停已久，重新起播回到直播边缘：${ch.name}(${ch.id})")
        playChannel(ch)
        return true
    }

    /**
     * 回看收到 ENDED。
     *
     * 内核分不清「真播完」和「中途断了」：VLC 一个分片取流失败就直接报流结束
     * （2026-11-25 实测 `Connection reset by peer` 一次，播了 16 秒就 ENDED，
     * 窗口是一小时）。所以这里必须自己判：播放头到末尾才算播完，
     * 否则按当前位置把同一段回看重开，限次。
     */
    override fun onReplayFinished() {
        val win = replayWindow ?: return
        val head = replayHead ?: return
        val pos = head.positionMs
        val secs = pos / 1000
        val total = win.durationMs / 1000
        when (ReplayEndJudge.decide(pos, win.durationMs, replayRetries)) {
            ReplayEnd.Finished -> {
                Log.i(TAG, "回看播到结尾（${secs}s / ${total}s），切回直播")
                backToLive("回看结束，已回到直播")
            }
            ReplayEnd.Restart -> {
                replayRetries++
                Log.w(TAG, "回看中途中断（${secs}s / ${total}s），第 $replayRetries 次按当前位置重开")
                if (!reopenReplayAt(pos)) {
                    Log.w(TAG, "回看重开失败（来源不支持按位置重开），回到直播")
                    noteReplayFailure("重开失败")
                    backToLive("回看中断，已回到直播")
                }
            }
            ReplayEnd.GiveUp -> {
                Log.w(TAG, "回看连续中断 $replayRetries 次，回到直播")
                noteReplayFailure("连续中断")
                backToLive("回看中断，已回到直播")
            }
        }
    }

    /**
     * 从 [positionMs] 处把当前这段回看重新打开。
     *
     * 央视频回看的地址自带起止秒，把起始秒按偏移往前推就是"从那里开始"；
     * 时移没有可换算的起点，返回 false 由调用方降级（提示或回直播）。
     *
     * @return 是否真的重开了。
     */
    private fun reopenReplayAt(positionMs: Long): Boolean {
        val o = replayOrigin ?: return false
        val win = replayWindow ?: return false
        val offsetSec = (positionMs / 1000L).coerceAtLeast(0L)
        val start = o.startSec + offsetSec
        // 起点推到收尾处就没意义了（只剩几秒），当作播完。
        if (start >= o.endSec - 5L) return false
        val url = com.litv.tv.data.LocalHlsProxy.replayUrlFor(o.channel.id, start, o.endSec) ?: return false
        player.directMode = false
        session.play(
            PlaySource.Builtin(
                o.channel.id, url,
                mapOf("User-Agent" to "qqlive"),
                app.prefs.engine,
            ),
        )
        Log.i(TAG, "回看重开：${o.title} 从 ${offsetSec}s（新起点 $start）")
        enterReplay(o.channel, win.copy(title = o.title), startAtMs = positionMs)
        return true
    }

    private fun showReplayBar() {
        if (replayWindow == null) return
        // 面板/设置菜单打开时不叠一层：它们自己占满底部。
        if (panelVisible || menuVisible) return
        hideOsd()
        replayBarVisible = true
        replayBar.visibility = View.VISIBLE
        refreshReplayBar()
        rbBack.requestFocus()
    }

    private fun hideReplayBar() {
        replayBarVisible = false
        if (::replayBar.isInitialized) replayBar.visibility = View.GONE
    }

    private fun refreshReplayBar() {
        val win = replayWindow ?: return
        val head = replayHead ?: return
        val pos = head.tick(now())
        replayClock.text = ClockText.pair(pos, win.durationMs)
        val permille = if (win.durationMs > 0) (pos * 1000 / win.durationMs).toInt() else 0
        // 用户正在拖进度条时别回写，否则手腕一动条就被拽回去。
        if (!replayScrubbing) replayProgress.progress = permille.coerceIn(0, 1000)
        // 播到结尾就自动回直播。
        //
        // 不能指望内核报 ENDED：回看是**滑窗 HLS**，没有 EXT-X-ENDLIST，
        // Exo 到末尾只会停在那里不再前进（`durationMs()` 也恒为 -1），
        // 真机实测把播放头跳到 240s 之后一个 ENDED 都不会来。
        // 时间轴本来就是我们自己按窗口时长算的，那就由它来收尾。
        if (win.durationMs > 0 && pos >= win.durationMs && !replayPaused) {
            onReplayReachedEnd()
        }
    }

    /** 回看播到窗口末尾：收条 + 记一行 + 回直播。**只由 UI 线程调用**。 */
    private fun onReplayReachedEnd() {
        if (replayWindow == null) return
        Log.i(TAG, "回看播到结尾（${replayWindow?.durationMs?.div(1000)}s），切回直播")
        replayPaused = true // 防止本轮 ticker 再进来
        backToLive("回看结束，已回到直播")
    }

    /**
     * 快退/快进。
     *
     * 先动播放头再让内核 seek：时间码立刻响应，比等内核回调更跟手。
     * 内核拒绝时**先试着按目标位置重开这段回看**——改成本地拼的只追加清单后
     * Exo 视其为 live，`isCurrentMediaItemSeekable=false`，seek 一律被拒
     * （2026-11-25 实测 `回看跳转被拒绝 41s（内核 exo）`）。重开对 VLC/Exo 都成立。
     * 两条路都不行才提示，不做静默失败——用户会以为遥控器坏了。
     */
    private fun seekReplay(deltaMs: Long) {
        val head = replayHead ?: return
        val from = head.positionMs
        val target = head.seekBy(now(), deltaMs)
        if (target == from) {
            toastTip(if (deltaMs > 0) "已经到最后了" else "已经回到开头了")
            showBarAndTick()
            return
        }
        applyReplaySeek(from, target)
        if (target > from && !player.seekable()) {
            toastTip("快进到 ${ClockText.fmt(target)}")
        }
        showBarAndTick()
    }

    /** 拖进度条松手后落到绝对位置。 */
    private fun seekReplayTo(targetMs: Long) {
        val win = replayWindow ?: return
        val head = replayHead ?: return
        val from = head.positionMs
        val target = ReplaySteps.clamp(targetMs, win.durationMs)
        if (target == from) {
            showBarAndTick()
            return
        }
        // 时间轴由我们自己维护：先拨头，再让内核跟上，拖完手感才不跳。
        head.seekTo(now(), target)
        Log.i(TAG, "拖动回看到 ${ClockText.fmt(target)}")
        applyReplaySeek(from, target)
        showBarAndTick()
    }

    /**
     * seek 的实际动作：先试内核，内核拒绝就按目标位置重开这段回看，两条都不通才拨回并提示。
     * 不做静默失败——用户会以为遥控器/手指坏了。
     */
    private fun applyReplaySeek(from: Long, target: Long) {
        val ok = player.seekTo(target)
        if (!ok && !reopenReplayAt(target)) {
            replayHead?.seekTo(now(), from)
            toastTip(if (player.seekable()) "跳转没生效，试试换内核" else "这段内容不支持拖动")
        }
    }

    /** 控制条刷新与 500ms ticker 重新挂上（seek/重开之后都要走一遍）。 */
    private fun showBarAndTick() {
        refreshReplayBar()
        if (!replayBarVisible) showReplayBar()
        main.removeCallbacks(replayTicker)
        main.post(replayTicker)
    }

    private fun toggleReplayPause() {
        val head = replayHead ?: return
        replayPaused = !replayPaused
        if (replayPaused) {
            head.pause(now())
            session.pause()
            rbPlay.text = "继续"
        } else {
            head.resume(now())
            session.resume()
            rbPlay.text = "暂停"
        }
        refreshReplayBar()
    }

    /**
     * 「回到直播」：切回同一个台的直播流。
     *
     * @param notice 结束后提示什么。两种场景说法不同：用户主动点按钮是
     *   「已切回直播」，回看播完自动回来是「回看结束，已回到直播」。
     */
    private fun backToLive(notice: String = "已切回直播") {
        val id = replayChannelId
        clearReplay()
        if (id != 0L) {
            switchToChannelById(id)
        } else {
            // 拿不到 id（理论上不会）就退回切台，别把用户留在回看里。
            current?.let { playChannel(it) }
        }
        toastTip(notice)
    }

    /** 控制条里 ↑↓ 在四个按钮之间移动焦点。 */
    private fun moveReplayFocus(delta: Int) {
        val order = arrayOf(rbBack, rbPlay, rbFwd, rbLive)
        val cur = order.indexOfFirst { it === currentFocus }
        val next = ((if (cur < 0) 0 else cur) + delta).coerceIn(0, order.size - 1)
        order[next].requestFocus()
    }

    /** 控制条可见时 OK = 执行当前焦点按钮。 */
    private fun clickFocusedReplayButton(): Boolean {
        val f = currentFocus as? View ?: return false
        if (f.id != R.id.rbBack && f.id != R.id.rbPlay && f.id != R.id.rbFwd && f.id != R.id.rbLive) {
            return false
        }
        f.performClick()
        return true
    }

    /** 放开焦点限制并把面板淡入。落焦点前不能放开，否则「全部」会先抢到焦点。 */
    private fun revealPanel() {
        if (!panelVisible) return
        if (panel.descendantFocusability != android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS) {
            panel.descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        if (panel.alpha < 1f) panel.animate().alpha(1f).setDuration(120).start()
    }

    private fun openPanel() {
        // 三个浮层互斥：频道面板 / 设置菜单 / OSD 同时只允许一个存在。
        if (menuVisible) closeSettingsMenu()
        hideOsd()
        panelVisible = true
        // 面板一变 VISIBLE，系统会立刻把焦点给第一个可聚焦项（分类列的「全部」），
        // 然后我们再挪到当前频道——中间那一帧用户就看见"焦点先跑到全部再闪回来"。
        // 所以显示前先禁止子视图抢焦点，等定位好再放开。
        panel.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        panel.alpha = 0f
        panel.visibility = View.VISIBLE

        // 列表超过 30 秒没更新就先静默拉一次。
        //
        // 为什么在这里做：管理员在服务端启用/新增频道后，电视端以前永远看不到
        // （只在打开播放页时 bootstrap 一次）。而用户发现"台没出现"时，
        // 第一个动作就是按 ← 打开频道面板 —— 在这里刷新最对症。
        // 30 秒的窗口是防抖：连按 ← 不会每次都打服务端。
        if (System.currentTimeMillis() - lastListRefreshAt > 30_000) {
            Log.i(TAG, "打开面板，列表已过期，静默重载")
            refreshChannelsSilently()
        }
        // 面板自己底部就有信息条，OSD 再压上来就重了——
        // 真机上看到的是「线路 1/1 / 04:27 周五」叠在频道列表上。
        hideOsd()
        // 四列：源 / 分组 / 频道。这里必须走 applyChannelFilter()，
        // 原来直接 submit(channels) 会把还没加载的空列表刷进去，频道列就是空的。
        applyChannelFilter()
        if (channels.isEmpty() && selGroup.isNotEmpty()) {
            Log.i(TAG, "分组 $selGroup 为空，退回全部")
            selGroup = ""
            applyChannelFilter()
        }
        refreshCategories()   // 分类列必须跟着刷，否则面板左侧空着
        refreshEpgColumn()

        // 把焦点放到当前频道上。
        //
        // 这里原来用 panelList.getChildAt(i) —— 但 getChildAt 收的是
        // **可视区子索引**，不是适配器位置。频道在列表靠后时它返回 null，
        // 焦点就没落到任何一项上：面板打开了，但 OK 键按下去没有任何反应，
        // 用户看到的就是「频道页无法换台」。
        //
        // 正确做法：先按适配器位置滚动，再用 findViewHolderForAdapterPosition
        // 取真正的 itemView；取不到就退回到让列表本身获得焦点。
        // 焦点落位：优先当前频道，拿不到才退到分组列。
        //
        // 不能一上来就判断 channels.isEmpty() 早退——openPanel 里刚做完
        // applyChannelFilter，列表视图还没布局完，这时 channels 可能仍是空，
        // 早退会导致"面板打开了但焦点在分组列、频道列点不动"。
        val idx = channels.indexOfFirst { it.id == current?.id }
        val pos = if (idx >= 0) idx else 0
        (panelList.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(pos, 0)
        // 焦点必须真的落进频道列——只有那里按上下才是换台、按 OK 才是切换。
        // 之前只重试 8 帧（320ms）就放弃，失败后焦点留在分类列，
        // 于是"在频道页按上下"变成了切分类。这里轮询到 1.5 秒。
        val deadline = System.currentTimeMillis() + 1_500
        val focusTick = object : Runnable {
            override fun run() {
                if (panelList.hasFocus()) return
                val vh = panelList.findViewHolderForAdapterPosition(pos)
                if (vh != null) {
                    revealPanel()
                    vh.itemView.requestFocus()
                    return
                }
                if (System.currentTimeMillis() < deadline) {
                    panelList.postDelayed(this, 80)
                } else {
                    // 拿不到目标项（列表为空/未布局完）：放开焦点限制再淡入，
                    // 至少让面板可用，不再无限等。
                    if (channels.isEmpty()) Log.i(TAG, "频道列为空，焦点交给分组列")
                    revealPanel()
                    if (channels.isEmpty()) grpList.post { grpList.requestFocus() }
                }
            }
        }
        panelList.postDelayed(focusTick, 60)
        main.removeCallbacks(panelProgressTick)
        main.postDelayed(panelProgressTick, 20_000)
        // 兜底：极端情况（比如列表一直没布局）也别让面板永远透明。
        // 1.2s 比落焦点的 1.5s 上限短，但比正常落位（~60-200ms）长得多，
        // 不会在落焦点途中抢先把面板显出来。
        main.postDelayed({ if (panelVisible && panel.alpha < 1f) revealPanel() }, 1_200)
        hideOsd()
    }

    private fun closePanel() {
        panelVisible = false
        panel.visibility = View.GONE
        // 节目单要一起收回把手：否则这次展开了，下次按 ← 打开面板时
        // 它还是展开状态——用户看到的就是"一进来节目单就开着"。
        epgVisible = false
        if (::epgPanel.isInitialized) epgPanel.visibility = View.GONE
        if (::epgHandle.isInitialized) epgHandle.visibility = View.VISIBLE
        if (::panelRightGap.isInitialized) panelRightGap.visibility = View.VISIBLE
    }

    /**
     * 刷新节目单列。
     *
     * 参考实现里节目单是紧挨频道列表常显的第三列，不是抽屉，
     * 所以开浮层时要跟着一起刷，切台时也要跟着换。
     */
    /** C4：节目单分类筛选。null 表示全部分类。 */
    private var epgCategory: String? = null

    /** 当前节目单里出现过的分类（去重，保持出现顺序）。 */
    private fun epgCategories(): List<String> =
        programs.map { it.category }.filter { it.isNotBlank() }.distinct()

    /** 按当前分类筛选后的节目。 */
    private fun filteredPrograms(): List<com.litv.tv.data.EpgProgram> {
        // 先按选中的那天过滤，再按分类过滤。
        // 日期是"选择器"不是"行标签"：左边选哪天，右边就只显示那天。
        var list = programs
        if (epgDayEpoch > 0L) {
            val dayEnd = epgDayEpoch + 24 * 60 * 60 * 1000L
            list = list.filter { it.startAt * 1000 >= epgDayEpoch && it.startAt * 1000 < dayEnd }
        }
        val c = epgCategory ?: return list
        return list.filter { it.category == c }
    }

    private fun epgTitleText(): String {
        // ★ 标题必须跟着"节目单实际显示的那个台"，不能跟着正在播的台。
        // 之前用 current?.name，于是焦点换到别的台、节目单也换了数据，
        // 标题却一直写着正在播的那个台 —— 看着就像"节目单没跟着换"。
        val shownId = if (epgProgramsChannelId > 0) epgProgramsChannelId
                      else panelLastFocusId.takeIf { it > 0 } ?: (current?.id ?: 0L)
        val name = allChannels.firstOrNull { it.id == shownId }?.name
            ?: current?.name ?: "节目单"
        val day = epgDayAdapter.selectedDay()?.label ?: ""
        val suffix = epgCategory ?: "全部"
        return "$name · $day · $suffix"
    }

    /** 依次切换：全部 → 各分类 → 全部。 */
    private fun cycleEpgCategory() {
        val cats = epgCategories()
        if (cats.isEmpty()) {
            toastTip("这个频道没有分类信息")
            return
        }
        val order = listOf<String?>(null) + cats
        val i = order.indexOf(epgCategory)
        epgCategory = order[((if (i < 0) 0 else i) + 1) % order.size]
        refreshEpgColumn()
        toastTip("分类：" + (epgCategory ?: "全部"))
    }

    private fun refreshEpgColumn() {
        ensureEpgForPanel()
        epgTitle.text = epgTitleText()
        applyEpgCapability()
        val list = filteredPrograms()
        epgAdapter.submit(list)
        epgAdapter.setReserved(reservedStarts)
        showEpgEmptyHint(list.isEmpty())
        val pos = epgAdapter.currentPosition()
        if (pos >= 0) epgList.scrollToPosition(pos)
    }

    /** 节目列空的时候给一句话，别让用户对着一整列空白猜。 */
    private fun showEpgEmptyHint(empty: Boolean) {
        if (!::epgEmpty.isInitialized) return
        epgEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        if (!empty) return
        epgEmpty.text = when {
            !app.epg.ready -> "节目单加载中…"
            epgCategory != null -> "这个分类下没有节目，点标题可切回全部"
            else -> "这个台今天没有节目单"
        }
    }

    /**
     * 面板要显示节目单，但 xmltv 还没加载完时补拉一次，完成后自己刷新这一列。
     *
     * 为什么要在这里补：解析被刻意推迟到起播后（见 applyBootstrap 里的 epgDelay），
     * 冷启动后马上开面板就会看到一整列空白，而且**没有人再刷新它** ——
     * 用户看到的就是「节目单没了」。开面板是明确的「我现在要看节目单」信号，
     * 此时补拉一次，比等定时器靠谱。
     */
    private fun ensureEpgForPanel() {
        if (app.epg.ready) return
        val url = lastEpgUrl
        if (url.isBlank()) {
            Log.w(TAG, "节目单还没加载，且没有 xmltv 地址（bootstrap 未给出）")
            return
        }
        Log.i(TAG, "打开面板时节目单还没就绪，立即补拉：${Redact.url(url)}")
        app.epg.ensure(url) { ok ->
            main.post {
                Log.i(TAG, "节目单补拉结束 ok=$ok")
                if (!ok || isFinishing || isDestroyed) return@post
                // 这里必须重新走 refreshEpg：programs 是「当前台的节目切片」，
                // 光刷列表（refreshEpgColumn）只会把**加载前那份空数据**再画一遍。
                val id = if (epgProgramsChannelId > 0) epgProgramsChannelId else (current?.id ?: 0L)
                if (id > 0) refreshEpg(id) else refreshEpgColumn()
            }
        }
    }


    /** 把焦点送进日期选择器的选中项（直接 requestFocus 到 RecyclerView 会被标题抢走）。 */
    /** 把焦点送进节目列表的当前节目。 */
    private fun focusEpgList() {
        epgList.post {
            val pos = epgAdapter.currentPosition()
            val vh = epgList.findViewHolderForAdapterPosition(pos)
            if (vh != null) vh.itemView.requestFocus() else epgList.requestFocus()
        }
    }

    private fun focusDayList() {
        epgDayList.post {
            val pos = epgDayAdapter.selectedPosition()
            val vh = epgDayList.findViewHolderForAdapterPosition(pos)
            if (vh != null) vh.itemView.requestFocus()
            else epgDayList.requestFocus()
        }
    }


    /** 重建日期选择器（跨天用），默认选今天。 */
    private fun rebuildDayList() {
        epgDayAdapter.submit(epgDayAdapter.buildDays(), selectToday = true)
        epgDayEpoch = epgDayAdapter.selectedDay()?.epochDay ?: 0L
    }

    private fun todayEpochDay(): Long {
        val c = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }
        return c.timeInMillis
    }

    /**
     * 跨天检查：日期选择器要重建（今天/明天标签会变），EPG 也要重下。
     *
     * 电视盒子常年不关机，只在启动时加载一次的话，第二天看到的还是昨天的节目单。
     * 这里在 onResume 和定时器里各查一次，成本可以忽略。
     */
    private fun checkEpgDayRollover() {
        val today = todayEpochDay()
        if (epgLoadedEpochDay == 0L) { epgLoadedEpochDay = today; return }
        if (today == epgLoadedEpochDay) return

        Log.i(TAG, "跨天：重建日期选择器并重下节目单")
        epgLoadedEpochDay = today
        rebuildDayList()
        val url = lastEpgUrl
        if (url.isNotBlank()) {
            app.epg.forceRefresh(url) { ok ->
                if (ok) main.post { current?.let { refreshEpg(it.id) } }
            }
        }
    }

    /** 展开节目单列并藏起竖排把手（不抢焦点，由调用方决定）。 */
    private fun expandEpgPanel() {
        // 记下"进节目单之前焦点在哪一项"，回来时原地返回，不重新定位
        panelFocusPosBeforeEpg = run {
            val f = panelList.focusedChild
            if (f != null) {
                panelFocusedTopBeforeEpg = f.top
                panelList.getChildAdapterPosition(f)
            } else -1
        }
        // 同时记住滚动状态：回来要原样还原，否则列表会整体跳位置
        (panelList.layoutManager as? LinearLayoutManager)?.let { lm ->
            panelFirstVisiblePos = lm.findFirstVisibleItemPosition()
            val v = lm.findViewByPosition(panelFirstVisiblePos)
            panelFirstVisibleOffset = v?.top ?: 0
        }
        Log.i(TAG, "进节目单: focusPos=$panelFocusPosBeforeEpg firstVisible=$panelFirstVisiblePos offset=$panelFirstVisibleOffset")
        // 节目单展开会让面板重新布局，频道列会跟着挪一格。
        // 记下来的位置在这里立刻还原一次，避免"展开就跳"。
        val fp = panelFirstVisiblePos
        val fo = panelFirstVisibleOffset
        if (fp >= 0) {
            panelList.post {
                (panelList.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(fp, fo)
                Log.i(TAG, "进节目单后还原滚动: firstVisible=$fp offset=$fo")
            }
        }
        epgVisible = true
        beginPanelTransition()
        epgPanel.visibility = View.VISIBLE
        epgHandle.visibility = View.GONE
        // 展开时按"焦点所在的台"取节目单，而不是正在播的那个台。
        // 之前只在 epg 已展开时（onFocus 里）才换数据，第一次展开一定是错的。
        reservedStarts.clear()
        reservedStarts.addAll(com.litv.tv.data.ReminderStore.reservedStarts(this))
        val byChild = focusedPanelChannelId()
        val targetId = byChild.takeIf { it > 0 }
            ?: panelLastFocusId.takeIf { it > 0 }
            ?: focusEpgChannelId.takeIf { it > 0 }
            ?: (current?.id ?: 0L)
        Log.i(TAG, "展开节目单: focusedChild=$byChild lastFocus=$panelLastFocusId current=${current?.id} -> 取 $targetId")
        if (targetId > 0 && targetId != epgProgramsChannelId) refreshEpg(targetId)
        // 节目单和右侧留白**共用同一格宽度**：
        // 展开时留白按权重让出 456 给节目单，总权重不变 ——
        // 否则节目单一出现总权重变大，分类列和频道列就会被按比例压窄
        // （用户看到的"一打开节目单分类就自动压缩"）。
        (panelRightGap.layoutParams as? android.widget.LinearLayout.LayoutParams)?.let {
            it.weight = GAP_WEIGHT_EXPANDED
            panelRightGap.layoutParams = it
        }
        epgTitle.text = epgTitleText()
        // 展开节目单时也要按这个台的「能不能回看」决定按钮画不画：
        // 这条路径没走 refreshEpgColumn（数据已经在手，只是重新提交一次）。
        applyEpgCapability()
        epgAdapter.submit(filteredPrograms())
        val pos = epgAdapter.currentPosition()
        if (pos >= 0) epgList.scrollToPosition(pos)
    }

    /** 呼出节目单面板（右侧）。数据是进频道时就预取的，所以这里是瞬开。 */
    /**
     * 触摸/点击「节目单 »」把手展开。
     *
     * 原来这里是 expandEpgPanel() 的一份复制，但漏了
     * `panelRightGap.visibility = GONE` —— 右侧留白不收起来，节目单就被挤成
     * 很窄的一条，文字全折行。现在统一走 expandEpgPanel()，只多一步把焦点送进节目列。
     */
    private fun openEpg() {
        expandEpgPanel()
        val pos = epgAdapter.currentPosition()
        epgList.post {
            (epgList.layoutManager as? LinearLayoutManager)
                ?.findViewByPosition(pos)?.requestFocus()
        }
        hideOsd()
    }

    /**
     * 面板尺寸变化的统一过渡入口。
     *
     * 用 TransitionManager 而不是手写 ValueAnimator / LayoutTransition：
     * - beginDelayedTransition 之后布局是**立即**生效的，动画只是视觉补间，
     *   所以紧接着做的滚动还原不会被下一帧覆盖（之前正是因为这个才要 postDelayed，
     *   而 postDelayed 又和面板淡入抢时序，导致列表跑位）。
     * - Fade 管显隐，ChangeBounds 管宽度/位置变化。
     */
    private fun beginPanelTransition() {
        val group = findViewById<android.view.ViewGroup>(R.id.panelColumns) ?: return
        runCatching {
            androidx.transition.TransitionManager.beginDelayedTransition(
                group,
                androidx.transition.TransitionSet()
                    .addTransition(androidx.transition.ChangeBounds())
                    .addTransition(androidx.transition.Fade())
                    .setDuration(160),
            )
        }
    }

    /**
     * 收起节目单。
     *
     * 宽度用动画收到 0 再 GONE：直接 GONE 会让面板瞬间重排，
     * RecyclerView 会自己调一次滚动位置，表现就是"返回时列表跳一下/闪一下"。
     * 渐变过去就没有那一帧错位。
     *
     * @param then 收起完成后回调（回频道列时用来还原滚动位置并聚焦）
     */
    private fun closeEpg(then: (() -> Unit)? = null) {
        if (!epgVisible) { then?.invoke(); return }
        epgVisible = false
        val lp = epgPanel.layoutParams as? android.widget.LinearLayout.LayoutParams
        val startWidth = epgPanel.width
        if (lp == null || startWidth <= 0) {
            epgPanel.visibility = View.GONE
            epgHandle.visibility = View.VISIBLE
            // 留白恢复成"收起态"的权重，把让出去的那一格拿回来
            (panelRightGap.layoutParams as? android.widget.LinearLayout.LayoutParams)?.let {
                it.weight = GAP_WEIGHT_COLLAPSED
                panelRightGap.layoutParams = it
            }
            then?.invoke()
            return
        }
        // 有 weight 时宽度不受 width 控制，先摘掉 weight 固化成像素宽度
        lp.weight = 0f
        lp.width = startWidth
        epgPanel.layoutParams = lp
        android.animation.ValueAnimator.ofInt(startWidth, 0).apply {
            duration = 160
            addUpdateListener { va ->
                val w = va.animatedValue as Int
                val cur = epgPanel.layoutParams as android.widget.LinearLayout.LayoutParams
                cur.width = w
                epgPanel.layoutParams = cur
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    epgPanel.visibility = View.GONE
                    // 还原成"可展开"的参数，下次展开还能吃到权重
                    val reset = epgPanel.layoutParams as android.widget.LinearLayout.LayoutParams
                    reset.width = 0
                    // 与 XML 里的权重保持一致：节目单面板按比例占位，
                    // 写死 1f 会让它重新展开时吃掉所有剩余宽度。
                    reset.weight = EPG_PANEL_WEIGHT
                    epgPanel.layoutParams = reset
                    epgHandle.visibility = View.VISIBLE
                    panelRightGap.visibility = View.VISIBLE
                    // 留白权重必须在这里也恢复：正常收起走的是这条动画路径，
                    // 之前只有"宽度为 0 提前返回"那条分支恢复过，
                    // 于是从节目单返回后留白仍占展开态的 340，分类和频道被拉宽。
                    (panelRightGap.layoutParams as? android.widget.LinearLayout.LayoutParams)?.let {
                        it.weight = GAP_WEIGHT_COLLAPSED
                        panelRightGap.layoutParams = it
                    }
                    then?.invoke()
                }
            })
            start()
        }
    }

    /**
     * 线路切换：长按 OK 呼出。
     * 线路信息由服务端下发（只给标签和健康度，不给上游真实地址，防抓包盗链）。
     */

    private fun statusToast(msg: String) {
        switchTip.text = msg
        switchTip.visibility = View.VISIBLE
        main.postDelayed({
            if (switchTip.text == msg) switchTip.visibility = View.GONE
        }, 2500)
    }

    // ---------------------------------------------------------------- 按键

    // ───────────────────────── 儿童锁 / 老人模式 ─────────────────────────
    //
    // 需求（2026-11-26 用户）：锁在当前台，不给换台、不给退出，解锁才可以。
    //
    // 实现要点：
    // - 状态存在 Prefs（lockEnabled + lockChannelId + lockPin），跨重启有效；
    // - 按键在 dispatchKeyEvent 最前面拦，方向键/换台/菜单/返回/数字键全吞；
    // - HOME 键拦不住（系统级），只能在 onStop 里把自己拉回前台；
    // - 解锁＝关掉锁：长按 OK 弹出数字键盘，输对 4 位密码即解锁。
    //   遥控器没有数字键也能解，这是选长按 OK 而不是「按数字键输密码」的原因。

    private var pinPadShowing = false
    private val pinInput = StringBuilder()
    private var pinKeys: MutableList<android.widget.TextView> = mutableListOf()
    private lateinit var pinPad: View
    private lateinit var pinDots: android.widget.TextView
    private lateinit var pinTitle: android.widget.TextView

    /** 长按 OK 到点后弹键盘；松开（ACTION_UP）时撤掉。 */
    private val lockOkHoldRunnable = Runnable { showPinPad() }

    private fun lockActive(): Boolean =
        app.prefs.lockEnabled && app.prefs.lockChannelId != 0L

    /** 设置菜单里「儿童锁」那一行的 View，解锁后要能就地改文字。 */
    private var lockRow: android.widget.TextView? = null

    /** 儿童锁那一行现在该显示什么（带上当前密码与锁定的台名）。 */
    private fun lockRowText(): String {
        val pin = KioskLock.sanitizePin(app.prefs.lockPin)
        return if (lockActive()) {
            "儿童锁（密码 $pin）    开 · 锁定「${app.prefs.lockChannelName}」"
        } else {
            "儿童锁（密码 $pin）    关"
        }
    }

    /**
     * 这次起播是不是「被锁挡下来的」。
     *
     * 挡的是换台，不是兜底：内置源 403 之后会自动降级到同名自建源
     * （`isFallback=true`、名字一样、id 不同），那是重建同一条直播，
     * 挡掉只会让画面变黑，所以放行。
     */
    private fun lockedOutOf(ch: Channel, isFallback: Boolean): Boolean {
        if (!lockActive()) return false
        if (ch.id == app.prefs.lockChannelId) return false
        if (isFallback && ch.name == app.prefs.lockChannelName) return false
        return true
    }

    /** 挂解锁键盘的点击：按键值是布局里的 tag（"1".."9" / "0" / "back" / "clear"）。 */
    private fun setupPinPad() {
        pinPad = findViewById(R.id.pinPad)
        pinDots = findViewById(R.id.pinDots)
        pinTitle = findViewById(R.id.pinTitle)
        val grid = findViewById<android.widget.LinearLayout>(R.id.pinGrid)
        for (i in 0 until grid.childCount) {
            val row = grid.getChildAt(i) as? android.view.ViewGroup ?: continue
            for (j in 0 until row.childCount) {
                val key = row.getChildAt(j) as? android.widget.TextView ?: continue
                val tag = key.tag as? String ?: continue
                pinKeys.add(key)
                key.setOnClickListener { onPinKey(tag) }
            }
        }
        pinPad.setOnClickListener { /* 吃掉点击，别透到下面的播放层 */ }
    }

    private fun showPinPad() {
        if (pinPadShowing || !::pinPad.isInitialized) return
        pinPadShowing = true
        pinInput.setLength(0)
        pinTitle.text = "输入 4 位密码解锁"
        renderPinDots()
        pinPad.visibility = View.VISIBLE
        pinKeys.firstOrNull()?.requestFocus()
        Log.i(TAG, "儿童锁：弹出解锁键盘")
        com.litv.tv.data.PlayLog.w(TAG, "儿童锁：弹出解锁键盘")
    }

    private fun hidePinPad() {
        if (!::pinPad.isInitialized) return
        pinPadShowing = false
        pinPad.visibility = View.GONE
        main.removeCallbacks(lockOkHoldRunnable)
        pinInput.setLength(0)
    }

    private fun renderPinDots() {
        val text = (0 until KioskLock.PIN_LENGTH).joinToString(" ") {
            if (it < pinInput.length) "●" else "○"
        }
        pinDots.text = text
    }

    private fun onPinKey(tag: String) {
        when (tag) {
            "back" -> if (pinInput.isNotEmpty()) pinInput.deleteCharAt(pinInput.length - 1)
            "clear" -> pinInput.setLength(0)
            else -> if (pinInput.length < KioskLock.PIN_LENGTH) pinInput.append(tag)
        }
        renderPinDots()
        if (pinInput.length == KioskLock.PIN_LENGTH) verifyPin()
    }

    private fun verifyPin() {
        if (KioskLock.matches(pinInput.toString(), app.prefs.lockPin)) {
            unlockNow()
        } else {
            pinTitle.text = "密码不对，再试一次"
            pinInput.setLength(0)
            renderPinDots()
            Log.i(TAG, "儿童锁：密码错误")
        }
    }

    /** 解锁＝关掉锁。不做「临时放行」，避免状态多一份要维护。 */
    private fun unlockNow() {
        val ch = app.prefs.lockChannelName
        app.prefs.lockEnabled = false
        hidePinPad()
        lockRow?.text = lockRowText()
        toastTip("已解锁，可以正常换台了")
        Log.i(TAG, "儿童锁：已解锁（原锁定「$ch」）")
        com.litv.tv.data.PlayLog.w(TAG, "儿童锁：已解锁（原锁定「$ch」）")
    }

    /** 开锁：锁在当前正在播的这台。 */
    private fun enableLockNow() {
        val ch = current
        if (ch == null) {
            toastTip("还没在播放，先起播再开儿童锁")
            return
        }
        app.prefs.lockChannelId = ch.id
        app.prefs.lockChannelName = ch.name
        app.prefs.lockEnabled = true
        lockRow?.text = lockRowText()
        val pin = KioskLock.sanitizePin(app.prefs.lockPin)
        toastTip("已锁定「${ch.name}」：长按 OK，输密码 $pin 解锁")
        Log.i(TAG, "儿童锁：已锁定「${ch.name}」(${ch.id})")
        com.litv.tv.data.PlayLog.w(TAG, "儿童锁：已锁定「${ch.name}」(${ch.id})")
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val action = event.action
        // 用户已经在按键了，说明不需要再看开屏层——无论起播成不成功都撤掉
        if (action == KeyEvent.ACTION_DOWN) hideSplashOverlay()

        // ── 儿童锁：把除「音量/电源/OK」以外的键全部吃掉 ──
        // OK 是解锁入口：长按 1.5 秒弹数字键盘。所以 OK 本身必须放行，
        // 否则没有数字键的遥控器就再也解不开了。
        if (lockActive()) {
            if (pinPadShowing) {
                // 键盘开着时 BACK 只认识「关键盘」：交给 super 会一路走到 finish，
                // 表现就是「按出解锁键盘，一按返回整个人被退出播放页」（用户 2026-11-26 反馈）。
                if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
                    if (action == KeyEvent.ACTION_DOWN) {
                        hidePinPad()
                        toastTip("已取消解锁")
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
            val isOk = code == KeyEvent.KEYCODE_DPAD_CENTER ||
                code == KeyEvent.KEYCODE_ENTER ||
                code == KeyEvent.KEYCODE_NUMPAD_ENTER
            // 设置菜单开着时：方向键与返回必须能用，OK 一律收进解锁键盘。
            // 否则「打开童锁之后连设置都关不掉」（用户 2026-11-26 反馈）：菜单能开、能翻，
            // 但要改任何设置都得先输密码 —— 这个分寸既挡住小孩，也不会把人锁死。
            // 注意：放行必须「不 return」地继续往下走，走 super 会跳过本类自己的
            // when(code) 分发，MENU 就再也打不开菜单了（第一版这么写，实测按 MENU 无反应）。
            var letThrough = false
            if (menuVisible) {
                if (isOk) {
                    if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showPinPad()
                    return true
                }
                if (code == KeyEvent.KEYCODE_BACK ||
                    code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN ||
                    code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                ) {
                    letThrough = true
                }
            }
            // MENU 放行：锁定时也得能进设置菜单（进去以后 OK 要密码），
            // 不然「关锁」在遥控器上就无路可走。
            if (code == KeyEvent.KEYCODE_MENU) letThrough = true
            if (!letThrough) {
                if (isOk) {
                    if (action == KeyEvent.ACTION_DOWN) {
                        if (event.isLongPress) {
                            // 有些遥控器（以及 adb 注入的 --longpress）直接把长按标志
                            // 带在 DOWN 上、repeatCount 仍是 0。这时候不用等计时器，
                            // 立刻弹键盘，否则这类遥控器永远解不开锁。
                            main.removeCallbacks(lockOkHoldRunnable)
                            showPinPad()
                        } else if (event.repeatCount == 0) {
                            main.postDelayed(lockOkHoldRunnable, KioskLock.HOLD_MS)
                            toastTip(KioskLock.hint(app.prefs.lockChannelName))
                        }
                    } else if (action == KeyEvent.ACTION_UP) {
                        main.removeCallbacks(lockOkHoldRunnable)
                    }
                    return true
                }
                if (KioskLock.isBlockedKey(code)) {
                    if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        toastTip(KioskLock.hint(app.prefs.lockChannelName))
                    }
                    return true
                }
            }
        }

        // 数字键：累积跳台
        if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            if (action == KeyEvent.ACTION_DOWN) {
                numberBuffer.append(code - KeyEvent.KEYCODE_0)
                numberTip.text = numberBuffer.toString()
                numberTip.visibility = View.VISIBLE
                main.removeCallbacks(numberJumpRunnable)
                main.postDelayed(numberJumpRunnable, app.prefs.numberJumpTimeoutMs.toLong())
            }
            return true
        }

        // 播放失败后按 OK = 直接重试。
        //
        // 这里**不弹任何面板**。之前失败会弹一张卡片，卡片可见时所有按键都
        // 交给它，↑↓ 变成在按钮之间移动 —— 用户想换台却换不了，
        // 表现就是"失败还截取我的控制焦点"。
        // 现在失败只在底部留一行提示，OK 就地重试，其它键一律照常。
        if (action == KeyEvent.ACTION_DOWN && playFailedPending &&
            (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)
        ) {
            playFailedPending = false
            directRetryLeft = DIRECT_RETRY_MAX
            switchTip.visibility = View.GONE
            // forceRebuild：用户明确要求"再播一次"，必须真的重建播放器。
            // 缓存命中时会跳过 prepare，那样按 OK 就成了摆设。
            current?.let { playChannel(it, currentStreamId, forceRebuild = true) }
            return true
        }

        // 节目单面板打开时，BACK/← 收起，其余交给列表
        if (epgVisible) {
            if (action == KeyEvent.ACTION_DOWN &&
                (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_DPAD_LEFT)
            ) {
                // 收起节目单后必须把焦点和滚动位置还给频道列。
                //
                // 左键和返回键都要还：返回键原来只 closeEpg()、不管焦点，
                // 焦点被系统丢给第一个可聚焦项（分类列的「全部」），
                // 用户看到的就是"从日期按返回，跑到分类去了"。
                val pos = panelFocusPosBeforeEpg
                val top = panelFocusedTopBeforeEpg
                closeEpg { restorePanelScroll(pos, top) }
                return true
            }
            // 右键必须自己拦：节目单两块（日期列 / 节目列）都没写 nextFocusRight，
            // 交给系统做焦点搜索时从日期列按右键什么也不会发生 —— 表现就是
            // "节目单打开了，但进不去节目列，回看按钮永远点不到"。
            // 方向语义统一由 movePanelFocus 决定，这里只补一条右移。
            if (action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                movePanelFocus(+1)
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // 频道列表打开时：←→ 切分组，BACK 收起，↑↓ 交给列表自己
        if (panelVisible) {
            if (action == KeyEvent.ACTION_DOWN) {
                when (code) {
                    KeyEvent.KEYCODE_BACK -> {
                        closePanel(); return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        movePanelFocus(-1); return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        movePanelFocus(+1); return true
                    }
                }
            }
            return super.dispatchKeyEvent(event)
        }

        // 设置菜单打开时：按键全部交给菜单自己处理。
        //
        // 之前**没有这个分支**，于是菜单虽然显示出来了，
        // 上下键仍然被当成换台、OK 仍然去呼出 OSD、左键去开频道页，
        // 结果就是"右键能打开设置，但焦点选不中任何一项"。
        if (menuVisible) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (com.litv.tv.BuildConfig.DEBUG) android.util.Log.i("LITV", "菜单按键 code=$code subVis=${subMenu?.visibility} rowsActive=$rowsActive")
                when {
                    code == KeyEvent.KEYCODE_BACK -> {
                        // 二级开着先收二级，再收菜单
                        if (rowsActive) { setRowsFocusable(false); subMenuOwner?.requestFocus() }
                        else closeSettingsMenu()
                        return true
                    }
                    // 左键进入左边的选项列。必须在 Activity 这一层拦：
                    // 挂在控件上的 OnKeyListener 收不到——DOWN 会先被这里的分发拿走。
                    code == KeyEvent.KEYCODE_DPAD_LEFT &&
                        subMenu?.visibility == View.VISIBLE && !rowsActive -> {
                        enterSub(); return true
                    }
                    // 右键从选项列退回一级菜单
                    code == KeyEvent.KEYCODE_DPAD_RIGHT && rowsActive -> {
                        exitSub(); return true
                    }
                }
            }
            return super.dispatchKeyEvent(event)
        }

        // 回看 / 时移：方向键语义与直播不同。
        //
        // 直播里 ← 是频道页、→ 是设置；回看里这两个键必须变成快退/快进。
        // 否则用户看回看时按 ← 蹦出来的是频道列表，而「往前 10 秒」这个
        // 最基本的需求反而没有入口。设置菜单改由 MENU 键进。
        if (replayWindow != null) {
            if (action == KeyEvent.ACTION_DOWN) {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        seekReplay(-ReplaySteps.KEY_STEP_MS); return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        seekReplay(+ReplaySteps.KEY_STEP_MS); return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> if (replayBarVisible) {
                        moveReplayFocus(-1); return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> if (replayBarVisible) {
                        moveReplayFocus(+1); return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        // 控制条收起时 OK = 重新显示；显示时 OK = 执行焦点按钮
                        if (!replayBarVisible || !clickFocusedReplayButton()) showReplayBar()
                        return true
                    }
                    KeyEvent.KEYCODE_MENU -> {
                        toggleSettingsMenu(); return true
                    }
                    KeyEvent.KEYCODE_BACK -> {
                        // BACK = 退出回看、回直播。这是"退出回看"唯一的明确入口；
                        // 原来写的是"先收条、再按一次才退出"，用户按一下就以为没反应。
                        backToLive("已退出回看，回到直播")
                        return true
                    }
                }
            } else if (action == KeyEvent.ACTION_UP &&
                (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)
            ) {
                // 抬起也吞掉，避免松手时落到直播分支上
                return true
            }
        }

        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (action == KeyEvent.ACTION_DOWN) {
                    switchReason = "遥控上键"
                    switchBy(-1)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (action == KeyEvent.ACTION_DOWN) {
                    switchReason = "遥控下键"
                    switchBy(+1)
                }
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (action == KeyEvent.ACTION_DOWN) {
                    switchReason = "遥控频道加"
                    switchBy(-1)
                }
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (action == KeyEvent.ACTION_DOWN) {
                    switchReason = "遥控频道减"
                    switchBy(+1)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                // 左键 = 频道页（分类 → 频道 → 节目单都在这个面板里）
                if (action == KeyEvent.ACTION_DOWN) openPanel()
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                // 右键 = 设置菜单。
                //
                // 原来右键打开的是独立的节目单面板，但按电视的通用习惯
                // （也是用户明确要求）：左=频道页、右=设置、OK=OSD。
                // 节目单不再单独占一个方向键——频道面板里已经有节目单列，
                // 而且从那里看节目单更符合「选台→看这个台播什么」的路径。
                if (action == KeyEvent.ACTION_DOWN) toggleSettingsMenu()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (action == KeyEvent.ACTION_DOWN) {
                    okDownTime = System.currentTimeMillis()
                    main.postDelayed(longPressRunnable, 800)
                } else {
                    main.removeCallbacks(longPressRunnable)
                    if (System.currentTimeMillis() - okDownTime < 800) toggleOsd()
                }
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                // 规范：Menu 键呼出/隐藏右侧设置菜单
                if (action == KeyEvent.ACTION_DOWN) toggleSettingsMenu()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (action == KeyEvent.ACTION_DOWN) {
                    when {
                        osdVisible -> hideOsd()
                        menuVisible -> closeSettingsMenu()
                        panelVisible -> closePanel()
                        // 二次确认：直接退出太容易误触（遥控器返回键和方向键挨着）
                        System.currentTimeMillis() - lastBackAt < 2000 -> finish()
                        else -> {
                            lastBackAt = System.currentTimeMillis()
                            toastTip("再按一次返回退出")
                        }
                    }
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * 长按 OK。
     *
     * 原来这里弹一个独立的「选择线路」弹窗，但设置菜单第一项已经是「线路选择」
     * （openLinePicker，内嵌子面板）——同一件事两套实现，长按这个还关不掉。
     * 现在统一走设置菜单那条，这里不再重复。
     */
    private fun onLongPressOk() = Unit

    // ---------------------------------------------------------------- PlayerManager 回调

    override fun onEngineChanged(kind: EngineKind) {
        // 按实际选中的内核切换渲染目标。
        //
        // Exo 用 media3 的 PlayerView（它自己管 Surface）；
        // VLC / mpv 用外部 Surface（TextureView / SurfaceView）。
        // PlayerView 在布局里 z 序最高，给 VLC / mpv 时不隐藏就会盖住画面。
        activeEngine = kind
        // ★ 电视端也不再给 VLC 传 VLCVideoLayout（2026-11-17，与手机端同一处改动）。
        //
        // 真机实测：只要用 VLCVideoLayout，librtcp 就接管内层 `surface_video` 的尺寸，
        // 在 1220×686 的框里算出 686×386（把容器高度当宽度做方窗），画面只占 56%，
        // 而且我们用 MATCH_PARENT 压回去也只生效一帧，下一帧就被它写回。
        //
        // 现在统一走布局里那个普通渲染目标（SurfaceView / TextureView，按设置），
        // VLC 走 `setVideoSurface` + `attachViews()`，不接管内层尺寸。
        // 手机端已按同样方式改完并真机验证（displayFrame 1220×686，内容占 99.92%）。
        val isVlc = kind == EngineKind.VLC
        player.attachVideoLayout(null)
        val useTex = app.prefs.renderView == "texture"
        findViewById<android.view.View>(R.id.vlcLayout)?.visibility = View.GONE
        surface.visibility = if (useTex) View.INVISIBLE else View.VISIBLE
        findViewById<android.view.View>(R.id.surfaceTex)?.visibility =
            if (useTex) View.VISIBLE else View.GONE
        // ★ 两种内核都要把比例清回「自动」，不能只清 Exo。
        //   · Exo：清掉后等它自己的 onVideoSizeChanged 重新给值；
        //   · VLC：VLC 在 Surface **内部**按比例 letterbox，容器必须铺满（比例 0）。
        //   只清 Exo 不清 VLC 的话，切到 VLC 会沿用 Exo 留下的比例 —— 电视那块 2.24:1
        //   的画面里容器被缩成 16:9 并偏离中心，就是"换了 VLC 画面位置不对"。
        //   （同类坑见 AGENTS §6：AspectRatioFrameLayout 设了比例会缩自己）
        runCatching {
            videoAspect.setAspectRatio(0f)
            videoAspect.requestLayout()
        }
        if (isVlc) {
            // 切到 VLC 后窗口尺寸按当前容器同步一次，保证 vout 按新尺寸出画
            runCatching { player.resyncWindow() }
        }
    }

    override fun onPrepared(width: Int, height: Int) {
        // 内核已接管媒体（还没出画面）：会话从「取址」进入「等首帧」。
        session.onEngineStarted()
    }


    /**
     * 本次换台的转场方向：+1 = 旧画面向上滑走（切到下一个台），
     * -1 = 向下滑走（上一个台），0 = 只淡出（点列表、数字键、恢复播放等没有方向感的路径）。
     *
     * 为什么靠「旧画面滑走」而不是「新画面滑入」：画面是 SurfaceView，
     * 内容由播放器直接往硬件层画，**没法给它做 View 动画**。
     * 能动的只有盖在上面的这张快照 —— 它滑走、下面已经在播的新画面露出来，
     * 观感就是翻页。
     */
    private var slideDir = 0f

    /**
     * 下一次换台的转场方向，由 [switchBy] 写入、[playChannel] 在开头取走。
     *
     * 分两个字段是因为换台入口不止 switchBy：点列表、数字键跳台、恢复播放、
     * 失败重试都会调 playChannel。只有 switchBy 有方向，其余都该是「只淡出」。
     * 用一个字段的话，上一次的方向会残留到这些路径上（表现为"点个台莫名往上滑"）。
     */
    private var pendingSlideDir = 0f

    /**
     * 换台转场幕布：从切换方向滑进来盖住屏幕。
     *
     * 为什么是"幕布扫过"而不是"旧画面滑走"：这台电视的视频走独立硬件层，
     * screencap / MediaProjection / PixelCopy 三种软件抓帧全都拿不到画面
     * （只有厂商 screencontrol 硬件回采能拿，那要 root）。没有那一帧静止图，
     * 就没有可动的旧画面，只能动一层叠在上面的 View。
     *
     * 新画面出来时由 [endCurtain] 接着朝同方向滑走，观感即"翻了一页"。
     */


    private fun startCurtain() {
        if (!::curtain.isInitialized) return
        val h = resources.displayMetrics.heightPixels.toFloat()
        // slideDir 在 playChannel 开头已经被取走；没有方向（点列表/数字键）时按"下一个"处理
        curtainDir = if (slideDir == 0f) 1f else slideDir
        curtain.animate().cancel()
        curtain.translationY = curtainDir * h
        curtain.visibility = View.VISIBLE
        curtain.animate()
            .translationY(0f)
            .setDuration(140L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        // 兜底：新台起播失败时不会收到 onFirstFrame，幕布会一直盖着。
        // 到点自动撤，最多黑这么久。
        main.removeCallbacks(curtainTimeout)
        main.postDelayed(curtainTimeout, CURTAIN_TIMEOUT_MS)
    }

    private fun endCurtain() {
        if (!::curtain.isInitialized || curtain.visibility != View.VISIBLE) return
        main.removeCallbacks(curtainTimeout)
        val h = resources.displayMetrics.heightPixels.toFloat()
        curtain.animate().cancel()
        curtain.animate()
            .translationY(-curtainDir * h)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                curtain.visibility = View.GONE
                curtain.translationY = 0f
            }
            .start()
    }


    /** 拿一张尺寸匹配的复用位图；尺寸变了才重建。 */
    private fun obtainSnapshotBitmap(w: Int, h: Int): android.graphics.Bitmap? {
        val cur = snapshotBitmap
        if (cur != null && cur.width == w && cur.height == h && !cur.isRecycled) return cur
        cur?.recycle()
        return runCatching {
            android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        }.getOrNull()?.also { snapshotBitmap = it }
    }

    private val unfreezeTimeout = Runnable {
        Log.w(TAG, "冻结帧超时，强制解除")
        unfreezeFrame()
    }

    /**
     * 撤帧轮询。
     *
     * 为什么不用 onPlaying / onFirstFrame 就够：这两个回调在起播预算耗尽
     * （budgetExpired）时会被直接丢掉，冻结帧就永远撤不掉，画面停住。
     * 这里每 150ms 看一眼：播放器真的在播 -> 立刻撤；最多等 5 秒。
     */
    private val unfreezePoll = object : Runnable {
        private var ticks = 0
        override fun run() {
            if (!::snapshot.isInitialized || snapshot.visibility != View.VISIBLE) return
            if (player.isPlaying) {
                unfreezeFrame()
                return
            }
            // 2.5 秒还没出画（约 17 跳）：说明这路流起播慢。
            // 冻结帧继续盖着会像"死机"，这时换成转圈，至少看得出在动。
            if (ticks == 17) {
                unfreezeFrame()
                main.removeCallbacks(showLoadingRunnable)
                main.post(showLoadingRunnable)
            }
            if (ticks++ > 33) {
                unfreezeFrame()
                return
            }
            main.postDelayed(this, 150)
        }
    }


    /**
     * 换台后重新挂一次 Surface。
     *
     * 实测：切台瞬间会打出
     *   SurfaceUtils: disconnecting from surface, reason disconnectFromSurface
     * 之后新流虽然选了新的解码器，画面却一直是旧的最后一帧——因为 Surface
     * 断了没再接上。复用了播放器实例时 surfaceCreated 不会重新触发，
     * 所以必须在这里显式补挂。
     */


    /** 频道列里"焦点实际停在哪一项"对应的台。直接问 RecyclerView，不依赖回调是否及时。 */
    private fun focusedPanelChannelId(): Long {
        if (!::panelList.isInitialized) return 0L
        val f = recyclerChildOf(panelList, panelList.focusedChild) ?: return 0L
        val pos = panelList.getChildAdapterPosition(f)
        if (pos == androidx.recyclerview.widget.RecyclerView.NO_POSITION) return 0L
        return channels.getOrNull(pos)?.id ?: 0L
    }

    /** 把焦点放回频道列里指定台的那一项（找不到就用当前播放的台）。 */
    /**
     * 从节目单回到频道列。
     *
     * 不重新按"正在播的台"定位——那个台可能离用户浏览的位置很远，
     * 一回去列表就被划走了。这里直接回到进节目单之前的那一项。
     */
    private fun backToPanelList() {
        restorePanelScroll(panelFocusPosBeforeEpg, panelFocusedTopBeforeEpg)
    }

    /** 还原频道列的滚动位置并聚焦指定项。 */
    private fun restorePanelScroll(pos: Int, top: Int) {
        val lm = panelList.layoutManager as? LinearLayoutManager
        // ★ 同步还原，不 post：closeEpg() 会让面板重新布局，如果还原放到下一帧，
        // 中间会有一帧是"错位"的画面 —— 看到的就是"返回时闪一下"。
        if (lm != null && pos in 0 until channels.size) {
            lm.scrollToPositionWithOffset(pos, top)
            val vh = panelList.findViewHolderForAdapterPosition(pos)
            if (vh != null) {
                vh.itemView.requestFocus()
            } else {
                panelList.post { panelList.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() }
            }
        } else {
            panelList.post { panelList.requestFocus() }
        }
        Log.i(TAG, "回列表: pos=$pos top=$top")
    }

    private fun focusPanelChannel(channelId: Long) {
        // 优先用传入的（面板最后聚焦的台）；都没有才退回正在播的台。
        val id = channelId.takeIf { it > 0 }
            ?: panelLastFocusId.takeIf { it > 0 }
            ?: (current?.id ?: 0L)
        val pos = channels.indexOfFirst { it.id == id }.let { if (it >= 0) it else 0 }
        panelList.post {
            val vh = panelList.findViewHolderForAdapterPosition(pos)
            if (vh != null) vh.itemView.requestFocus() else panelList.scrollToPosition(pos)
        }
    }


    /**
     * 统一的频道列提交：先记下"焦点停在哪一项"，提交后再放回去。
     *
     * 凡是面板重载/切分组都会走 notifyDataSetChanged，焦点会被系统清掉；
     * 各自补一次很容易漏（静默重载就因为漏了导致"隔很久开面板焦点消失"）。
     * 这里收口成一个入口。
     */
    /**
     * 用**本地节目单**重算列表行的「正在播什么 + 进度条」。
     *
     * 节目单是客户端自己下载 xmltv 并解析缓存的（服务端只下发地址），
     * 所以列表里的节目信息不该依赖服务端的 `now` 字段 —— 那个字段一空，
     * 整列就会既没有节目名也没有进度条（真机上就是这么丢的）。
     * 服务端数据只在本地节目单还没解析好时兜底。
     */
    private fun rebuildNowMap() {
        if (!app.epg.ready) return
        val nowSec = System.currentTimeMillis() / 1000
        val fresh = HashMap<Long, com.litv.tv.data.NowPlaying>()
        for (ch in allChannels) {
            val epgId = epgIdOf(ch)
            if (epgId.isBlank()) continue
            val props = app.epg.programsFor(epgId) ?: continue
            val cur = props.firstOrNull { nowSec >= it.start && nowSec < it.end } ?: continue
            fresh[ch.id] = com.litv.tv.data.NowPlaying(
                channelId = ch.id,
                title = cur.title,
                start = cur.start,
                end = cur.end,
            )
        }
        if (fresh.isEmpty()) return
        nowMap.clear()
        nowMap.putAll(fresh)
        // 按频道号对齐后同步给适配器（它拿的是同一份 Map 引用，这里只需重算）
    }

    private fun submitPanelList(list: List<Channel>) {
        // 只有焦点本来就在频道列时才恢复；焦点在分类列（正在挑分组）就别动它，
        // 否则每选一次分类，焦点就被搬到频道列 —— 用户看到的是"焦点乱飘"。
        val focusInList = panelVisible && panelList.hasFocus()
        val keep = if (focusInList) focusedPanelChannelId().takeIf { it > 0 } else null
        rebuildNowMap()
        panelAdapter.submit(list, nowMap)
        if (focusInList) {
            val id = keep ?: current?.id ?: 0L
            if (id > 0) main.post { focusPanelChannel(id) }
        }
    }

    private fun startUnfreezePoll() {
        main.removeCallbacks(unfreezePoll)
        main.postDelayed(unfreezePoll, 150)
    }

    /**
     * 冻结当前画面，换台期间一直显示它。
     *
     * 布局里一直有 @id/snapshot 这个 ImageView，之前代码从没用过，
     * 换台靠的是纯色幕布，用户看到的就是"黑一下"。
     *
     * 只在**真的渲染过画面**时才冻结：否则可能把黑屏或转圈冻下来。
     */
    private fun freezeFrame() {
        if (!::snapshot.isInitialized || !hasRenderedFrame) return
        try {
            if (::surfaceTex.isInitialized && surfaceTex.isAvailable
                && surfaceTex.width > 0 && surfaceTex.height > 0
            ) {
                val bmp = surfaceTex.getBitmap(surfaceTex.width, surfaceTex.height)
                if (bmp != null) {
                    snapshot.setImageBitmap(bmp)
                    snapshot.visibility = View.VISIBLE
                    startUnfreezePoll()
                    return
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N
                && ::surface.isInitialized && surface.width > 0 && surface.height > 0
            ) {
                val bmp = obtainSnapshotBitmap(surface.width, surface.height) ?: return
                android.view.PixelCopy.request(
                    surface, bmp,
                    { result ->
                        if (result == android.view.PixelCopy.SUCCESS) {
                            main.post {
                                snapshot.setImageBitmap(bmp)
                                snapshot.visibility = View.VISIBLE
                                main.removeCallbacks(unfreezeTimeout)
                                main.postDelayed(unfreezeTimeout, 4000)
                            }
                        }
                    },
                    android.os.Handler(android.os.Looper.getMainLooper()),
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "冻结当前帧失败：${t.javaClass.simpleName}")
        }
    }

    /** 新画面出来（或超时）后把冻结帧淡出。 */
    private fun unfreezeFrame() {
        main.removeCallbacks(unfreezeTimeout)
        if (!::snapshot.isInitialized) return
        if (snapshot.visibility != View.VISIBLE) return
        snapshot.animate().alpha(0f).setDuration(160).withEndAction {
            snapshot.visibility = View.GONE
            snapshot.alpha = 1f
            snapshot.setImageDrawable(null)
        }.start()
    }

    private val curtainTimeout = Runnable {
        Log.w(TAG, "转场幕布等不到首帧，自动撤掉")
        endCurtain()
    }

    /**
     * 首帧信号有两条来源（Exo 的 `onFirstFrame`、VLC 走的 `onPlaying`），
     * 只让会话记一次，避免第二条把「播放中」判成非法迁移刷日志。
     */
    private fun markFirstFrame() {
        if (session.state != SessionState.Playing) session.onFirstFrame()
    }

    override fun onFirstFrame() {
        // 会话记账：首帧到了才算真的在播（VLC 不发这条，靠 onPlaying 兜）。
        markFirstFrame()
        // 起播计时与观看窗口都从"真正看到画面"开始算 —— 转圈的那几十秒不算观看时长，
        // 否则 rebuffer ratio 的分母会被拉大、显得卡顿率更低（自欺欺人）。
        hasRenderedFrame = true
        unfreezeFrame()
        if (watchStartAt == 0L) watchStartAt = System.currentTimeMillis()
        // 新画面已经画出来了，把转场幕布朝同方向擦走。
        // 幕布在下面（视频之上、OSD 之下），擦走的过程就是"翻页"。
        endCurtain()
        // 冷启动开屏层要等到**真的画出第一帧**才撤。
        // 之前挂在 onPlaying 上，但那一刻画面往往还是黑的，撤了就是黑屏。
        hideSplashOverlay()

        // 换台方向用完即弃，别残留到下一次
        slideDir = 0f
    }

    override fun onPlaying() {
        hasRenderedFrame = true
        // VLC 不发 onFirstFrame，onPlaying 是它的等价信号；已记账时不再重复。
        markFirstFrame()
        prefetchNeighbours()
        // VLC 永远不发 onFirstFrame，而启动画面只在 onFirstFrame 里撤，
        // 另一条路是 12 秒兜底超时——所以 VLC 下声音早出来了、画面也在播，
        // 启动画面却要等满 12 秒。这里延 1.2 秒撤（留时间让 vout 出帧）。
        main.removeCallbacks(splashOnPlaying)
        main.postDelayed(splashOnPlaying, 1_200)
        // onPlaying 比 onFirstFrame 可靠得多（首帧回调在起播预算耗尽时会被丢掉），
        // 这里也撤一次冻结帧，避免画面停在旧帧。
        unfreezeFrame()
        hideLoading()
        // 重试/换线路成功后必须把错误卡片收掉，否则它会一直盖在画面上。
        playFailedPending = false
        switchTip.visibility = View.GONE
        // 转场幕布不在这里撤：onPlaying 时画面往往还是黑的，
        // 等 onFirstFrame 真正画出第一帧再擦走（见 endCurtain）。

        // 上报起播耗时（只报第一次出画面，重连不重复计）
        if (startAt > 0) {
            val ms = (System.currentTimeMillis() - startAt).toInt()
            startAt = 0
            current?.let { app.api.reportStats(it.id, "start", ms) }
        }
    }

    override fun onError(message: String) {
        hideLoading()

        // 回看失败不走进直播那套「换线路 / 重试直连」：
        // 内置源回看只有「本地代理直连央视频 playback CDN」这一条链路，没有可换的线路；
        // 留在「播放出错 · 按 OK 重试」上，用户按一次还是同一个死地址，只会更困惑。
        // 这里直接说人话并退回直播，同时记一笔冷却，10 分钟内不再画这个台的回看角标。
        if (replayWindow != null) {
            Log.w(TAG, "回看起播失败，退回直播（详情见上方引擎日志）")
            noteReplayFailure("起播失败")
            backToLive("回看暂时不可用，已回到直播")
            return
        }

        // 恢复顺序（真机事故后调整过）：
        //   ① 先换同一台的下一条线路 ② 再考虑重试直连 ③ 都不行才提示
        //
        // 为什么把"换线路"提到最前面：源里同一个台常有多条线路
        // （如 cctv1-MCP / cctv1-AV3A），一条坏不代表别的坏。
        // 以前是先重试直连、重试同一条坏线路 —— 那条线路本身有问题时，
        // 重试多少次都一样，用户看到的就是"突然失败，然后一直不播"。
        // 换线路是异步的：有下一条就切过去，一条都没有才继续往下走。
        if (tryNextStreamLine(message) { onErrorNoStreamLeft(message) }) return
    }

    /** [onError] 在「这个台没有别的线路可换」之后的处理。 */
    private fun onErrorNoStreamLeft(message: String) {
        // 没有其它线路可换 → 才按直连失败处理（静默重试 / 底部提示）。
        // 线路刚才已经在 onError 里试过一轮了，这里直接进重试，
        // 不要再调 handleDirectFailure（那会重复问一次线路列表）。
        if (currentPlayMode == "direct") {
            current?.let { directBrokenChannels += it.id }
            Log.w(TAG, "直连失败（内核层）: $message")
            current?.let { directFailureAfterStreams(it, message) }
            return
        }
        // 走到这里才是真正放弃：上报 error，让服务端能区分"起播失败"与"卡顿"。
        current?.let {
            app.api.reportStats(
                it.id, "error", 0, message,
                watchMs = watchedMsNow(), path = currentPlayKind, engine = player.engineKey(),
            )
        }
        // 不自动弹层：只在底部留一行提示，用户按 OK 才展开可操作面板。
        //
        // 真机反馈：「突然就弹出来」「影响观感」。盖住画面的弹层会打断观看，
        // 而多数失败用户只想让它自己再试一次，不想被问"你要重试还是中转"。
        switchTip.text = "播放出错 · 按 OK 重试"
        switchTip.visibility = View.VISIBLE
        playFailedPending = true
        hideSplashOverlay()
    }

    /**
     * 卡顿上报（QoE）。
     *
     * 这是**整个 App 里唯一**的 stall 数据来源：在它之前，客户端只上报过 `start`，
     * 服务端的 StallRate 与新增的 rebuffer_ratio 分子**恒为 0**——
     * 管理台会大大方方地显示"卡顿率 0%"，比没有数据更误导。
     *
     * @param frozenMs PlayerManager 判定"画面完全没动"的时长
     */
    override fun onStall(frozenMs: Int) {
        val ch = current ?: return
        app.api.reportStats(
            ch.id, "stall", 0, "frozen=${frozenMs}ms",
            stallMs = frozenMs,
            watchMs = watchedMsNow(),
            // path = 封装（ts/hls/remux），engine = 内核 key（exo/vlc/mpv/avs3）
            path = currentPlayKind,
            engine = player.engineKey(),
        )
    }

    /**
     * 本台已观看的**毫秒**数（从第一帧开始算）。未起播过返回 0。
     *
     * ★ 这里一度叫 `watchedSec()` 并返回 `(now - start) / 1000`，
     * 而字段名、服务端夹取（`maxDurationMs`）、`rebuffer_ratio` 的分母
     * 全都是毫秒 —— 于是分母小 1000 倍，60 秒看 3.2 秒卡顿会报成 5333%。
     * 单位规则只有一条，已收敛到 [WatchClock.watchedMs]（带单测）。
     */
    private fun watchedMsNow(): Int =
        WatchClock.watchedMs(watchStartAt, System.currentTimeMillis())

    /**
     * 离开页面时上报一次 stop（带 watch_ms）。
     *
     * 幂等：同一段观看只报一次；没起播过（watchStartAt == 0）不报，
     * 否则会往统计里灌一堆 0 秒的观看记录，把 rebuffer ratio 的分母拉偏。
     */
    private fun reportStopIfWatched() {
        if (reportedStop) return
        val ch = current ?: return
        if (watchStartAt <= 0L) return
        reportedStop = true
        app.api.reportStats(
            ch.id, "stop", 0, "",
            watchMs = watchedMsNow(), path = currentPlayKind, engine = player.engineKey(),
        )
    }

    /** 上一次播放实际用的模式（direct / relay），用于直连失败后改走中转 */
    private var currentPlayMode: String = ""
    /** 本次选台是否已经因为直连失败改走过中转 */
    private var relayRetried = false
    /** 这一次 play 请求强制走中转 */
    private var forceRelayOnce = false

    /**
     * 本次运行内直连不通的频道。
     *
     * 直连失败几乎都是"这台电视所在网络连不上这个源站"（TLS 被中断、CDN 限 IP、
     * DNS 不通），换内核修不好、重试也修不好，所以记住它、下次直接走中转。
     * 只放内存：重启后重新探一次是合理的（网络可能变了）；
     * 要跨启动记住需要落盘 + TTL，留到下一轮。
     */
    private val directBrokenChannels = mutableSetOf<Long>()

    /**
     * 播放失败、等用户按 OK 重试。
     *
     * 只是个标记，不带任何 UI：失败时底部留一行提示，按 OK 就地重试。
     * 不用弹层——弹层会抢遥控器焦点，导致用户换不了台。
     */
    private var playFailedPending = false

    /** 直连失败后自动静默重试的次数（换台重置）。 */
    private val DIRECT_RETRY_MAX = 2

    /**
     * 加载圈的延迟。
     *
     * 原来是 300ms，正常换台 1 秒内出画面，圈还没消失就先闪一下 ——
     * 观感比"黑一下"更糟（用户反馈过两次）。改成 3 秒：绝大多数换台
     * 根本看不到圈，只有真的卡住才提示"在加载"。
     */
    private val LOADING_DELAY_MS = 3_000L

    /** 转场幕布等首帧的上限。超时自动撤，避免起播失败时永久黑屏。 */
    private val CURTAIN_TIMEOUT_MS = 8_000L

    /**
     * 把直连失败的原始异常翻成一句人话。
     *
     * 电视上直接弹 SDK 的异常串（ERROR_CODE_IO_NETWORK_CONNECTION_FAILED:
     * javax.net.ssl.SSLHandshakeException ... Connection reset by peer）
     * 用户看不懂，还挡住画面；完整原因写 logcat 就够了。
     */
    private fun directFailureText(raw: String): String = when {
        raw.contains("handshake", true) || raw.contains("HandshakeException", true) ->
            "源站中断了 TLS 握手"
        raw.contains("reset by peer", true) -> "源站主动断开连接"
        raw.contains("refused", true) -> "源站拒绝连接"
        raw.contains("timeout", true) -> "源站响应超时"
        raw.contains("UnknownHost", true) || raw.contains("No address", true) -> "解析不到源站地址"
        else -> "连不上源站"
    }


    /**
     * 直连失败的统一出口（两条路径都走这里：PlayerManager.onDirectFailed 与 onError）。
     *
     * 策略在 [RelayDecision] 里，默认（用户没开自动中转）**不自动切**，
     * 而是把原因说清楚 + 给两个明确动作。
     *
     * @return true 表示已经接手（换了线路、已改走中转、或已给出提示），调用方别再往下报错
     */
    private fun handleDirectFailure(reason: String): Boolean {
        val ch = current ?: return false
        hideLoading()

        // ⓪ 先换线路，再重试，最后才提示。
        //
        // 直连失败绝大多数是「这条线路的问题」：同一个台往往挂着多条线路
        // （不同 CDN、不同协议、MCP 与原站混排），一条被运营商 RST 不代表别的也不行。
        // 以前这里直接原地重试同一条线路，用户看到的就是「明明有 10 条线路，
        // 却一直在这条上撞，最后弹一句连不上」。
        //
        // 换线路是异步的（要问服务端这个台还有哪几条），所以没有下一条时
        // 从回调里继续走 directFailureAfterStreams。
        tryNextStreamLine(reason) { directFailureAfterStreams(ch, reason) }
        return true
    }

    /**
     * [handleDirectFailure] 在「这个台没有别的线路可换」之后的处理。
     *
     * 顺序没变：先静默重试当前线路，重试用尽才给底部提示条 / 自动中转。
     */
    private fun directFailureAfterStreams(ch: Channel, reason: String) {
        // ① 先自己重试，不打扰用户。
        //
        // 直播源的直连失败绝大多数是瞬时的：握手被打断、DNS 刚换过、
        // 上游短暂抖动。以前第一下失败就弹一张盖住画面的卡片，
        // 用户看的好好的突然被打断 —— 这是最烦人的体验。
        // 现在先静默重试，只在底部用一行小字提示，画面不动。
        if (directRetryLeft > 0) {
            directRetryLeft--
            Log.i(TAG, "直连失败（${directFailureText(reason)}），静默重试，还剩 $directRetryLeft 次")
            switchTip.text = "重连中…"
            switchTip.visibility = View.VISIBLE
            main.postDelayed({
                // 期间用户可能已经换台了，代际号会拦住旧的重试。
                // forceRebuild：必须真的重建播放器，否则缓存命中会跳过 prepare，
                // 重试等于什么都不做（画面一直卡着）。
                current?.let { if (it.id == ch.id) playChannel(it, currentStreamId, forceRebuild = true) }
            }, 1200)
            return
        }

        // ② 重试用尽：给底部提示条（不遮画面），按 OK 才展开可操作面板。
        switchTip.text = "这条线路连不上（${directFailureText(reason)}）· 按 OK 重试"
        switchTip.visibility = View.VISIBLE
        playFailedPending = true
        hideSplashOverlay()

        when (RelayDecision.decide(
            autoRelay = app.prefs.autoRelay,
            directFailed = true,
            userTappedRelay = false,
        )) {
            RelayDecision.Action.USE_RELAY -> {
                // 只有用户自己在设置里打开了「直连失败时自动改用中转」才走这里
                relayRetried = true
                forceRelayOnce = true
                toastTip("直连不通（${directFailureText(reason)}），已自动改走中转")
                playChannel(ch, currentStreamId)
            }
            // 默认什么都不弹：底部提示条已经说明情况，按 OK 才展开可操作面板。
            RelayDecision.Action.SHOW_ERROR, RelayDecision.Action.RETRY_DIRECT -> Unit
        }
    }

    // 播放错误不再用弹层：弹层会抢遥控器焦点（用户换不了台），
    // 也盖住画面（"影响观感"）。失败只在底部留一行提示，按 OK 就地重试。
    // 相关代码已删除，不要加回来。


    /**
     * 直连失败的静默重试余额。
     *
     * 为什么要有：直播源直连失败绝大多数是瞬时的（握手被打断、上游抖动）。
     * 第一下失败就弹盖住画面的卡片，用户会炸——"看的好好的突然弹出来"。
     * 先自己重试两次，画面不中断、不弹层；两次都失败才给底部提示条。
     */
    private var directRetryLeft = DIRECT_RETRY_MAX

    /** 服务端频道列表指纹（bootstrap 时记下，心跳里比对） */
    private var knownChannelsVersion = ""

    /**
     * 服务端版本（bootstrap 的 `server.version`）。
     *
     * 用来判断「这个台的节目能不能回看」：内置源（央视频）由客户端本地代理直连回看 CDN，
     * 任何部署都有；其它源只能靠服务端时移接口，而边缘实例（`version=edge`）不提供该接口。
     * 以前不做判断，所有台的已播节目都画「回看」，点下去必然失败，
     * 失败提示又被展开的面板压住 —— 看到的就是"点了没反应"。
     */
    private var serverVersion = ""

    /** 上次拉列表的时间（毫秒）。打开面板时据此判断要不要先刷一次。 */
    private var lastListRefreshAt = 0L

    /**
     * 心跳带回频道指纹：变了就静默重载列表。
     *
     * 为什么不在重载时重新走 applyBootstrap：那个函数会重新解析"上次看的台"
     * 并可能触发自动播放，播放中调用会打断当前播放。这里只更新列表数据。
     */
    private fun onChannelsVersion(version: String) {
        if (version.isBlank() || version == knownChannelsVersion) return
        knownChannelsVersion = version
        Log.i(TAG, "频道列表有变化（$version），静默重载")
        refreshChannelsSilently()
    }

    /**
     * 只更新频道列表，不碰播放状态。
     *
     * 服务端启用了新频道 / 改了分组之后，用户按 ← 打开面板就能看到，
     * 不需要杀进程重进。
     */
    private fun refreshChannelsSilently() {
        app.api.bootstrap(
            onOk = { b ->
                if (b.channelsVersion.isNotBlank()) knownChannelsVersion = b.channelsVersion
                lastListRefreshAt = System.currentTimeMillis()
                allChannels = withBuiltin(b.channels)
                favoriteIds.clear()
                favoriteIds.addAll(b.favorites)
                groups = allChannels.map { it.group }.filter { it.isNotBlank() }.distinct()
                // 分组可能被改名/删掉了：当前选中的分组不存在就回到"全部"
                if (selGroup.isNotEmpty() && selGroup != "收藏" && !groups.contains(selGroup)) {
                    selGroup = ""
                }
                refreshCategories()
                applyChannelFilter()
                // channels 被重建过，index 必须按"当前正在播的台"重新定位，
                // 否则上下换台会跳到别的台。
                val curId = current?.id ?: 0
                index = channels.indexOfFirst { it.id == curId }.coerceAtLeast(0)
                // 静默重载会 notifyDataSetChanged，把面板里的焦点清掉。
                // 面板开着就把焦点放回原来的台——否则"隔很久再按左键开面板，
                // 焦点从频道列表消失了"（落焦点只轮询 1.5 秒，早结束了）。
                if (panelVisible) main.post { focusPanelChannel(curId) }
            },
            onErr = { /* 静默失败：下次心跳还会再试 */ },
        )
    }

    /** 当前正在播的线路 id，重试时要用 */
    private var currentStreamId: Long = 0

    /**
     * 取播放地址失败的重试计数。
     *
     * 唤醒/切网瞬间网络往往还没起来，`/tv/play` 会失败；以前直接弹「无法播放」
     * 然后黑屏。这里按 3 次 × 3 秒重试，期间显示「正在重新连接…」。
     */
    private var addrRetry = 0

    /** 正在等待网络恢复的回调（同一时刻只允许一个）。 */
    private var addrListener: ((Boolean) -> Unit)? = null


    /** 本次选台已经试过的线路，避免来回死循环 */
    private val triedStreams = mutableSetOf<Long>()
    private var triedForChannel: Long = 0

    /**
     * 自动换下一条线路。
     *
     * 返回 true 表示"已经在换线，先别显示错误"；false 表示当前没有频道，调用方自己处理。
     *
     * 「有没有下一条」只能异步问服务端，所以这里无法同步返回结果：
     * 有下一条就切过去播放；一条都没有（或者线路列表拉不到）时调 [onNone]，
     * 由调用方接着走"静默重试 → 提示条 / 自动中转"——不要在换线的地方直接判死，
     * 否则用户明明还有重试额度也会被跳过。
     */
    private fun tryNextStreamLine(reason: String, onNone: () -> Unit): Boolean {
        val ch = current ?: return false
        Log.i(TAG, "尝试换线路（原因：${directFailureText(reason)}），本台已试 ${triedStreams.size} 条")
        app.api.streams(ch.id,
            onOk = { list ->
                // 异步期间用户可能已经换台：旧回调不能把画面切回去。
                if (current?.id != ch.id) return@streams
                val next = list.firstOrNull { it.id !in triedStreams }
                if (next == null) {
                    onNone()
                    return@streams
                }
                toastTip("换线路重试：${next.label}")
                // 新线路重新给满静默重试额度：每条线路的失败互不牵连，
                // 否则第一条线路把额度耗光后，后面几条连重试机会都没有。
                directRetryLeft = DIRECT_RETRY_MAX
                // forceRebuild：换线路必须真的重建播放内核。
                // 否则旧线路的会话/缓冲还挂着，新地址的 prepare 可能被缓存跳过，
                // 表现就是"换了线路画面还是不动"。
                playChannel(ch, next.id, forceRebuild = true)
            },
            onErr = {
                // 拿不到线路列表不能卡住播放，按"没有可换线路"交回调用方。
                if (current?.id == ch.id) onNone()
            })
        return true
    }

    override fun onVideoSizeChanged(width: Int, height: Int, frameRate: Float) {
        applyContentFrameRate(frameRate)
        applyAspect(width, height)
    }

    /**
     * 画面比例：PlayerView 拿掉之后由这里负责。
     *
     * auto 用实际视频比例（未知时不动，避免 0 尺寸把画面算没），
     * 16:9 / 4:3 强制比例，fill 拉伸、zoom 裁切、其余留黑边。
     */
    private fun applyAspect(width: Int, height: Int) {
        if (!::videoAspect.isInitialized) return
        val mode = app.prefs.aspect
        val ratio = when (mode) {
            "16:9" -> 16f / 9f
            "4:3" -> 4f / 3f
            else -> if (width > 0 && height > 0) width.toFloat() / height.toFloat() else 0f
        }
        if (ratio > 0f) videoAspect.setAspectRatio(ratio)
        videoAspect.resizeMode = when (mode) {
            "fill" -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
            "zoom" -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    /**
     * 让屏幕刷新率跟随内容（帧率匹配）。
     *
     * 为什么需要：国内 IPTV 是 25fps（PAL）。25fps 在 60Hz 屏幕上必须做 2:3 pulldown
     * （有的帧显示 2 次、有的 3 次），节奏天然不匀 —— 实测合成层帧间隔有 45% 超过 45ms、
     * 最长 133ms，肉眼看就是"一顿一顿"。把屏幕切到 50Hz 后 25→50 是整数倍，每帧均匀显示 2 次，
     * 卡顿从原理上消失，而且**不增加任何解码/渲染开销**，对低端盒子最友好。
     *
     * 只在有对应模式时才切；没有 50Hz 的机器保持原样（什么都不做）。
     */
    private fun applyContentFrameRate(contentFps: Float) {
        if (android.os.Build.VERSION.SDK_INT < 23) return
        if (!app.prefs.frameRateMatch) return
        // HLS 常常不带帧率（-1）。国内 IPTV 以 25fps 为主，按 PAL 处理。
        val fps = if (contentFps > 1f) contentFps else 25f
        val target = when {
            fps in 23f..27f -> 50f
            fps in 45f..52f -> 50f
            fps in 28f..32f -> 60f
            fps in 56f..62f -> 60f
            else -> return
        }
        val wm = getSystemService(android.content.Context.WINDOW_SERVICE)
            as? android.view.WindowManager ?: return
        val display = wm.defaultDisplay ?: return
        val cur = display.mode ?: return
        if (android.os.Build.VERSION.SDK_INT < 23) return
        val candidates = display.supportedModes.filter {
            it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight
        }
        val best = candidates.minByOrNull { kotlin.math.abs(it.refreshRate - target) } ?: return
        if (kotlin.math.abs(best.refreshRate - target) > 1f) {
            Log.i(TAG, "帧率匹配: 没有 ${target.toInt()}Hz 模式，保持 ${cur.refreshRate.toInt()}Hz")
            return
        }
        if (best.modeId == cur.modeId) {
            Log.i(TAG, "帧率匹配: 已在 ${cur.refreshRate.toInt()}Hz（内容 ${fps}fps）")
            return
        }
        runCatching {
            val attrs = window.attributes
            attrs.preferredDisplayModeId = best.modeId
            window.attributes = attrs
            Log.i(TAG, "帧率匹配: ${cur.refreshRate.toInt()}Hz -> ${best.refreshRate.toInt()}Hz（内容 ${fps}fps）")
        }.onFailure { Log.w(TAG, "帧率匹配失败: ${it.javaClass.simpleName}") }
    }

    // ---------------------------------------------------------------- 生命周期

    /**
     * 退后台超过这个秒数就不再续播，直接重建播放器。
     *
     * 2 秒的依据：pause() 之后硬件解码器经常再也出不了帧，resume() 会变成
     * 「已起播、无画面」，要等 5 秒无帧看门狗换软解才恢复。重建约 1 秒，
     * 比黑 5 秒等降级快。
     */
    private val resumeMaxBgSec = 2L

    /** 上一次**真正**暂停的时刻（ms）；0 = 没有在后台暂停过。 */
    private var pausedAtMs = 0L

    /**
     * 从后台回来：短时续播，长时重播。
     *
     * pause() 只是挂起引擎，地址和播放位置都冻在退后台那一刻。后台待久了，
     * 直连模式的源站地址会过期、直播窗口也会滑走，回来接着播就是拿失效地址
     * 去请求窗口外的分片——Exo 失败 → VLC 拿同一地址再失败 → mpv 不可用 →
     * 36 秒预算烧完 → 黑屏「起播超时」。
     *
     * 重建必须带 forceRebuild：否则缓存命中会跳过 prepare，等于什么都没做。
     */
    private fun resumeOrRebuildAfterBackground() {
        // 同手机端：resume 只 resume，不重建（见 PhoneHomeActivity 里的说明）。
        if (!::player.isInitialized) return
        pausedAtMs = 0L
        val ch = current ?: return
        if (ch.id != player.playingChannelId) {
            // 后台期间换了台：播放器里还是旧台，**不能** resume()（会把旧台拉起来）。
            // 但 onPause 置上的「用户暂停」标记必须现在清掉 —— 否则接下来由
            // 网络回调触发的 play() 会带着它起播，帧判据 / 位置看门狗 / onEnded
            // 重连三处永久短路，而且日志里一条都没有（这就是「卡住不自愈」）。
            Log.i(TAG, "回前台：当前台 ${ch.id} 与播放器 ${player.playingChannelId} 不一致，跳过续播")
            player.onForegroundPendingStart()
            return
        }
        // 不在 onResume 里重建：那一刻 Surface 可能还没就绪，
        // VLC 会无 vout 起播（音频时钟异常 → 电音），而且 surfaceCreated
        // 可能再触发一次 → 两个播放器同时出声。
        // VLC 的重建改到 surfaceCreated 里做（Surface 真正就绪时）。
        runCatching { session.resume() }
    }

    override fun onResume() {
        // 前台播放中：保持常亮
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onResume()
        // 从后台回来先看是否跨天：盒子上没人会主动重启 App
        checkEpgDayRollover()
        // 离开前台的时长要在 resumeOrRebuildAfterBackground() 之前取 ——
        // 那个方法会把 pausedAtMs 清零。
        val awayMsBeforeResume =
            if (pausedAtMs > 0L) System.currentTimeMillis() - pausedAtMs else 0L
        // 渲染目标可见性按设置补一次。
        // 布局里 surface / vlcLayout 默认都是 gone，只在 onEngineChanged 里才被打开；
        // 而冷启动时引擎没有"变化"，回调不触发 → 没人打开 → VLC 拿不到 Surface、
        // 画面永远不出来（手机端早就踩过这个，这里补上同样的一步）。
        runCatching {
            val useTex = app.prefs.renderView == "texture"
            findViewById<android.view.View>(R.id.vlcLayout)?.visibility = View.GONE
            if (::surface.isInitialized) {
                surface.visibility = if (useTex) View.INVISIBLE else View.VISIBLE
            }
            findViewById<android.view.View>(R.id.surfaceTex)?.visibility =
                if (useTex) View.VISIBLE else View.GONE
        }
        // 每次回到前台都重新交一次 Surface。
        // surfaceCreated 只在 Surface 真正重建时才回调；如果它已经回调过、
        // 而 PlayerManager 手里的 surface 被 onSurfaceDestroyed 清空过，
        // 起播就会一直挂在「等 Surface 到来」上（电视上就是黑屏不动）。
        //
        // 交两次：立刻一次，600ms 后再补一次。
        // 为什么补：息屏唤醒时 Surface 的创建可能晚于 onResume，
        // 而且个别 ROM 上 surfaceCreated 干脆不回调 ——
        // PlayerManager.onHostResumed() 在没有 Surface 时会挂起等待，
        // 若一直没人交，挂起就变成永久黑屏。
        val rehandSurface = {
            if (::surface.isInitialized) {
                val sv = surface.holder.surface
                if (sv != null && sv.isValid) {
                    player.attach(sv, findViewById(android.R.id.content))
                }
            }
        }
        rehandSurface()
        main.postDelayed({ rehandSurface() }, 600)
        resumeOrRebuildAfterBackground()
        // 息屏/开屏救 VLC 的黑屏（判定与兜底都在 PlayerManager.onHostResumed 里，
        // 电视端与手机端共用同一份逻辑，避免两端修得不一致）。
        //
        // 为什么必须单独做一次：VlcEngine.attach() 里有
        //   if (surface === attachedSurface) return
        // 用来防"重复 setVideoSurface 把 vout 搞坏"。但息屏唤醒时
        // SurfaceView 的 Surface **对象还是同一个**、isValid 也还是 true，
        // 而底层缓冲区已被系统回收 —— 短路成立、什么都不做，
        // 于是音频照常在放、画面永远黑。
        //
        // awayMs 必须在 resumeOrRebuildAfterBackground() **之前**取，
        // 那个方法会把 pausedAtMs 清零。
        player.onHostResumed(awayMsBeforeResume)
        // 接管遥控指令：手机发来的按键直接走本页原有的按键逻辑
        app.remote.onCommand = { cmd -> main.post { RemoteKeys.handle(this, cmd) } }
        app.remote.connect()
    }

    override fun onPause() {
        super.onPause()
        // 离开前台：解除常亮，允许系统息屏；同时暂停播放（下面一行）
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pausedAtMs = System.currentTimeMillis()
        // 回看时时间码是按墙钟推的，播放被暂停了就必须同时停表，
        // 否则退后台十分钟回来控制条会显示"已经播到十分钟后"。
        if (replayWindow != null) {
            replayHead?.pause(now())
            replayPaused = true
            rbPlay.text = "继续"
        }
        session.pause()
        app.remote.onCommand = null
        // 跨端续播：离开时记下看到哪个台，别的设备打开就能"接着看"
        current?.let { app.api.saveProgress(it.id, 0) }
    }

    override fun onStop() {
        super.onStop()
        // 儿童锁：HOME 是系统级按键，应用拦不住，只能被退到后台后再把自己拉回来。
        // 放在 onStop 而不是 onPause：下拉通知栏、来电浮层也会走 onPause，
        // 那个位置抢前台会变成「只要一点别的就跳回来」，太粗暴。
        if (!lockActive() || isChangingConfigurations || isFinishing) return
        Log.i(TAG, "儿童锁：被退到后台，拉回前台")
        com.litv.tv.data.PlayLog.w(TAG, "儿童锁：被退到后台，拉回前台")
        main.postDelayed({
            if (lockActive() && !isFinishing) {
                runCatching {
                    startActivity(
                        android.content.Intent(this, PlayerActivity::class.java)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    )
                }
            }
        }, 500)
    }

    /** 每小时查一次跨天。电视盒子常年不关，只靠 onResume 不够。 */
    /** 面板开着时每 20 秒刷一次进度条（30~60 分钟的节目，20 秒粒度够用）。 */
    private val panelProgressTick = object : Runnable {
        override fun run() {
            if (!panelVisible) return
            // 先按本地节目单重算（节目可能已经换了），再刷新可见行的进度/标题
            rebuildNowMap()
            if (::panelAdapter.isInitialized) panelAdapter.tickProgress(panelList, nowMap)
            main.postDelayed(this, 20_000)
        }
    }

    private val dayRolloverTick = object : Runnable {
        override fun run() {
            checkEpgDayRollover()
            main.postDelayed(this, 60 * 60 * 1000L)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(dayRolloverTick)
        app.api.onAuthExpired = null
        // ★ 2026-11-25：网络状态监听必须摘掉。
        //
        // NetState 是**进程级单例**，listeners 是 CopyOnWriteArrayList；注册进去的
        // 闭包持有本 Activity + main Handler。以前 onDestroy 没移除，每进出一次
        // 播放页就泄漏一个 Activity（电视长期不关 App，攒几个就是 OOM），
        // 而且网络恢复时还会往已销毁的界面写 switchTip。
        addrListener?.let {
            com.litv.tv.data.NetState.removeListener(it)
            Log.i(TAG, "onDestroy：已移除网络状态监听")
        }
        addrListener = null
        // QoE：离开播放页时补一条 stop（带 watch_ms）。必须在清 Handler 之前调，
        // 因为它会走一次异步网络请求。
        reportStopIfWatched()
        main.removeCallbacksAndMessages(null)
        // 离开页面后到达的 /tv/play 回调一律作废，别再往已销毁的界面上写。
        playGate.invalidate()
        // 回看控制条：先停 ticker 再放播放器，避免销毁后还有回调往 View 上写
        clearReplay()
        session.release()
        // 下次进页面是新的观看，不该被上一次的 attempt 挡掉心跳
        heartbeatGate.reset()
        super.onDestroy()
    }

    companion object {
        /** Activity 共享的后台 IO 队列（进程生命周期，守护线程，空闲自动回收）。 */
        private val companionIo = java.util.concurrent.Executors.newCachedThreadPool { r ->
            Thread(r, "player-io").apply { isDaemon = true }
        }

        /** 取地址失败：网络恢复后最多重试几次、每次间隔多久。 */
        private const val ADDR_RETRY_MAX = 5
        private const val ADDR_RETRY_INTERVAL_MS = 5_000L

        /** 节目单面板在四列中的权重，必须与 activity_player.xml 的 layout_weight 相同。 */
        const val EPG_PANEL_WEIGHT = 464f
        /** 右侧留白：收起态独占总宽（和节目单同格的 796 = 340 + 456），展开态只留 340。 */
        const val GAP_WEIGHT_COLLAPSED = 796f
        const val GAP_WEIGHT_EXPANDED = 340f

        const val EXTRA_CHANNEL_ID = "channel_id"
        const val EXTRA_CHANNEL_NAME = "channel_name"
    }

    /** 分组窄竖条点击：在所有分组之间循环 */
    /**
     * 浮层里在列之间移动焦点：分组竖条 <-> 频道列表 <-> 节目单。
     *
     * 参考实现就是这么操作的。分组竖条本身可点，焦点落上去用上下切分组，
     * 左右负责跨列，比「左右键都拿来切分组」合理。
     */
    /**
     * 频道页焦点链：分类列 ↔ 频道列 ↔ 日期列 ↔ 节目列。
     *
     * 日期列是节目单的"选择器"，左键从节目列要回到它，不是直接跳回频道列。
     */
    /** 把焦点放到当前选中的分类行上（而不是列表第一项）。 */
    private fun focusSelectedGroup() {
        grpList.post {
            val pos = grpAdapter.selectedPosition()
            val vh = grpList.findViewHolderForAdapterPosition(pos)
            if (vh != null) vh.itemView.requestFocus() else grpList.requestFocus()
        }
    }

    /** 把焦点放到当前选中的源行上。 */
    private fun focusSelectedSource() {
        if (!::srcList.isInitialized) return
        srcList.post {
            val pos = srcAdapter.selectedPosition()
            val vh = srcList.findViewHolderForAdapterPosition(pos)
            if (vh != null) vh.itemView.requestFocus() else srcList.requestFocus()
        }
    }

    private fun movePanelFocus(dir: Int) {
        when {
            // 源列已经是最左，再按左键 = 关面板回到全屏。
            srcList.hasFocus() && dir < 0 -> closePanel()
            // 源列右键：进分组列，落在当前选中的分组上。
            srcList.hasFocus() && dir > 0 -> focusSelectedGroup()
            // 分组列左键：退回源列（不是关面板）。
            grpList.hasFocus() && dir < 0 -> focusSelectedSource()
            // 分类列右键：进频道列，并落在**当前正在播的那个台**上
            // （不在本分类里就落在第一项）。直接 requestFocus() 只会给列表首项，
            // 用户选完分类按右键会跑到第一个台，跟"进到这个分类"的预期不符。
            grpList.hasFocus() && dir > 0 -> {
                val id = current?.id ?: 0L
                if (id > 0 && channels.any { it.id == id }) focusPanelChannel(id)
                else {
                    val vh = panelList.findViewHolderForAdapterPosition(0)
                    if (vh != null) vh.itemView.requestFocus() else panelList.requestFocus()
                }
            }
            // 回分类列时聚焦"当前选中的那个分类"，不是第一个。
            // 直接 grpList.requestFocus() 会让 RecyclerView 把焦点给第一个子项，
            // 看起来就像"返回分类时又回到全部了"。
            panelList.hasFocus() && dir < 0 -> focusSelectedGroup()
            // 频道列右键：展开节目单，焦点落在日期选择器上
            panelList.hasFocus() && dir > 0 -> {
                expandEpgPanel()
                focusDayList()
            }
            // 节目单里不管是日期列还是节目列，按左键都直接回频道列。
            // 原来只判 epgDayList，焦点在节目列时左键只是退到日期列，
            // 用户以为"没回去"。
            (epgDayList.hasFocus() || epgList.hasFocus()) && dir < 0 -> backToPanelList()
            epgDayList.hasFocus() && dir > 0 -> focusEpgList()
            epgList.hasFocus() && dir < 0 -> focusDayList()
            epgList.hasFocus() && dir > 0 -> favBtn.requestFocus()
            favBtn.hasFocus() && dir < 0 -> epgList.requestFocus()
            // 兜底
            else -> if (dir > 0) panelList.requestFocus() else grpList.requestFocus()
        }
    }


    /** 按当前源+分组过滤，刷到频道列表 */
    private fun applyChannelFilter() {
        var list = when {
            selSource == 0L -> allChannels
            // 自建源：服务端分配的 id 是正数，但**客户端解析模式**下
            // M3uClient 造出来的 Channel 没带上 sourceId，默认是 0 —— 所以这里
            // 必须用 >= 0，否则「自建源」永远是空列表（真机反馈「自建源没有东西」）。
            // 内置源（央视频）用负数，不会混进来。
            selSource == SRC_SELF -> allChannels.filter { it.sourceId >= 0 }
            else -> allChannels.filter { it.sourceId == selSource }
        }
        list = when {
            selGroup == "收藏" -> list.filter { favoriteIds.contains(it.id) }
            selGroup.isNotEmpty() -> list.filter { it.group == selGroup }
            else -> list
        }
        // 必须写回 channels：切台、自动播放、上下一台全靠它。
        // 改成四列浮层时这里漏了赋值，导致 channels 永远为空、自动播放从不触发，
        // 表现就是黑屏转圈、服务端收不到 /tv/play。
        channels = list
        // 列表每次重刷都要按本地节目单重算「正在播 + 进度条」。
        // 这里原先直接 submit，绕过了重算 —— 打开面板走的就是这条路，
        // 所以列表里从来没有节目名和进度条。
        rebuildNowMap()
        panelAdapter.submit(list, nowMap)
        panelTitle.text = buildString {
            append(if (selSource == 0L) "全部频道" else (srcNames[selSource] ?: "频道"))
            if (selGroup.isNotEmpty()) append(" · ").append(selGroup)
            append("  ").append(list.size).append(" 个")
        }
        // C1：空列表不留白 —— 尤其是「收藏」分组，要告诉用户怎么把台加进来。
        val emptyHint = when {
            list.isNotEmpty() -> ""
            selGroup == "收藏" -> "还没有收藏的频道\n选中一个台，按「☆ 收藏」加入"
            selGroup.isNotEmpty() -> "这个分组里没有频道"
            else -> "没有可用频道，请先在管理台导入源"
        }
        panelEmpty.text = emptyHint
        panelEmpty.visibility = if (emptyHint.isEmpty()) View.GONE else View.VISIBLE
        // 收藏按钮的文字跟当前台的收藏状态走（★ / ☆），是 TV 上唯一的状态提示。
        updateFavButton()
    }

    /** 收藏按钮只反映"正在播 / 焦点所在"那个台的状态。 */
    private fun updateFavButton() {
        if (!::favBtn.isInitialized) return
        val pos = focusedChannelPosition()
        val ch = channels.getOrNull(pos) ?: current
        val fav = ch != null && favoriteIds.contains(ch.id)
        favBtn.text = if (fav) "★ 已收藏" else "☆ 收藏"
    }

    /**
     * 把任意焦点视图归到 RecyclerView 的直接子视图。
     *
     * findFocus() 返回的是**最深**的焦点视图（往往是行内的 TextView / LinearLayout），
     * 直接传给 getChildAdapterPosition 会抛
     * `ClassCastException: LinearLayout$LayoutParams cannot be cast to RecyclerView$LayoutParams`
     * ——实测点一下分类列就崩。
     */
    private fun recyclerChildOf(rv: RecyclerView, v: android.view.View?): android.view.View? {
        var cur = v
        while (cur != null && cur.parent !== rv) cur = cur.parent as? android.view.View
        return cur
    }

    /** 焦点所在的频道位置；焦点不在频道列时退回到正在播的台。 */
    private fun focusedChannelPosition(): Int {
        val child = recyclerChildOf(panelList, panelList.findFocus())
        if (child != null) {
            val p = panelList.getChildAdapterPosition(child)
            if (p != RecyclerView.NO_POSITION) return p
        }
        val playing = channels.indexOfFirst { it.id == current?.id }
        return if (playing >= 0) playing else 0
    }

    /** 面板里的「☆ 收藏」按钮：对焦点所在（或正在播）的台做收藏/取消。 */
    /**
     * 预取上下相邻频道的播放地址。
     *
     * 只请求签名地址（一个小 JSON），不拉流，不占带宽。
     * 结果进 Api 的内存缓存，按 ↑↓ 换台时省掉一次网络往返。
     */
    private fun prefetchNeighbours() {
        // 必须延后 + 可取消。
        // 实测快速连按 ↓ 时，每次 onPlaying 都去预取两个相邻台，
        // 五连按就是十来个小请求同时打同一个 host，把 OkHttp 的
        // maxRequestsPerHost 占满，真正要播的那个 /tv/play 反而排在后面——
        // 表现为"连按几下之后最后那个台要 12 秒才出画面"。
        // 所以：停稳 2 秒后再预取；期间再换台就取消。
        main.removeCallbacks(prefetchRunnable)
        main.postDelayed(prefetchRunnable, 2_000)
    }

    private val prefetchRunnable = Runnable {
        val n = channels.size
        if (n < 2 || index !in channels.indices) return@Runnable
        // 只在真的在播的时候预取
        if (!player.isPlaying) return@Runnable
        for (d in intArrayOf(1, -1)) {
            val k = ((index + d) % n + n) % n
            channels.getOrNull(k)?.let { app.api.prefetchPlay(it.id) }
        }
    }

    private fun toggleFavoriteOnFocused() {
        val ch = channels.getOrNull(focusedChannelPosition()) ?: current ?: return
        toggleFavorite(ch)
    }

    /** OSD 上的台名：收藏过的台带一个 ★，让用户随时知道"这个台我收了没有"。 */
    private fun osdNameText(ch: Channel): String =
        if (favoriteIds.contains(ch.id)) "${ch.name}  ★" else ch.name

    /**
     * 收藏 / 取消收藏。
     *
     * 与手机端 PhoneHomeActivity.toggleFavorite 同一形态：
     * 成功 → 本地立即更新（不等下次 bootstrap）+ 重算分组与列表 + 提示；
     * 失败 → **必须**有可见反馈，不能静默（用户按了没反应会以为功能坏了）。
     */
    private fun toggleFavorite(ch: Channel) {
        val on = !favoriteIds.contains(ch.id)
        app.api.favorite(ch.id, on,
            onOk = {
                if (on) favoriteIds.add(ch.id) else favoriteIds.remove(ch.id)
                // 收藏分组的内容、左侧计数、列表星标都要立刻变
                applyGroupFilter()
                // 重提交会清掉焦点，长按完必须把焦点还给同一个台，
                // 否则用户按完收藏，列表里没有任何高亮，接着按上下不知道会跳哪。
                main.post { focusPanelChannel(ch.id) }
                // 正在播的台还要同步 OSD 上的 ★
                if (ch.id == current?.id) osdName.text = osdNameText(ch)
                toastTip(if (on) "已收藏：${ch.name}" else "已取消收藏：${ch.name}")
            },
            onErr = { msg -> toastTip("收藏失败：$msg") })
    }

    // ---------------------------------------------------------------- 右侧设置菜单

    private fun toggleSettingsMenu() {
        if (menuVisible) closeSettingsMenu() else {
            // 互斥：开设置就先收频道面板
            if (panelVisible) closePanel()
            menuVisible = true
            settingsMenu.visibility = android.view.View.VISIBLE
            hideOsd()
            // 必须 post 到下一帧：刚设成 VISIBLE 时还没布局，
            // 立刻 requestFocus() 会失败（返回 false），焦点留在画面上。
            settingsMenu.post {
                settingsMenu.findViewById<TextView>(R.id.miLine)?.requestFocus()
            }
        }
    }

    private fun closeSettingsMenu() {
        menuVisible = false
        subMenu?.visibility = android.view.View.GONE
        settingsMenu.visibility = android.view.View.GONE
    }


    private fun toastTip(msg: String) {
        switchTip.text = msg
        switchTip.visibility = android.view.View.VISIBLE
        main.postDelayed({ switchTip.visibility = android.view.View.GONE }, 2000)
    }

    /** 线路选择：把当前频道的线路列出来，选中就切过去 */
    /** 线路列表缓存（channelId -> 线路）。聚焦就会展开，没有缓存每次移动都请求一次。 */
    private val lineCache = HashMap<Long, List<TvStream>>()

    /** 客户端自测结果（streamId -> 结果）。5 分钟内复用，避免每次聚焦都打网络。 */
    private val lineProbeCache = HashMap<Long, LineProbe.Result>()
    private var lineProbeAt = 0L
    private val LINE_PROBE_TTL_MS = 5 * 60 * 1000L
    /** 正在探测中的 streamId，防止重复起任务 */
    private val lineProbing = HashSet<Long>()

    private fun openLinePicker() {
        val ch = current ?: return
        // 有缓存直接出，不发请求
        lineCache[ch.id]?.let { list ->
            openSubMenu(buildLineSpec(ch, list), findViewById(R.id.miLine))
            return
        }
        // 先就地显示"加载中"，不要先关菜单：取线路是异步的，
        // 关掉菜单再失败，用户看到的就是"点了没反应、菜单也没了"。
        val owner = findViewById<TextView>(R.id.miLine)
        val loading = SubSpec("线路选择", listOf("加载中…"), { 0 }) { }
        openSubMenu(loading, owner)

        app.api.streams(ch.id, onOk = { list ->
            lineCache[ch.id] = list
            val spec = buildLineSpec(ch, list)
            openSubMenu(spec, owner)
            focusSubMenu(spec)
        }, onErr = { e ->
            // 失败也留在面板里显示原因，而不是只闪一个 toast
            openSubMenu(
                SubSpec("线路选择", listOf("取线路失败：$e"), { 0 }) { },
                owner,
            )
        })
    }

    private fun isLineProbeFresh(): Boolean =
        System.currentTimeMillis() - lineProbeAt < LINE_PROBE_TTL_MS

    /**
     * 客户端自己测线路连通性。
     *
     * 对每条线路：先向 /tv/play 要签名地址，再发一个只取首字节的请求量耗时。
     * 全部测完（或超时）后重绘面板。
     */
    private fun probeLines(ch: Channel, list: List<TvStream>) {
        if (isLineProbeFresh()) return
        val todo = list.filter { it.id !in lineProbing }
        if (todo.isEmpty()) return
        lineProbing.addAll(todo.map { it.id })
        Thread({
            val results = HashMap<Long, LineProbe.Result>()
            todo.forEach { st ->
                val info = java.util.concurrent.CountDownLatch(1)
                var url = ""
                var ua = ""
                app.api.play(ch.id, st.id, onOk = { p ->
                    url = p.url; ua = p.ua; info.countDown()
                }, onErr = { info.countDown() })
                // 等签名地址最多 3 秒
                info.await(3, java.util.concurrent.TimeUnit.SECONDS)
                results[st.id] = if (url.isBlank()) LineProbe.Result(null)
                                 else LineProbe.measure(url, ua)
            }
            main.post {
                lineProbeCache.putAll(results)
                lineProbeAt = System.currentTimeMillis()
                lineProbing.removeAll(todo.map { it.id }.toSet())
                if (menuVisible && subMenu?.visibility == android.view.View.VISIBLE) {
                    // 面板还开着才重绘，避免用户已经切走还弹回来
                    val spec = buildLineSpec(ch, list)
                    openSubMenu(spec, findViewById(R.id.miLine))
                }
            }
        }, "litv-line-probe").start()
    }

    /**
     * 线路选项文案。
     *
     * 用 label + healthText，不用 quality：实测服务端下发的 quality 是空的、
     * latency_ms 是 0，拼出来就是「线路 0ms」——看着像没数据。
     */
    private fun buildLineSpec(ch: Channel, list: List<TvStream>): SubSpec {
        // 文案用**客户端自测**的结果，不用服务端下发的 health——
        // 服务端几乎不跑探测任务，health 恒为 -1，界面上就是没信息量的「未检测」。
        // 紧凑写法：选项框只有 130dp，带空格的「线路 1 · 120ms」会折成两行。
        val names = list.map { s ->
            val label = s.label.ifBlank { "线路" }
            val probe = if (isLineProbeFresh()) lineProbeCache[s.id] else null
            when {
                probe == null -> "$label …"
                probe.ok -> "$label ${probe.latencyMs}ms"
                else -> "$label 失效"
            }
        }.ifEmpty { listOf("没有可用线路") }
        val cur = list.indexOfFirst { it.id == currentStreamId }.coerceAtLeast(0)
        return SubSpec("线路选择（${list.size} 条）", names, { cur }) { i ->
            if (list.isNotEmpty()) playChannel(ch, list[i].id)
        }
    }

    /**
     * 凭据失效（2003/401）：清掉本机凭据并回绑定页。
     *
     * 不清凭据的话，用户会卡在"频道=0"的黑屏或空列表上，
     * 以为 App 坏了——实际是 token 被服务端换发/清掉了。
     */
    private fun onAuthExpired() {
        runOnUiThread {
            app.prefs.clearSession()
            startActivity(android.content.Intent(this, LauncherActivity::class.java))
            finish()
        }
    }

}
