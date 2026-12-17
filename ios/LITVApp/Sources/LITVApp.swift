import SwiftUI
import AVFoundation

@main
struct LITVApp: App {
    @StateObject private var session = Session()

    init() {
        // 音频会话必须显式设成 .playback，否则默认是 .soloAmbient：
        //   · 受 iPhone 侧边静音键影响（拨到静音就完全没声音）
        //   · 锁屏或来电打断后不会自动恢复
        // 视频播放类 App 必须走 playback（与 Android 的 AudioAttributes USAGE_MEDIA 对应）。
        do {
            let audio = AVAudioSession.sharedInstance()
            try audio.setCategory(.playback, mode: .moviePlayback, options: [])
            try audio.setActive(true)
        } catch {
            LITVLog.error(LITVLog.app, "配置音频会话失败 \(error.localizedDescription)")
        }
        // 系统级音频打断/路由变化 → 转成 App 内通知，由 PlayerView 按暂停前状态恢复。
        AudioSessionObserver.shared.start()

        // 台标（tvg-logo）由 AsyncImage 加载，走的是系统 URLCache。
        // 默认磁盘只有 10MB，几百张台标很容易被挤掉 —— 表现是「台标一会有一会没有」。
        // 调到 32MB 内存 / 256MB 磁盘后，台标基本一次加载就能长期命中。
        //
        // 注意：这**不影响播放器**。播放器的「不吃缓存」是在请求头里显式带
        // `Cache-Control: no-cache`（见 ExoEngine / PlayerView.startAVPlayer），
        // 和 URLCache 是两套东西。节目单另有自己的文件缓存（EpgStore，24 小时）。
        URLCache.shared = URLCache(
            memoryCapacity: 32 * 1024 * 1024,
            diskCapacity: 256 * 1024 * 1024,
            diskPath: "litv_http_cache"
        )
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(session)
                .preferredColorScheme(.dark)
                .onAppear {
                    #if DEBUG
                    // R07 回归：DEBUG 下开局跑一遍服务端响应 fixture，
                    // 解码一旦回归就在控制台立刻看到，不用等真机发现节目单空白。
                    let fails = DecodeFixtures.check()
                    if fails.isEmpty {
                        print("[LITV] R07 fixture 全部通过")
                    } else {
                        for f in fails { print("[LITV] R07 fixture 失败: \(f)") }
                    }
                    #endif
                    session.bootstrap()
                }
        }
    }
}

extension Notification.Name {
    /// 音频被打断（来电、闹钟、Siri、耳机拔出）开始/结束。
    static let litvAudioInterruptionBegan = Notification.Name("litv.audio.interruption.began")
    static let litvAudioInterruptionEnded = Notification.Name("litv.audio.interruption.ended")
}

/// 监听 AVAudioSession 的 interruption / routeChange 通知并转发。
///
/// 规则：只有系统明确给出 `.shouldResume` 时才自动恢复；用户手动暂停或切后台
/// 造成的暂停不会因为这个通知被重新拉起（玩家状态在 PlayerView 里判定）。
final class AudioSessionObserver {
    static let shared = AudioSessionObserver()
    private var tokens: [NSObjectProtocol] = []
    private var routePausedByUnplug = false

    func start() {
        guard tokens.isEmpty else { return }
        let nc = NotificationCenter.default
        let session = AVAudioSession.sharedInstance()
        tokens.append(nc.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: session, queue: .main
        ) { note in
            guard let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
                  let type = AVAudioSession.InterruptionType(rawValue: raw) else { return }
            switch type {
            case .began:
                nc.post(name: .litvAudioInterruptionBegan, object: nil)
            case .ended:
                let optsRaw = note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
                let opts = AVAudioSession.InterruptionOptions(rawValue: optsRaw)
                if opts.contains(.shouldResume) {
                    try? session.setActive(true)
                    nc.post(name: .litvAudioInterruptionEnded, object: nil)
                }
            @unknown default:
                break
            }
        })
        tokens.append(nc.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: session, queue: .main
        ) { [weak self] note in
            guard let raw = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
                  let reason = AVAudioSession.RouteChangeReason(rawValue: raw) else { return }
            switch reason {
            case .oldDeviceUnavailable:
                // 耳机拔出：按系统建议暂停，之后插回/新设备接入且此前是自动暂停的才恢复
                self?.routePausedByUnplug = true
                nc.post(name: .litvAudioInterruptionBegan, object: nil)
            case .newDeviceAvailable:
                if self?.routePausedByUnplug == true {
                    self?.routePausedByUnplug = false
                    try? session.setActive(true)
                    nc.post(name: .litvAudioInterruptionEnded, object: nil)
                }
            default:
                break
            }
        })
    }

    deinit {
        let nc = NotificationCenter.default
        tokens.forEach { nc.removeObserver($0) }
        tokens.removeAll()
    }
}

struct RootView: View {
    @EnvironmentObject var session: Session

    var body: some View {
        Group {
            // 注意：不能用 token 是否为空来判断"已登录"。
            // 设备注册后服务端**立刻返回 token**，但状态还是 pending——
            // 拿这个 token 调接口一律被拒（2003）。必须等管理员批准。
            //
            // 但反过来必须看 token：**重签安装会让 Keychain 里的旧 token 读不到**
            // （Sideloadly 换签名后访问组变了），而 isBound 存在 UserDefaults 会保留下来，
            // 于是进了主界面却什么都拉不到（「总频道 0」）。
            // 凭据没了就回绑定页重新绑，别让用户对着空列表猜。
            if session.isBound && !session.token.isEmpty {
                // 底部四 tab，与 Android 端保持一致：
                // 播放 / 频道 / 遥控器 / 设置
                RootTabs()
            } else {
                BindView()
            }
        }
        .background(Color(red: 0.043, green: 0.055, blue: 0.067).ignoresSafeArea())
    }
}
