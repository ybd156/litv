import AVKit
import SwiftUI
import UIKit

// `techText` 要读 `VLCMediaPlayer.videoSize` 拿分辨率，所以本文件也需要这个模块。
// 它只在装了 Pod 时才存在，故用条件 import（与 VLCPlayerView.swift 一致）。
// 2026-11-18 教训：光写 `#if canImport(MobileVLCKit)` 判断是不够的 —— CI 里 Pod 已装、
// canImport 为真，守卫内的 `VLCMediaPlayer` 就会被编译；本文件没 import 就直接报
// `cannot find type 'VLCMediaPlayer' in scope`（iOS Build Check #88 红）。
#if canImport(MobileVLCKit)
import MobileVLCKit
#endif

/// 播放页。
///
/// 双内核策略：
///   - **VLCKit 优先**：底层 FFmpeg，AC3/E-AC3/DTS/裸 TS/AVS3(部分) 全都能解，
///     正好补上 AVPlayer 的短板（Apple 不授权第三方解 Dolby）
///   - **AVPlayer 兜底**：VLCKit 没装上时退回系统播放器，保证 App 永远能播 HLS
///
/// 服务端配合：iOS 请求播放地址时带 `fmt=hls`，裸 TS 源会被服务端转封装成 HLS。
struct PlayerView: View {
    @EnvironmentObject var session: Session
    let channel: Channel

    @State private var player: AVPlayer?
    @State private var playURL: URL?
    /// 源配置里指定的 UA（空 = 用默认）
    @State private var playUA = ""
    /// R09：这条线路的完整请求头（服务端已清洗）。
    /// VLC 映射 UA/Referer，AVPlayer 整份塞进 AVURLAssetHTTPHeaderFieldsKey。
    @State private var playHeaders: [String: String] = [:]
    @State private var usingVLC = false
    @State private var errorText: String?
    @State private var loading = true
    @State private var programs: [EpgProgram] = []
    @State private var showEpg = false
    /// 节目单当前看的是第几天：0=今天，-1=昨天，+1=明天
    @State private var epgDay = 0
    @State private var epgTip: String?
    /// 手势提示（亮度/音量百分比）
    @State private var gestureTip: String?
    // 投屏
    @State private var showCast = false
    @State private var renderers: [DlnaRenderer] = []
    @State private var castLoading = false
    @State private var castTip: String?
    @State private var dragStartBrightness: CGFloat?
    @State private var dragStartVolume: Float?
    @State private var streamId: Int64 = 0
    /// VLC 失败降级正在进行。VLCKit 一次失败可能连发两个状态回调
    /// （error + ended），不加锁会并发起两次降级请求、开两个 AVPlayer。
    @State private var fallbackInFlight = false
    /// 本次起播的代际。每次 start()/切台递增；所有 await 之后、所有异步回调
    /// 都必须校验 epoch + channelId 才能写状态/播放器，旧的迟到回调一律丢弃。
    @State private var playEpoch = 0
    /// 当前起播任务。切台/重试时先 cancel 再起新任务，取代旧的 `starting` 布尔锁
    /// （布尔锁在卡住时只能靠 20 秒超时放行，且新旧请求会互相覆盖状态）。
    @State private var playTask: Task<Void, Never>?
    /// 最近一次收到播放器状态回调（含 buffering）的时间。watchdog 靠它区分
    /// 「播放器毫无响应」与「还在缓冲、持续有回调」。
    @State private var lastStateAt = Date()
    /// 本次起播从何时开始处于 buffering（未出画面前）。
    @State private var bufferingSince: Date?
    /// engineMode 在加载中被切换：等本次 loading 结束后补一次重启，避免丢事件。
    @State private var pendingEngineRestart = false
    /// 音频中断（来电/闹钟）前是否正在播放，用于中断结束后按原状态恢复。
    @State private var pausedByInterruption = false
    /// 服务端下发的节目单日边界（dayOffset → start/end），用于按时区过滤本地 XMLTV。
    @State private var epgBounds: [Int: (start: Int64, end: Int64)] = [:]
    /// 节目单请求代际：快速连点日期时丢弃旧响应。
    @State private var epgLoadToken = 0
    /// VLC 状态回调里只置位，真正取地址的 async 工作交给下面的 onChange 做。
    /// 回调本身不是 async 上下文，直接在里面 await 网络请求编译不过。
    @State private var fallbackRequested = false

    // 控制条状态
    @State private var paused = false
    /// 转圈超时兜底任务（见 start() 里的说明）
    @State private var loadingWatchdog: Task<Void, Never>?

    /// AVPlayer 失败观察（item.status KVO + 播放到尾失败通知）。
    ///
    /// 没有它的时候：HLS 403 / 断网 → AVPlayer 什么都不说，界面黑屏、转圈还已经收起来了，
    /// 而 errorText 仍是 nil → 连「重试」按钮都不会出现。用户只能杀进程。
    @State private var avWatcher: AVPlayerWatcher?

    /// 本次起播有没有收到过播放器**任何**状态回调。
    ///
    /// 只用来区分"彻底没反应"（VLCKit 连 .error 都不发）和"还在慢慢起播"
    /// （收到过 .buffering）。后者报错就是误伤。
    @State private var sawPlaybackState = false

    /// 控件浮层是否可见。和 Android 手机端一致：
    /// 点画面呼出、4 秒自动收起，不常驻遮挡画面。
    @State private var controlsVisible = true

    /// 手机横过来时自动全屏；也可以点控制条上的「全屏」按钮强制全屏。
    @Environment(\.verticalSizeClass) private var vSize
    @Environment(\.scenePhase) private var scenePhase

    /// 是不是因为退到后台才暂停的（回来要接着播）。
    @State private var pausedByBackground = false

    @AppStorage("litv.aspect") private var aspectMode = "auto"

    /// 时移（回看）地址。非空时 start() 直接播它，不再请求 /tv/play。
    @State private var timeshiftURL: URL?

    /// QoE：本次起播的起点 / 已经上报过 start 没有。
    @State private var playStartedAt: Date?
    @State private var startReported = false
    @State private var forceFullscreen = false
    @State private var controlsHideTask: Task<Void, Never>?
    @State private var muted = false
    @StateObject private var vlc = VLCControl()
    /// 换台用：切了台就换这个，nil 表示还是进来时那个
    @State private var switched: Channel?
    /// direct / relay，用于 OSD 显示
    @State private var playMode = ""
    /// 播放封装：ts / hls / remux。取服务端 PlayInfo.kind。
    ///
    /// **这是 QoE 上报里 `path` 字段的唯一合法来源。**
    /// 曾经这里把 `playMode`（direct/relay/timeshift）当 path 发上去，
    /// 于是服务端的 `by_path` 分组全被污染，按封装看起播 P90 变得不可比，
    /// 而且不报错——path 是自由文本，服务端只做 32 字节截断。
    /// 与 `playMode` 是**正交两维**，不能互相顶替。
    /// 客户端解析模式（address 来自本地源表）拿不到服务端的 kind，留空
    /// —— 空值不会下发，比猜一个 "ts" 诚实。
    @State private var playKind = ""

