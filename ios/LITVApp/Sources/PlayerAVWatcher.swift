import AVKit
import Foundation
import Network

// AVPlayer 失败观察器。2026-11-23 从 PlayerView.swift 整段搬出。
// 纯引用类型：不依赖任何 SwiftUI 状态，只持有 KVO / 通知 token。

/// AVPlayer 的失败观察器。
///
/// 覆盖四类真实故障：
///   1. item.status == .failed —— 源站 403/404、HLS 播放列表解析失败；
///   2. AVPlayerItemFailedToPlayToEndTime —— 直播中途连接断开；
///   3. 播放停滞（timeControlStatus == .waitingToPlayAtSpecifiedRate 超时）—— 断网/源断流；
///   4. NWPathMonitor 检测到网络从不可用恢复 → 立即触发一次重试（不等退避）。
///
/// 重试有上限（`maxRetries`）并指数退避（1s → 2s → 4s，封顶 8s）；重试通过
/// `onRetry(attempt)` 回调让上层重建 AVPlayer（URL 可能已过期，需要重新取）。
/// 上层替换 observer 时会调用 `stop()`，所以不会出现两套观察同时回调。
final class AVPlayerWatcher {

    private var statusObs: NSKeyValueObservation?
    private var endObs: NSObjectProtocol?
    private var rateObs: NSKeyValueObservation?
    private var pathMonitor: NWPathMonitor?
    private let pathQueue = DispatchQueue(label: "litv.avplayer.path")
    private var networkWasDown = false

    /// 重试上限与退避。真机验证项：断网 30s 内恢复应能自动起播。
    private let maxRetries = 3
    private var retryAttempt = 0
    private var retryWork: DispatchWorkItem?
    private var stalledSince: Date?
    private var stallTimer: DispatchSourceTimer?
    private var stopped = false