    /// 当前实际在播的频道
    private var active: Channel { switched ?? channel }

    /// 是否处于全屏：手机横过来（verticalSizeClass == .compact）自动全屏，
    /// 或者用户点了「全屏」按钮。
    private var isFullscreen: Bool { vSize == .compact || forceFullscreen }

    /// 本次起播是否走 VLCKit。
    ///
    /// 设置里的「播放内核」只决定**首选**，两条边界必须守住：
    ///   - VLCKit 没装时，auto / vlc 都只能走 AVPlayer（`isAvailable` 为假）；
    ///   - 强制 avplayer 时**绝不**建 VLC 播放器，否则这个开关等于没做
    ///     （排查「VLC 有声音没画面」时就失去唯一确定的对照组）。
    /// 强制 vlc 失败后仍允许回退 AVPlayer——与 Android 的 `EngineChain.chainFor`
    /// 一致：强制内核打头，但不砍掉兜底。
    private var preferVLC: Bool {
        if session.engineMode == "avplayer" { return false }
        // 开了「直播列表强制刷新」就必须走 AVPlayer：VLCKit 只有 UA/Referer，
        // 带不了 Cache-Control，会一直被 CDN 的过期 m3u8 喂住（分片 0 字节）。
        // 裸 TS 是例外——AVPlayer 解不了，只能交给 VLC，那种源也就吃不到这个开关。
        if session.hlsNoCache && playKind != "ts" { return false }
        return VLCPlayerView.isAvailable
    }

    var body: some View {
        VStack(spacing: 0) {
            // 竖屏布局：频道名在上，16:9 画面在中间，节目信息在下。
            if !isFullscreen {
                PlayerOSDHeader(active: active, timeshiftURL: timeshiftURL, techText: techText)
                    .padding(.horizontal, 16)
                    .padding(.top, 8)
                    .padding(.bottom, 10)
            }

            // 分组 chip 只在「频道」页出现，播放页不重复（用户圈出来过）
            videoArea

            if !isFullscreen {
                PlayerOSDDetails(timeshiftURL: timeshiftURL, programs: programs, routeText: routeText)
                    .padding(.horizontal, 16)
                    .padding(.top, 10)
                // 节目单常驻在视频下方（与 Android 手机端一致：不再是弹层）
                PlayerLiveEpgPanel(epgDay: epgDay, epgTip: epgTip, programs: programs,
                                   onLoadEpg: { await loadEpg(day: $0) },
                                   onReplay: { await replayProgram($0) })
            }
        }
        .background(Color.black.ignoresSafeArea())
        // 全屏时收起系统栏：状态栏 + 底部标签栏（安卓那边是 setSystemBarsHidden）。
        // 部署目标已上调到 iOS 16，`.toolbar(.hidden, for: .tabBar)` 可用；
        // iOS 15 时代没有对应 API，只能整体改 fullScreenCover 呈现。
        .statusBar(hidden: isFullscreen)
        .toolbar(isFullscreen ? .hidden : .visible, for: .tabBar)
        .navigationTitle(active.name)
        .navigationBarTitleDisplayMode(.inline)
        .onChange(of: switched?.id) { _ in
            // 换台：开始新的一代起播（旧任务/旧 VLC 已在 switchBy 里停掉）
            start()
        }
        .onChange(of: fallbackRequested) { want in
            // VLC 判定失败后由这里接手降级（回调里不能直接 await）
            guard want else { return }
            fallbackRequested = false
            Task { await fallbackToAVPlayer() }
        }
        .onChange(of: session.epgVersion) { _ in
            // EPG 后台下完了：立刻重算当前台当天的节目单。
            // 不补这一下，表现就是「首次打开没有节目单，换台才有」。
            Task { await loadEpg(day: epgDay) }
        }
        .onChange(of: session.engineMode) { _ in
            // 设置里换了播放内核就重起当前台。
            // 起播进行中不立即打断（旧 start() 已按旧内核在跑），
            // 但必须记下来，等 loading 结束后补一次重启，不能把事件丢掉。
            if loading { pendingEngineRestart = true } else { start() }
        }
        // ★ 原来的四个入口（比例 / 节目单 / 时移 / 换线路）挂在这里的 `.toolbar` 上，
        //   但 PlayerView 由 PlayTab 直接返回、**不在 NavigationView 里**，
        //   没有导航栏承载 → 四个 `.toolbar` 项全都不呈现，用户根本点不到
        //   （2026-11-18 审计发现：连画面比例都改不了）。
        //   现在改为放进控制条的「更多」菜单（见 controls），不依赖导航容器，
        //   竖屏与全屏都能点到；`.navigationTitle` 留着——将来若给 PlayTab 包上
        //   NavigationView，它会自然生效，不冲突。
        .sheet(isPresented: $showEpg) {
            PlayerEpgSheet(active: active, epgDay: epgDay, epgTip: epgTip,
                           programs: programs, showEpg: $showEpg,
                           onLoadEpg: { await loadEpg(day: $0) },
                           onAddReminder: { await addReminder($0) },
                           onAddRecording: { await addRecording($0) })
        }
        .sheet(isPresented: $showCast) {
            PlayerCastSheet(castLoading: castLoading, renderers: renderers,
                            castTip: castTip, showCast: $showCast,
                            onReload: { await loadRenderers() },
                            onCast: { await doCast($0) })
        }
        .onAppear {
            // 播放中屏幕常亮：不设的话看直播十几秒就黑屏，用户要不停点屏幕。
            UIApplication.shared.isIdleTimerDisabled = true
            showControls()
            start()
        }
        .onChange(of: vSize) { nc in
            // 用户直接**旋转屏幕**退出全屏时，forceFullscreen 还留着 true，
            // App 仍按全屏布局（竖屏里放 16:9 视频 → 上下大片黑、下方信息区消失）。
            // 回到竖屏就复位。
            if nc == .regular { forceFullscreen = false }
        }
        .onChange(of: loading) { v in
            guard v == false else { return }
            // engineMode 在加载中被切换：加载结束后补一次重启（不丢事件）
            if pendingEngineRestart {
                pendingEngineRestart = false
                start()
                return
            }
            // QoE：首帧出来（loading 收起且没有错误）时上报起播耗时
            guard !startReported, errorText == nil else { return }
            startReported = true
            let ms = playStartedAt.map { Int(Date().timeIntervalSince($0) * 1000) } ?? 0
            let ch = active.id
            let p = playKind, e = usingVLC ? "vlc" : "avplayer"
            Task { await session.api.reportStats(
                channelId: ch, event: "start", startupMs: ms, path: p, engine: e) }
        }
        .onReceive(NotificationCenter.default.publisher(for: .litvAudioInterruptionBegan)) { _ in
            handleAudioInterruptionBegan()
        }
        .onReceive(NotificationCenter.default.publisher(for: .litvAudioInterruptionEnded)) { _ in
            handleAudioInterruptionEnded()
        }
        .onChange(of: scenePhase) { phase in
            // App 退到后台时 onDisappear **不会**触发，音频会一直响。
            // 后台一律停播并结束本次 QoE 会话；回到前台重建播放器再播
            // （和 Android 端一致：唤醒后解码器常常出不了帧，续播容易变成黑屏）。
            if phase == .active {
                if pausedByBackground {
                    pausedByBackground = false
                    start()
                }
            } else {
                // QoE：后台期间不继续计观看时长 —— 后台先上报 stop，
                // 恢复时由新一次起播重新上报 start。
                reportStop()
                if usingVLC || player != nil, !paused {
                    // ★ 判据必须带上 usingVLC：VLC 路径下 `player` 恒为 nil
                    // （播放在 VLCPlayerView 内部，由 VLCKit 自己持有实例），
                    // 只看 `player != nil` 的话 VLC 路径**永远进不来**——
                    // 表现就是"切到后台/锁屏，声音还在放"。
                    pausedByBackground = true
                    if let p = player {
                        p.pause()
                    } else {
                        vlc.pause()
                    }
                }
            }
        }
        .onDisappear {
            // 离开播放页必须恢复系统息屏策略，否则整个 App 都不会自动锁屏。
            UIApplication.shared.isIdleTimerDisabled = false
            // 作废本代任务/回调，停掉旧 VLC 与 AVPlayer
            playEpoch += 1
            playTask?.cancel()
            playTask = nil
            // QoE：离开播放页补一条 stop（带观看时长）
            reportStop()
            stopCurrentPlayback()
            controlsHideTask?.cancel()
            controlsHideTask = nil
        }
    }

    // ---------------------------------------------------------------- 布局

    @ViewBuilder
    private var videoArea: some View {
        let content = ZStack {
            Color.black

            videoContent

            if loading {
                ProgressView().tint(.white)
            }

            if let tip = gestureTip {
                Text(tip)
                    .font(.system(size: 15, weight: .medium))
                    .foregroundColor(.white)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(Color.black.opacity(0.6))
                    .cornerRadius(10)
            }

            if let err = errorText {
                errorOverlay(err)
            }

            // 点画面呼出/收起浮层。出错时不铺这层，否则会盖住「重试」按钮。
            if errorText == nil {
                Color.clear
                    .contentShape(Rectangle())
                    .onTapGesture { toggleControls() }
                    // 上下滑动：左半边调亮度，右半边调音量。
                    // 用 minimumDistance 区分点击和滑动，两者不冲突。
                    .gesture(
                        DragGesture(minimumDistance: 25)
                            .onChanged { v in
                                // 横向滑动留给切台，不要同时去调亮度/音量
                                guard abs(v.translation.height) >= abs(v.translation.width) else { return }
                                handleVerticalDrag(v)
                            }
                            .onEnded { v in
                                // 左右滑切台（与 Android 手机端一致：OSD 不再放上一台/下一台）
                                if abs(v.translation.width) > 60,
                                   abs(v.translation.width) > abs(v.translation.height) {
                                    switchBy(v.translation.width < 0 ? +1 : -1)
                                }
                                dragStartBrightness = nil
                                dragStartVolume = nil
                                let tip = gestureTip
                                DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) {
                                    if gestureTip == tip { gestureTip = nil }
                                }
                            }
                    )

                if controlsVisible {
                    VStack {
                        // 全屏时不显示 OSD 信息层（用户要求：与 Android 一致，全屏画面干净）
                        Spacer()
                        controls
                    }
                    .transition(.opacity)
                }
            }
        }