    /// 开始观察，兼容旧调用（无 onReady / onRetry 时只报失败）。
    /// onReady / onFail / onRetry 一律在主队列回调。
    ///
    /// `retryStart`：上一次重建时已经用掉的重试次数。上层每次 `onRetry(attempt)`
    /// 都会新建 AVPlayer 与新的 watcher，必须把 `attempt` 传真来，重试次数跨重建
    /// 累计封顶（否则每次重建都从 0 开始，等于无限重试）。
    func watch(_ player: AVPlayer,
               onReady: (() -> Void)? = nil,
               onFail: @escaping (String) -> Void,
               onRetry: ((Int) -> Void)? = nil,
               retryStart: Int = 0) {
        stop()
        stopped = false
        retryAttempt = max(0, retryStart)
        guard let item = player.currentItem else {
            DispatchQueue.main.async { onFail("播放失败：没有可播放的媒体") }
            return
        }

        statusObs = item.observe(\.status, options: [.new]) { [weak self] observed, _ in
            switch observed.status {
            case .readyToPlay:
                DispatchQueue.main.async {
                    guard let self = self, !self.stopped else { return }
                    self.clearRetry()
                    onReady?()
                }
            case .failed:
                let why = observed.error?.localizedDescription ?? "未知错误"
                self?.handleFailure("播放失败：\(why)", onFail: onFail, onRetry: onRetry)
            default:
                break
            }
        }

        endObs = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemFailedToPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] note in
            let err = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
            self?.handleFailure("播放中断：\(err?.localizedDescription ?? "连接已断开")",
                                onFail: onFail, onRetry: onRetry)
        }

        // 进入 waiting 状态且持续 10 秒：判定停滞 → 交给有限重试。
        rateObs = player.observe(\.timeControlStatus, options: [.new]) { [weak self] p, _ in
            let status = p.timeControlStatus
            DispatchQueue.main.async {
                guard let self = self, !self.stopped else { return }
                switch status {
                case .waitingToPlayAtSpecifiedRate:
                    if self.stalledSince == nil { self.stalledSince = Date() }
                    self.startStallTimer(onFail: onFail, onRetry: onRetry)
                case .playing:
                    // 不重置 retryAttempt：播放几秒就断的流不能靠「成功过」把上限清零
                    self.stalledSince = nil
                    self.stopStallTimer()
                default:
                    break
                }
            }
        }

        // 断网恢复：网络从无到有且当前处于失败/重试阶段 → 立刻重试一次。
        let monitor = NWPathMonitor()
        pathMonitor = monitor
        monitor.pathUpdateHandler = { [weak self] path in
            let nowAvailable = path.status == .satisfied
            DispatchQueue.main.async {
                guard let self = self, !self.stopped else { return }
                let wasDown = self.networkWasDown
                self.networkWasDown = !nowAvailable
                if nowAvailable && wasDown {
                    self.retryAttempt = 0
                    self.scheduleRetry(immediately: true, onFail: onFail, onRetry: onRetry)
                }
            }
        }
        monitor.start(queue: pathQueue)
    }

    private func startStallTimer(onFail: @escaping (String) -> Void,
                                 onRetry: ((Int) -> Void)?) {
        guard stallTimer == nil else { return }
        let timer = DispatchSource.makeTimerSource(queue: .main)
        timer.schedule(deadline: .now() + 1, repeating: 1)
        timer.setEventHandler { [weak self] in
            guard let self = self, !self.stopped else { return }
            guard let since = self.stalledSince, Date().timeIntervalSince(since) >= 10 else { return }
            self.stalledSince = nil
            self.stopStallTimer()
            self.handleFailure("播放卡顿：10 秒没有拉到数据", onFail: onFail, onRetry: onRetry)
        }
        stallTimer = timer
        timer.resume()
    }

    private func stopStallTimer() {
        stallTimer?.cancel()
        stallTimer = nil
    }

    private func clearRetry() {
        retryWork?.cancel()
        retryWork = nil
    }

    private func handleFailure(_ reason: String,
                               onFail: @escaping (String) -> Void,
                               onRetry: ((Int) -> Void)?) {
        DispatchQueue.main.async { [weak self] in
            guard let self = self, !self.stopped else { return }
            self.stopStallTimer()
            if onRetry != nil && self.retryAttempt < self.maxRetries {
                onFail(reason)
                self.scheduleRetry(immediately: false, onFail: onFail, onRetry: onRetry)
            } else {
                if onRetry != nil && self.retryAttempt >= self.maxRetries {
                    onFail("\(reason)\n已自动重试 \(self.maxRetries) 次仍失败，请检查网络或稍后手动重试")
                } else {
                    onFail(reason)
                }
            }
        }
    }

    private func scheduleRetry(immediately: Bool,
                               onFail: @escaping (String) -> Void,
                               onRetry: ((Int) -> Void)?) {
        guard let onRetry = onRetry else { return }
        guard retryAttempt < maxRetries, retryWork == nil else { return }
        retryAttempt += 1
        let attempt = retryAttempt
        let delay: TimeInterval = immediately ? 0 : min(8.0, pow(2.0, Double(attempt - 1)))
        let work = DispatchWorkItem { [weak self] in
            guard let self = self, !self.stopped else { return }
            self.retryWork = nil
            guard attempt <= self.maxRetries else {
                onFail("重试 \(self.maxRetries) 次仍失败，请检查网络或稍后重试")
                return
            }
            onRetry(attempt)
        }
        retryWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
    }

    /// 摘掉所有观察（幂等）。必须成对调用，否则 item 释放后再回调会崩。
    func stop() {
        stopped = true
        statusObs?.invalidate()
        statusObs = nil
        rateObs?.invalidate()
        rateObs = nil
        if let obs = endObs {
            NotificationCenter.default.removeObserver(obs)
            endObs = nil
        }
        pathMonitor?.cancel()
        pathMonitor = nil
        clearRetry()
        stopStallTimer()
        stalledSince = nil
    }

    deinit { stop() }
}