        if isFullscreen {
            content
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .ignoresSafeArea()
        } else {
            // 竖屏固定 16:9，画面在顶部，下面留给信息区
            content
                .aspectRatio(16.0 / 9.0, contentMode: .fit)
        }
    }

    @ViewBuilder
    private var videoContent: some View {
        // VLCKit 可用就用它（能解 AC3/裸 TS），否则退回 AVPlayer
        if usingVLC, let u = playURL {
            // 捕获创建时的代际/频道：迟到的旧 VLC 回调（切台后旧播放器发出的
            // .playing/.failed）必须被丢弃，不能让旧流污染新台的状态。
            let epoch = playEpoch
            let channelId = active.id
            // 参数顺序必须与 VLCPlayerView 的属性声明顺序一致
            // （Swift 的逐成员初始化器按声明顺序传参）
            VLCPlayerView(url: u, decodeMode: session.decodeMode,
                          bufferMs: session.bufferMs,
                          liveDelayMs: session.liveDelayMs,
                          userAgent: playUA, headers: playHeaders,
                          control: vlc, aspect: aspectMode) { st in
                // VLCKit 的状态通知是在它自己的线程上发出的，直接改 @State
                // 属于跨线程写 UI 状态；统一切回主线程再处理。
                Task { @MainActor in
                    handleVLCState(st, epoch: epoch, channelId: channelId)
                }
            }
            // 必须显式撑满：UIViewRepresentable 默认按 UIView 的理想尺寸布局，
            // 而裸 UIView 没有 intrinsic size，结果画面缩成一小块。
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if let p = player {
            // 全屏也保比例（resizeAspect）：之前为了"铺满"改成 zoom(resizeAspectFill)，
            // 结果 16:9 的视频被上下裁掉，用户反馈「比例不对」。
            // 留黑边是正常的——所有播放器看 16:9 内容在更宽的屏上都是这样。
            // 想要铺满可以在控制条的「比例」里手动切到「裁切」。
            PlayerLayerView(player: p, aspect: aspectMode)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    private func errorOverlay(_ err: String) -> some View {
        VStack(spacing: 12) {
            Image(systemName: "exclamationmark.triangle")
                .font(.system(size: 36)).foregroundColor(.orange)
                .accessibilityHidden(true)
            Text(err)
                .foregroundColor(.white)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 32)
            HStack(spacing: 24) {
                // 降级全失败了给一条"再试一次"的路，否则用户只能杀进程
                if !loading {
                    Button("重试") {
                        start()
                    }
                    .foregroundColor(Color(red: 0.176, green: 0.831, blue: 0.749))
                    .accessibilityLabel("重试播放")
                }
                // 错误层可关闭，用户可选择不重试、继续看节目单或换台
                Button("关闭") {
                    errorText = nil
                }
                .foregroundColor(.white.opacity(0.85))
                .accessibilityLabel("关闭错误提示")
            }
            .padding(.top, 4)
        }
        .padding(.vertical, 16)
        .background(Color.black.opacity(0.55))
        .cornerRadius(12)
        .padding(.horizontal, 16)
    }

    /// 切换全屏：既改布局，也尽量真的转屏。
    ///
    /// 部署目标已上调到 iOS 16，`requestGeometryUpdate` 可直接用
    /// （iOS 15 时代只能走 UIDevice 的 KVC 绕法，那段已删掉）。
    /// 转屏失败也不影响——forceFullscreen 已经让布局变成全屏了。
    private func toggleFullscreen() {
        forceFullscreen.toggle()
        let wantLandscape = forceFullscreen
        if let scene = UIApplication.shared.connectedScenes.first as? UIWindowScene {
            // iOS 16+：必须先让系统重新评估支持方向，否则 requestGeometryUpdate 会静默失败——
            // 表现就是「点了全屏没转屏，竖屏里放 16:9 视频，上下大片黑」。
            scene.windows.first?.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
            scene.requestGeometryUpdate(
                .iOS(interfaceOrientations: wantLandscape ? .landscapeRight : .portrait)) { error in
                LITVLog.debug(LITVLog.player, "转屏失败 \(error.localizedDescription)")
            }
        }
    }

    private var routeText: String {
        let mode = playMode == "direct" ? "直连源站" : "服务端中转"
        let ua = playUA.isEmpty ? "默认 UA" : "UA: " + String(playUA.prefix(30))
        return mode + " · " + ua
    }

    /// 标题栏：频道名 + 分组。竖屏时放在画面**上方**。
    /// 技术信息：分辨率 + 引擎。
    ///
    /// 安卓 TV 端 OSD 早就有（FHD/HD/SD + 编码），iOS 这边一直是空的，
    /// 排查"能播没声 / 花屏 / 是不是回落成 AVPlayer 了"时没有任何抓手。
    /// VLCKit 只暴露 `videoSize`，**不暴露音频编解码名**（`audioTrackNames` 只是
    /// "Track 1"），所以这里只报分辨率与引擎，不硬编一个假的音频编码。
    private var techText: String? {
        var parts: [String] = []
        if usingVLC {
            #if canImport(MobileVLCKit)
            if let p = vlc.player as? VLCMediaPlayer {
                let size = p.videoSize
                if size.width > 0 && size.height > 0 {
                    let w = Int(size.width)
                    let h = Int(size.height)
                    parts.append("\(w)×\(h)")
                    parts.append(h >= 1080 ? "FHD" : (h >= 720 ? "HD" : "SD"))
                }
            }
            #endif
            // 设置里强制了这个内核就标出来：排查时「到底是不是我选的那个」
            // 必须一眼可见，否则又会绕回「改了设置没变化」的老坑。
            parts.append(session.engineMode == "vlc" ? "VLC（强制）" : "VLC")
        } else {
            parts.append(session.engineMode == "avplayer" ? "AVPlayer（强制）" : "AVPlayer")
        }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }

    /// 播放控制条：上一台 / 播放暂停 / 下一台 / 静音。
    ///
    /// 之前只有 OSD 显示信息，没有任何操作控件——用户只能靠手势，
    /// 而且不知道能干什么。这里补齐成常规播放器的样子。
    /// 播放控制层：与 Android 手机端同构（2026-11-19 按用户要求对齐）。
    ///
    /// 布局：**中央大播放键 + 左右边缘换台 + 底部左（比例/内核/解码）右（静音/全屏/投屏/更多）**。
    /// 之前是底部一条横向胶囊，和 Android 的分散式布局完全不是一回事。
    private var controls: some View {
        ZStack {
            // 中央：播放 / 暂停（72pt，与 Android 的 btnPlayPause 一致）
            // Android 那边是 **无底色** 的半透明图标（alpha 0.85），这里不能加圆底，
            // 否则在蓝色画面上会变成一个显眼的蓝圆（用户实测指出）。
            Button(action: togglePause) {
                Image(systemName: paused ? "play.fill" : "pause.fill")
                    .font(.system(size: 34))
                    .foregroundColor(.white)
                    .frame(width: 72, height: 72)
                    .opacity(0.85)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)

            // 左右边缘：上一台 / 下一台
            // 左侧额外留 28pt：横屏时 iPhone 的摄像头/灵动岛在屏幕左端，
            // 按钮贴边会被挡住（用户实测「左边还会被摄像头遮挡」）。
            HStack {
                ctlButton("backward.end.fill", "上一台", size: 20) { switchBy(-1) }
                Spacer()
                ctlButton("forward.end.fill", "下一台", size: 20) { switchBy(1) }
            }
            .padding(.leading, 28)
            .padding(.trailing, 10)

            // 右上角：投屏（Android 的 btnCast 是 top|end）
            VStack {
                HStack {
                    Spacer()
                    ctlButton("airplayvideo", "投屏", size: 17) {
                        showCast = true
                        Task { await loadRenderers() }
                    }
                }
                .padding(.trailing, 10)
                .padding(.top, 8)
                Spacer()
            }

            // 底部：左（全屏时才显示比例/内核/解码）+ 右（静音/全屏/更多）
            VStack {
                Spacer()
                HStack(spacing: 8) {
                    // Android 的 fsTools 只在全屏出现（visibility=gone）
                    if isFullscreen {
                        pillButton("比例 \(aspectLabel)") { cycleAspect() }
                        pillButton("内核 \(engineLabel)") { cycleEngine() }
                        pillButton("解码 \(decodeLabel)") { cycleDecode() }
                    }
                    Spacer(minLength: 4)
                    ctlButton(muted ? "speaker.slash.fill" : "speaker.wave.2.fill", muted ? "取消静音" : "静音", size: 18) { toggleMute() }
                    ctlButton(isFullscreen
                              ? "arrow.down.right.and.arrow.up.left"
                              : "arrow.up.left.and.arrow.down.right",
                              isFullscreen ? "退出全屏" : "全屏", size: 17) { toggleFullscreen() }
                }
                .padding(.leading, 28)   // 避开横屏左侧的摄像头/灵动岛
                .padding(.trailing, 12)
                .padding(.bottom, 20)
            }
        }
    }

    /// 画面比例的中文标签（与 Android 的 `比例 自动` 一致）
    private var aspectLabel: String {
        switch aspectMode {
        case "16:9": return "16:9"
        case "4:3": return "4:3"
        case "fill": return "拉伸"
        case "zoom": return "裁切"
        default: return "自动"
        }
    }

    private func cycleAspect() {
        let order = ["auto", "16:9", "4:3", "fill", "zoom"]
        let i = order.firstIndex(of: aspectMode) ?? 0
        aspectMode = order[(i + 1) % order.count]
    }

    // ---------------------------------------------------------------- 投屏

    private func loadRenderers() async {
        castLoading = true
        castTip = nil
        defer { castLoading = false }
        do {
            renderers = try await session.api.dlnaRenderers()
            if renderers.isEmpty {
                castTip = "局域网里没找到 DLNA 设备"
            }
        } catch {
            renderers = []
            castTip = "搜索失败：\(error.localizedDescription)"
        }
    }

    private func doCast(_ r: DlnaRenderer) async {
        do {
            try await session.api.dlnaCast(
                channelId: active.id, controlUrl: r.controlUrl, name: r.name)
            castTip = "已投屏到 \(r.name)"
        } catch {
            castTip = "投屏失败：\(error.localizedDescription)"
        }
    }

    // ---------------------------------------------------------------- 内核 / 解码

    private var engineLabel: String {
        switch session.engineMode {
        case "vlc": return "VLC"
        case "avplayer": return "AV"
        default: return "自动"
        }
    }

    private var decodeLabel: String {
        switch session.decodeMode {
        case "hard": return "硬解"
        case "soft": return "软解"
        default: return "自动"
        }
    }

    /// 点一下切到下一个（与 Android 全屏工具栏的「内核 自动 / 解码 自动」一致）。
    /// 改的是 session 的 @Published 字段，现有的 onChange 会自动重起当前台。
    private func cycleEngine() {
        let order = ["auto", "vlc", "avplayer"]
        let i = order.firstIndex(of: session.engineMode) ?? 0
        session.engineMode = order[(i + 1) % order.count]
    }

    private func cycleDecode() {
        let order = ["auto", "hard", "soft"]
        let i = order.firstIndex(of: session.decodeMode) ?? 0
        session.decodeMode = order[(i + 1) % order.count]
    }

    // ---------------------------------------------------------------- 控件浮层

    private func showControls() {
        controlsVisible = true
        controlsHideTask?.cancel()
        controlsHideTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 4_000_000_000)
            if !Task.isCancelled { controlsVisible = false }
        }
    }

    private func toggleControls() {
        if controlsVisible {
            controlsHideTask?.cancel()
            controlsVisible = false
        } else {
            showControls()
        }
    }

    private func togglePause() {
        if let p = player {
            if paused { p.play() } else { p.pause() }
        } else {
            vlc.togglePause()
        }
        paused.toggle()
    }

    /// 音频中断开始（来电/闹钟/Siri）：只暂停，记住中断前在播。
    private func handleAudioInterruptionBegan() {
        guard !paused, usingVLC || player != nil else { return }
        pausedByInterruption = true
        if let p = player {
            p.pause()
        } else {
            vlc.pause()
        }
        paused = true
    }

    /// 音频中断结束：按中断前状态恢复；中断前本来就是暂停的则不自动播放。
    private func handleAudioInterruptionEnded() {
        guard pausedByInterruption else { return }
        pausedByInterruption = false
        paused = false
        if let p = player {
            p.play()
        } else {
            // VLCControl.togglePause 在已暂停时会恢复播放
            vlc.togglePause()
        }
    }

    private func toggleMute() {
        muted.toggle()
        if let p = player {
            p.isMuted = muted
        } else {
            vlc.setMuted(muted)
        }
    }

    /// 从节目单某一档发起时移。
    ///
    /// 与 Android 手机页的 `PhoneHomeActivity.openReplayFor` 一致：服务端的时移接口是**按整台**给地址
    /// （`/api/v1/tv/timeshift/{id}`，不带节目时间），所以这里播放的是该台时移缓冲的起点，
    /// **不是该档节目的精确回看**。文案必须准确说明，别让用户以为能跳到节目开头。
    private func replayProgram(_ p: EpgProgram) async {
        gestureTip = "时移：\(p.title)（从时移缓冲起点播放）"
        await startTimeshift()
    }

    /// 开始时移。服务端没开时移时给一句提示，不改播放状态。
    private func startTimeshift() async {
        let epoch = playEpoch
        let channelId = active.id
        do {
            let info = try await session.api.timeshift(channelId: channelId)
            guard epoch == playEpoch, active.id == channelId else { return }
            guard info.enabled, let u = session.api.url(info.url) else {
                gestureTip = "这个台没有时移（服务端未开启或频道不支持）"
                return
            }
            timeshiftURL = u
            start()
        } catch {
            guard epoch == playEpoch, active.id == channelId else { return }
            gestureTip = "时移失败：\(error.localizedDescription)"
        }
    }

    private func switchBy(_ delta: Int) {
        // 逐台切换：在当前全部频道里前后移动（与 Android 手机端一致）。
        let list = session.channels
        guard !list.isEmpty else { return }
        let i = list.firstIndex(where: { $0.id == active.id }) ?? 0
        let n = ((i + delta) % list.count + list.count) % list.count
        guard list[n].id != active.id else { return }
        // 切台立即停止旧 VLC / 旧 AVPlayer，并作废旧请求与所有迟到回调；
        // 不等 onChange/start() 下一帧，避免旧流继续出声。
        playEpoch += 1
        playTask?.cancel()
        playTask = nil
        stopCurrentPlayback()
        // 换台就不再是时移
        timeshiftURL = nil
        paused = false
        errorText = nil
        // 复用同一个页面：改 switched 后由 onChange 重新起播
        switched = list[n]
    }

    /// 上下滑动：左半边调屏幕亮度，右半边调播放器音量。
    ///
    /// 为什么用 VLC 的音量而不是系统音量：系统音量要 MPVolumeView 那套私有手法，
    /// 而且会和用户的系统音量设置互相打架；VLC 自己的音量只影响这个播放器。
    /// 代价是 AVPlayer 兜底路径没有音量手势（那条路只认系统音量）。
    private func handleVerticalDrag(_ v: DragGesture.Value) {
        let screen = UIScreen.main.bounds
        guard screen.height > 0 else { return }
        // 上滑为正
        let delta = -v.translation.height / screen.height

        if v.startLocation.x < screen.width / 2 {
            if dragStartBrightness == nil { dragStartBrightness = UIScreen.main.brightness }
            let b = min(1.0, max(0.0, (dragStartBrightness ?? 0.5) + delta))
            UIScreen.main.brightness = b
            gestureTip = "亮度 \(Int(b * 100))%"
        } else {
            if dragStartVolume == nil { dragStartVolume = vlc.volume() }
            let vol = min(200, max(0, (dragStartVolume ?? 100) + Float(delta) * 200))
            vlc.setVolume(vol)
            gestureTip = "音量 \(Int(vol))%"
        }
    }

    /// 按天重新拉节目单。day 是相对今天的偏移。
    ///
    /// 用服务端 `EpgResponse.day_start/day_end`（服务端按时区算好的左闭右开窗口）
    /// 过滤本地 XMLTV；服务端没给边界时才退回设备本地日历。
    /// 快速连点日期用 token 丢弃旧响应。
    private func loadEpg(day: Int) async {
        epgLoadToken += 1
        let token = epgLoadToken
        let epoch = playEpoch
        let channelId = active.id
        epgTip = nil
        var response: EpgResponse?
        do {
            response = try await session.api.epgResponse(channelId: channelId, day: day)
        } catch {
            response = nil
        }
        guard token == epgLoadToken, epoch == playEpoch, active.id == channelId else { return }
        var list: [EpgProgram] = []
        if let r = response {
            if r.dayStart > 0 && r.dayEnd > r.dayStart {
                epgBounds[day] = (r.dayStart, r.dayEnd)
            }
            list = r.programs
        }
        if list.isEmpty {
            list = localEpg(day: day)
        }
        programs = list
        epgDay = day
        if list.isEmpty {
            epgTip = "这一天没有节目单（该频道可能未关联 EPG）"
        }
    }

    /// 本地 XMLTV 中某天的节目（带上服务端日边界，如已获取）。
    private func localEpg(day: Int) -> [EpgProgram] {
        let b = epgBounds[day]
        return EpgStore.shared.programs(
            channel: active, dayOffset: day,
            dayStart: b?.start ?? 0, dayEnd: b?.end ?? 0) ?? []
    }

    private func addReminder(_ p: EpgProgram) async {
        do {
            try await session.api.createReminder(
                channelId: active.id, title: p.title, startAt: p.startAt)
            epgTip = "已设置提醒：\(p.title)"
        } catch {
            epgTip = "设置提醒失败：\(error.localizedDescription)"
        }
    }

    private func addRecording(_ p: EpgProgram) async {
        // 时长取节目本身的长度，夹在 1 分钟 ~ 8 小时之间（服务端同样有限制）
        let dur = Int(max(60, min(8 * 3600, p.endAt - p.startAt)))
        do {
            try await session.api.createRecording(
                channelId: active.id, name: p.title, startAt: p.startAt, durationSec: dur)
            epgTip = "已预约录制：\(p.title)"
        } catch {
            epgTip = "预约录制失败：\(error.localizedDescription)"
        }
    }

    // ---------------------------------------------------------------- 播放

    /// 上报当前观看会话的 stop（离开/退后台）。幂等：同一会话只报一次。
    private func reportStop() {
        guard startReported, let t0 = playStartedAt else { return }
        startReported = false
        let ms = Int(Date().timeIntervalSince(t0) * 1000)
        let ch = active.id
        let p = playKind, e = usingVLC ? "vlc" : "avplayer"
        Task { await session.api.reportStats(
            channelId: ch, event: "stop", watchMs: ms, path: p, engine: e) }
    }

    /// 立即停掉旧播放器与观察者（切台/重试/销毁共用）。
    private func stopCurrentPlayback() {
        loadingWatchdog?.cancel()
        loadingWatchdog = nil
        avWatcher?.stop()
        avWatcher = nil
        if let p = player {
            p.pause()
            p.replaceCurrentItem(with: nil)
        }
        player = nil
        // 显式停旧 VLC（VLCPlayerView 的 dismantle 也会停，这里保证立即静音）
        vlc.stop()
        usingVLC = false
        playURL = nil
        paused = false
        bufferingSince = nil
    }

    /// 起播 watchdog：只在「播放器毫无回调」时报超时。
    ///
    /// 修复审计 P1-3：旧实现固定 8 秒后无条件收圈并判超时，持续 buffering
    /// （每个分片都在回调 .buffering）会被误报。现在：
    ///   · 任意 VLC 回调（含 .buffering）刷新 lastStateAt，watchdog 自然重新计时；
    ///   · 收到过回调（sawPlaybackState == true）说明「仍在缓冲」，只继续等不报错；
    ///   · 从未收到任何回调且静默 8 秒 → 判定无响应，报错并给重试入口。
    private func armWatchdog(epoch: Int, channelId: Int64) {
        loadingWatchdog?.cancel()
        loadingWatchdog = Task { @MainActor in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard !Task.isCancelled, epoch == playEpoch, active.id == channelId else { return }
                guard loading else { return }
                let quiet = Date().timeIntervalSince(lastStateAt)
                if quiet < 8 { continue }
                if sawPlaybackState {
                    // 仍在缓冲（收到过状态回调）：继续等；
                    // 但 30 秒完全没有新的状态回调视为卡死，仍给重试入口。
                    if quiet < 30 { continue }
                    loading = false
                    if errorText == nil {
                        errorText = "缓冲超时：30 秒没有收到播放器状态更新。\n"
                            + "可能是源站卡顿、线路已失效，或网络不稳定。"
                    }
                    return
                }
                loading = false
                if errorText == nil {
                    errorText = "起播超时：8 秒内播放器没有任何响应。\n"
                        + "可能是源站不可达、线路已失效，或服务端未启用转封装。"
                }
                return
            }
        }
    }

    /// 真正开始播放的瞬间重置状态时钟并重装 watchdog：
    /// `session.api.play` 的网络耗时不应算进「播放器无响应」的 8 秒。
    private func beginPlayback(epoch: Int, channelId: Int64) {
        lastStateAt = Date()
        bufferingSince = nil
        armWatchdog(epoch: epoch, channelId: channelId)
    }

    /// VLC 状态回调统一处理（已切回主线程）。epoch/channelId 不匹配的旧回调直接丢弃。
    private func handleVLCState(_ st: VLCPlaybackState, epoch: Int, channelId: Int64) {
        guard epoch == playEpoch, active.id == channelId else { return }
        // 任意 VLC 回调（含 buffering）都说明播放器有响应：刷新时间戳并重算 watchdog
        lastStateAt = Date()
        switch st {
        case .playing:
            sawPlaybackState = true
            bufferingSince = nil
            loading = false
            // 之前回调过失败又成功出画时，错误层必须收起
            errorText = nil
            loadingWatchdog?.cancel()
            loadingWatchdog = nil
        case .buffering:
            // 直播流在分片边界会反复 buffering。已经出过画面就不要再转圈，
            // 否则用户看到的就是「画面在播，中间一直有个加载圈」（实测反馈）。
            // 首次 buffering 说明播放器确实响应了：记录状态、保持转圈等首帧；
            // 时间戳已在函数开头刷新，watchdog 会按「仍在缓冲」规则重新计时。
            if !sawPlaybackState {
                if bufferingSince == nil { bufferingSince = Date() }
                sawPlaybackState = true
                loading = true
            }
        case .failed(let message):
            loadingWatchdog?.cancel()
            loadingWatchdog = nil
            sawPlaybackState = true
            // 时移失败只报错，绝不降级去拉直播地址（否则用户点的时移会静默变成直播）
            if timeshiftURL != nil {
                loading = false
                errorText = message + "\n时移（回看）播放失败，未自动切到直播。"
                return
            }
            // R08：VLC 起不来就退回 AVPlayer。只置位，真正的取地址在 onChange 里跑。
            fallbackRequested = true
        }
    }

    /// 启动一次新的起播（同步入口）：
    /// 递增 epoch → 取消旧任务 → 停旧播放器 → 异步取地址。
    /// 取代旧的 `starting` 布尔锁（布尔锁只能防重入，挡不住迟到响应覆盖新台）。
    private func start() {
        playEpoch += 1
        let epoch = playEpoch
        let channelId = active.id

        playTask?.cancel()
        playTask = nil
        stopCurrentPlayback()
        loadingWatchdog?.cancel()
        loadingWatchdog = nil

        // 冷启动时 lastChannel 已经从 UserDefaults 恢复，PlayerView 立刻 onAppear 起播，
        // 但此时 bootstrap 还没回来 —— session.clientParse 仍是 false，会走 /tv/play。
        // 这里**不等待**（等 10 秒会让首屏看起来像卡死）：只在既没有频道表、
        // 又不是 client 模式时直接报错，让用户看到原因。
        if session.channels.isEmpty && !session.clientParse {
            errorText = "服务端还没有返回频道表\n请检查网络，或在设置里重新绑定设备"
            loading = false
            return
        }
        // 记录当前台：底部「播放」tab 下次打开时直接续上
        session.lastChannel = active
        loading = true
        errorText = nil
        // QoE：每次起播重新计时
        playStartedAt = Date()
        startReported = false
        fallbackInFlight = false
        // 换台/重试时清掉上一次的降级请求，否则新旧两个标志会互相打架
        fallbackRequested = false
        // 换台就重新计"有没有收到过状态回调"
        sawPlaybackState = false
        bufferingSince = nil
        lastStateAt = Date()
        paused = false
        pausedByBackground = false
        pausedByInterruption = false
        // 节目单先用本地缓存立即展示，网络刷新放到独立任务（不阻塞起播）
        epgDay = 0
        programs = localEpg(day: 0)
        epgLoadToken += 1
        let epgToken = epgLoadToken
        Task { @MainActor in
            guard epgToken == epgLoadToken, epoch == playEpoch, active.id == channelId else { return }
            await loadEpg(day: 0)
        }
        armWatchdog(epoch: epoch, channelId: channelId)
        playTask = Task { @MainActor in
            await runStart(epoch: epoch, channelId: channelId)
        }
    }

    /// 真正取地址并起播。每个 await 之后都必须校验 epoch/channelId。
    private func runStart(epoch: Int, channelId: Int64) async {
        func stillCurrent() -> Bool {
            epoch == playEpoch && active.id == channelId && !Task.isCancelled
        }
        guard stillCurrent() else { return }
        do {
            // 时移：地址由 /tv/timeshift 下发（裸 TS），直接播，不再请求 /tv/play
            if let ts = timeshiftURL {
                playURL = ts
                playUA = ""
                playHeaders = ["User-Agent": "LITV/1.0 (iOS)"]
                playMode = "timeshift"
                // /live/{id}/timeshift.ts 是裸 TS，所以封装就是 ts
                playKind = "ts"
                if preferVLC {
                    usingVLC = true
                    player = nil
                    beginPlayback(epoch: epoch, channelId: channelId)
                } else if session.engineMode == "avplayer" {
                    // 强制 AVPlayer 时别把裸 TS 丢给它：那是一个永远转圈的黑屏，
                    // 用户根本看不出是设置选错了。
                    errorText = "时移（回看）是裸 TS 封装，AVPlayer 无法播放。\n"
                        + "请在设置里把「播放内核」改回「自动」。"
                    loading = false
                    loadingWatchdog?.cancel()
                    return
                } else {
                    usingVLC = false
                    startAVPlayer(ts, epoch: epoch, channelId: channelId)
                }
                return
            }

            // 客户端解析模式：地址就是本机解析出来的源地址，不请求 /tv/play。
            if session.clientParse {
                // 本地表还没就绪（源还在拉/解析）时自动等，最多 10 秒；
                // 每一轮都校验 epoch，切台后立刻退出，不再空等。
                if ChannelStore.shared.url(of: channelId) == nil {
                    for _ in 0..<20 {
                        guard stillCurrent() else { return }
                        if ChannelStore.shared.url(of: channelId) != nil { break }
                        try? await Task.sleep(nanoseconds: 500_000_000)
                    }
                }
                guard stillCurrent() else { return }
                guard let direct = ChannelStore.shared.url(of: channelId),
                      let directURL = URL(string: direct) else {
                    errorText = "本地频道表未就绪\nid=\(channelId) · \(active.name)\n本地表 \(ChannelStore.shared.urlCount()) 条地址"
                    loading = false
                    loadingWatchdog?.cancel()
                    return
                }
                let h = ChannelStore.shared.headers(of: channelId)
                playURL = directURL
                playUA = h["User-Agent"] ?? ""
                playHeaders = h.isEmpty ? ["User-Agent": "LITV/1.0 (iOS)"] : h
                playMode = "direct"
                // 本地源表只给地址，没有服务端的 kind。留空 = 不上报 path，不要猜。
                playKind = ""
                if preferVLC {
                    usingVLC = true
                    player = nil
                    beginPlayback(epoch: epoch, channelId: channelId)
                } else {
                    usingVLC = false
                    startAVPlayer(directURL, epoch: epoch, channelId: channelId)
                }
                await session.api.heartbeat(channelId: channelId)
                return
            }

            let viaVLC = preferVLC
            let info = try await session.api.play(
                channelId: channelId, streamId: streamId, direct: viaVLC)
            guard stillCurrent() else { return }
            guard let u = session.api.url(info.url) else {
                errorText = "播放地址无效"
                loading = false
                loadingWatchdog?.cancel()
                return
            }

            // R08 的关键分支：只有**走 AVPlayer 这条路**才拒绝裸 TS。
            if viaVLC {
                playURL = u
                playUA = info.ua
                playHeaders = info.playHeaders(defaultUA: "LITV/1.0 (iOS)")
                playMode = info.mode
                playKind = info.kind
                usingVLC = true
                player = nil
                beginPlayback(epoch: epoch, channelId: channelId)
            } else {
                // AVPlayer 路径：只接受 HLS。
                if info.kind == "ts" {
                    errorText = "该频道是裸 TS 源，而服务端未启用转封装（ffmpeg）。\n请管理员在 config.yaml 里配置 transcode.ffmpeg 后重启服务。"
                    loading = false
                    loadingWatchdog?.cancel()
                    return
                }
                playURL = u
                playUA = info.ua
                playHeaders = info.playHeaders(defaultUA: "LITV/1.0 (iOS)")
                playMode = info.mode
                playKind = info.kind
                usingVLC = false
                startAVPlayer(u, epoch: epoch, channelId: channelId)
            }

            // heartbeat 是 async 的，必须 await；await 后不再写状态
            await session.api.heartbeat(channelId: channelId)
        } catch {
            // 被取消/被新一代取代的请求（如 URLSession.cancelled）绝不能覆盖新台状态
            guard stillCurrent() else { return }
            errorText = error.localizedDescription
            loading = false
            loadingWatchdog?.cancel()
            loadingWatchdog = nil
        }
    }

    /// VLC 起播失败 -> 降级到 AVPlayer。
    ///
    /// 必须重新向服务端要一次地址（relay + HLS），**不能复用** VLC 拿到的那个 URL。
    /// **时移模式下禁止降级**：降级请求 /tv/play 拿到的是直播地址，会让用户的
    /// 回看静默变成直播（审计 P1-2）。时移失败只报错。
    private func fallbackToAVPlayer() async {
        guard timeshiftURL == nil else {
            loading = false
            loadingWatchdog?.cancel()
            loadingWatchdog = nil
            if errorText == nil {
                errorText = "时移（回看）播放失败，未自动切到直播。"
            }
            return
        }
        if fallbackInFlight { return }
        fallbackInFlight = true
        let epoch = playEpoch
        let channelId = active.id
        usingVLC = false
        vlc.stop()
        player?.pause()
        player = nil
        loading = true
        errorText = nil
        sawPlaybackState = false
        bufferingSince = nil
        lastStateAt = Date()
        loadingWatchdog?.cancel()
        loadingWatchdog = nil
        armWatchdog(epoch: epoch, channelId: channelId)

        do {
            let info = try await session.api.playForAVPlayer(
                channelId: channelId, streamId: streamId)
            guard epoch == playEpoch, active.id == channelId else { return }
            guard let u = session.api.url(info.url) else {
                errorText = "播放地址无效"
                loading = false
                loadingWatchdog?.cancel()
                return
            }
            // 服务端没配 ffmpeg 时 relay 也只能给裸 TS，这时候降级没有意义，
            // 给出和主路径一致的原因，别让用户以为换个内核就能好。
            if info.kind == "ts" {
                errorText = "VLC 播放失败，且服务端未启用转封装（ffmpeg），无法降级到 AVPlayer。\n请管理员在 config.yaml 里配置 transcode.ffmpeg 后重启服务。"
                loading = false
                loadingWatchdog?.cancel()
                return
            }
            playURL = u
            playUA = info.ua
            playHeaders = info.playHeaders(defaultUA: "LITV/1.0 (iOS)")
            playMode = info.mode
            playKind = info.kind
            startAVPlayer(u, epoch: epoch, channelId: channelId)
        } catch {
            guard epoch == playEpoch, active.id == channelId else { return }
            errorText = "VLC 播放失败，降级 AVPlayer 也没拿到地址：" + error.localizedDescription
            loading = false
            loadingWatchdog?.cancel()
        }
    }

    /// AVPlayer 兜底路径（也是 VLCKit 不可用时的唯一路径）。
    /// 加载完成（readyToPlay）才收 loading 并上报 startup_ms；失败/断网由 watcher 处理。
    private func startAVPlayer(_ u: URL, epoch: Int, channelId: Int64, retryStart: Int = 0) {
        var hdrs: [String: String] = [:]
        for (k, v) in playHeaders {
            // 头名/头值里带换行会破坏 HTTP 请求（头注入 / 请求被拒），直接丢弃这一项
            let badKey = k.isEmpty || k.contains("\n") || k.contains("\r")
            let badValue = v.isEmpty || v.contains("\n") || v.contains("\r")
            if !badKey && !badValue { hdrs[k] = v }
        }
        // 直播列表强制刷新：与 Android 的 prefs.hlsNoCache 对齐。
        // 只有 AVPlayer 这条路能带自定义头；VLCKit 只有 UA/Referer。
        if session.hlsNoCache { hdrs["Cache-Control"] = "no-cache" }
        let item: AVPlayerItem
        if hdrs.isEmpty {
            item = AVPlayerItem(url: u)
        } else {
            // AVURLAssetHTTPHeaderFieldsKey 是 AVFoundation 的私有但长期稳定的键
            // （App Store 上也长期使用；无公开替代方案）。保留，勿改为公开 API 猜测。
            let asset = AVURLAsset(url: u, options: ["AVURLAssetHTTPHeaderFieldsKey": hdrs])
            item = AVPlayerItem(asset: asset)
        }
        let p = AVPlayer(playerItem: item)
        p.isMuted = muted
        // 失败必须能被看到：item.status 变 .failed 和 failedToPlayToEndTime 都要接住。
        // 有限重试/退避/断网恢复在 AVPlayerWatcher 内实现，重试通过 onRetry 回调重建 AVPlayer。
        let watcher = AVPlayerWatcher()
        watcher.watch(p, onReady: { [epoch, channelId] in
            Task { @MainActor in
                guard epoch == playEpoch, active.id == channelId else { return }
                sawPlaybackState = true
                lastStateAt = Date()
                bufferingSince = nil
                loading = false
                errorText = nil
                loadingWatchdog?.cancel()
                loadingWatchdog = nil
            }
        }, onFail: { [epoch, channelId] reason in
            Task { @MainActor in
                guard epoch == playEpoch, active.id == channelId else { return }
                sawPlaybackState = true
                lastStateAt = Date()
                errorText = reason
                // 报错时一定要把转圈收掉：errorOverlay 的「重试」按钮条件是 if !loading
                loading = false
                loadingWatchdog?.cancel()
                loadingWatchdog = nil
            }
        }, onRetry: { [epoch, channelId] attempt in
            Task { @MainActor in
                guard epoch == playEpoch, active.id == channelId, timeshiftURL == nil else { return }
                LITVLog.info(LITVLog.player, "AVPlayer 第 \(attempt) 次重试")
                avWatcher?.stop()
                avWatcher = nil
                player?.pause()
                player = nil
                loading = true
                errorText = nil
                sawPlaybackState = false
                bufferingSince = nil
                lastStateAt = Date()
                startAVPlayer(u, epoch: epoch, channelId: channelId, retryStart: attempt)
            }
        }, retryStart: retryStart)
        avWatcher = watcher
        lastStateAt = Date()
        armWatchdog(epoch: epoch, channelId: channelId)
        p.play()
        player = p
        // 注意：这里不再立即 loading = false；由 watcher 的 onReady 在
        // readyToPlay 后才收圈并触发 startup_ms 上报。
    }
}
