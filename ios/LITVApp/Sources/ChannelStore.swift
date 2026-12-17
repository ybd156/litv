import CryptoKit
import Foundation

/// 客户端自己解析频道（与 Android 的 `M3uClient` 同策略）。
///
/// 服务端只下发「源 m3u 地址 + 显示规则」的加密信封（绑定设备、60 秒有效），
/// 客户端解开后自己拉 m3u、解析、按规则过滤，并把结果连同版本号缓存到磁盘。
/// 版本没变就不重下；服务端换源时 bump channels_version，这才触发更新。
///
/// 解析规则必须与 `edge/scripts/build.mjs` 一致，否则同一个台在管理台和客户端
/// 是两个 stable_key，屏蔽/改名就对不上。
final class ChannelStore {
    static let shared = ChannelStore()

    struct Parsed {
        var version: String
        var channels: [Channel]
        /// 频道 id → 直连地址（客户端模式下不再走 /tv/play）
        var urlById: [Int64: String]
        /// 频道 id → 播放头（UA / Referer）
        var headersById: [Int64: [String: String]]
    }

    private(set) var current: Parsed?
    /// 最近一次解析失败的原因（线程安全：读写都经过 lock）。
    private var lastErrorValue: String?
    var lastError: String? {
        lock.lock(); defer { lock.unlock() }
        return lastErrorValue
    }
    private var loading = false
    private let lock = NSLock()
    /// 加载中重入的 completion：等本次加载完成一起回调，避免拿到旧 current 或丢回调。
    private var pendingCompletions: [(Parsed?) -> Void] = []

    func url(of channelId: Int64) -> String? {
        lock.lock(); defer { lock.unlock() }
        return current?.urlById[channelId]
    }

    func headers(of channelId: Int64) -> [String: String] {
        lock.lock(); defer { lock.unlock() }
        return current?.headersById[channelId] ?? [:]
    }

    /// 诊断用：本地表里有多少条「id → 地址」。
    /// -1 = current 还是 nil（解析没成功）。
    func urlCount() -> Int {
        lock.lock(); defer { lock.unlock() }
        return current?.urlById.count ?? -1
    }

    /// 诊断用：本地表里有没有这个 id
    func has(_ channelId: Int64) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return current?.urlById[channelId] != nil
    }

    private func cacheURL() -> URL? {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first?
            .appendingPathComponent("channels_client.json")
    }

    /// 入口：拉信封 → 解密 → 版本比对 → 拉源解析 → 缓存。
    /// 任何一步失败都回调 nil，调用方回落到服务端下发的频道。
    func load(session: Session, dlKey: String, done: @escaping (Parsed?) -> Void) {
        lock.lock()
        if loading {
            // 重入：排队等本次加载结束后统一回调（不立即拿可能过期的 current）。
            pendingCompletions.append(done)
            lock.unlock()
            return
        }
        loading = true
        lock.unlock()

        Task.detached(priority: .utility) { [weak self] in
            guard let self else { return }
            let result = await self.build(session: session, dlKey: dlKey)
            self.lock.lock()
            self.loading = false
            if let r = result { self.current = r }
            let waiting = self.pendingCompletions
            self.pendingCompletions.removeAll()
            self.lock.unlock()
            if let r = result {
                LITVLog.info(LITVLog.channel, "就绪 \(r.channels.count) 个 / 版本 \(r.version)")
            } else {
                LITVLog.info(LITVLog.channel, "失败，回落服务端频道")
            }
            await MainActor.run {
                done(result)
                waiting.forEach { $0(result) }
            }
        }
    }

    // MARK: - 内部

    private func setError(_ message: String?) {
        lock.lock()
        lastErrorValue = message
        lock.unlock()
    }

    private func build(session: Session, dlKey: String) async -> Parsed? {
        LITVLog.debug(LITVLog.channel, "build 开始")
        guard let env = try? await session.api.channelSrc() else {
            setError("拉取源配置失败（/tv/channel-src 请求出错）")
            LITVLog.info(LITVLog.channel, "拉取 channel-src 失败")
            return readCache()
        }
        guard let payload = decrypt(env: env, dlKey: dlKey) else {
            setError("解密源配置失败")
            LITVLog.info(LITVLog.channel, "解密失败")
            return readCache()
        }

        let version = payload["version"] as? String ?? "0"
        // 缓存必须看年龄：里面存的是**流地址**，签名会过期（几分钟到几小时）。
        // 只比 version 不够 —— 版本没变但地址早失效了，表现是启动就播不了
        // （AVPlayer 报 "resource unavailable"）。4 小时后强制重新拉源。
        if let cached = readCache(), cached.version == version,
           let cu = cacheURL(),
           let attrs = try? FileManager.default.attributesOfItem(atPath: cu.path),
           let mtime = attrs[.modificationDate] as? Date,
           Date().timeIntervalSince(mtime) < 4 * 3600 {
            LITVLog.debug(LITVLog.channel,
                          "命中缓存 v\(version) \(cached.channels.count) 个（\(Int(Date().timeIntervalSince(mtime)))s 前）")
            return cached
        }

        guard let urls = payload["urls"] as? [[String: Any]] else {
            setError("源配置里没有 urls 字段")
            LITVLog.info(LITVLog.channel, "没有 urls 字段")
            return nil
        }
        LITVLog.debug(LITVLog.channel, "v\(version) 源数 \(urls.count)")
        let policy = payload["policy"] as? [String: Any]
        let hiddenGroups = Set((policy?["groups_hidden"] as? [String]) ?? [])
        let hiddenChannels = Set((policy?["channels_hidden"] as? [String]) ?? [])

        var merged: [String: Channel] = [:]
        var urlById: [Int64: String] = [:]
        var headersById: [Int64: [String: String]] = [:]
        var fetchFailed = 0
        let transport = await session.httpTransport

        for u in urls {
            guard let urlStr = u["url"] as? String else { continue }
            let t0 = Date()
            do {
                let text = try await fetchText(urlStr,
                                               ua: u["ua"] as? String ?? "",
                                               referer: u["referer"] as? String ?? "",
                                               transport: transport)
                LITVLog.debug(LITVLog.channel,
                              "源 #\(u["id"] ?? "?") 拉到 \(text.count) 字节，耗时 \(Int(Date().timeIntervalSince(t0) * 1000))ms")
                Self.merge(text: text, into: &merged, urlById: &urlById, headersById: &headersById,
                           defaultUA: u["ua"] as? String ?? "",
                           defaultReferer: u["referer"] as? String ?? "")
            } catch {
                fetchFailed += 1
                LITVLog.info(LITVLog.channel,
                             "源 #\(u["id"] ?? "?") 拉取失败 \(error.localizedDescription)，耗时 \(Int(Date().timeIntervalSince(t0) * 1000))ms")
            }
        }

        let kept = merged.values.filter {
            !hiddenGroups.contains($0.group) && !hiddenChannels.contains($0.name)
        }
        LITVLog.info(LITVLog.channel,
                     "merge \(merged.count) 个，保留 \(kept.count) 个（屏蔽组 \(hiddenGroups.count) 条，拉源失败 \(fetchFailed)/\(urls.count)）")
        if kept.isEmpty {
            setError("解析后频道为空（拉源失败 \(fetchFailed)/\(urls.count)，或全被屏蔽规则滤掉）")
            return readCache()
        }
        setError(nil)

        let keepIds = Set(kept.map { $0.id })
        urlById = urlById.filter { keepIds.contains($0.key) }
        headersById = headersById.filter { keepIds.contains($0.key) }

        let parsed = Parsed(version: version, channels: kept.sorted { $0.number < $1.number },
                            urlById: urlById, headersById: headersById)
        writeCache(parsed)
        return parsed
    }

    /// 解服务端信封：`enc` = 密文||16 字节 tag，`iv` 12 字节。
    private func decrypt(env: [String: Any], dlKey: String) -> [String: Any]? {
        if (env["v"] as? Int ?? 0) != 1 { return env }   // v=0 就是明文
        guard let ivB64 = env["iv"] as? String, let encB64 = env["enc"] as? String,
              let iv = Data(base64Encoded: ivB64), let enc = Data(base64Encoded: encB64),
              let key = Data(base64Encoded: dlKey), key.count == 32, iv.count == 12,
              enc.count > 16 else { return nil }
        let ct = enc.prefix(enc.count - 16)
        let tag = enc.suffix(16)
        do {
            let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: iv),
                                            ciphertext: ct, tag: tag)
            let plain = try AES.GCM.open(box, using: SymmetricKey(data: key))
            return try JSONSerialization.jsonObject(with: plain) as? [String: Any]
        } catch {
            LITVLog.error(LITVLog.channel, "解密失败 \(error.localizedDescription)")
            return nil
        }
    }

    private func fetchText(_ url: String, ua: String, referer: String,
                           transport: URLSession) async throws -> String {
        guard let u = URL(string: url) else { throw URLError(.badURL) }
        var req = URLRequest(url: u)
        // 与 API 请求一致 15 秒超时（audit：按导入 transport 且 15s 超时）
        req.timeoutInterval = 15
        // **必须强制回源**：源 m3u 的响应头是 `cache-control: max-age=86400`，
        // 但里面分片 URL 的 timestamp 签名只有几分钟有效。
        // 用默认策略会一直拿到 CDN 缓存里的过期列表 → 分片 0 字节 →「播一下卡一下」。
        req.cachePolicy = .reloadIgnoringLocalCacheData
        // 头值里的换行必须是合法 HTTP header（URLError 会抛出），提前过滤避免崩溃风险
        if !ua.isEmpty && !ua.contains("\n") && !ua.contains("\r") {
            req.setValue(ua, forHTTPHeaderField: "User-Agent")
        }
        if !referer.isEmpty && !referer.contains("\n") && !referer.contains("\r") {
            req.setValue(referer, forHTTPHeaderField: "Referer")
        }
        let (data, _) = try await transport.data(for: req)
        return String(data: data, encoding: .utf8) ?? ""
    }

    // MARK: - 解析

    static func normalizeName(_ name: String) -> String {
        var out = ""
        for ch in name.lowercased() {
            guard let c = ch.unicodeScalars.first?.value else { continue }
            if c <= 32 || c == 92 || c == 47 || c == 124 || c == 183 { continue }
            if ch == "-" || ch == "_" || ch == "." { continue }
            out.append(ch)
        }
        return out
    }

    /// 频道 id 必须**跨进程稳定**。
    ///
    /// 以前这里是 `Int64(abs(key.hashValue) % 2_000_000_000) + 1`，而 Swift 的
    /// `hashValue` 每次进程启动都带随机种子 —— 二次启动时缓存里的 id 与本次解析
    /// 结果对不上，`url(of:)` 返回 nil，播放就回落到 `/tv/play`（那里是构建时
    /// 抓的旧域名；域名被污染时表现为「A server with the specified hostname
    /// could not be found」）。
    ///
    /// FNV-1a：同一个 key 永远得到同一个 id。
    static func stableId(_ key: String) -> Int64 {
        var h: UInt32 = 2_166_136_261
        for b in key.utf8 {
            h ^= UInt32(b)
            h = h &* 16_777_619
        }
        return Int64(h % 2_000_000_000) + 1
    }

    /// 缓存里的 id 是按哪套算法算出来的。算法一变就不认旧缓存，
    /// 否则会拿到一批永远对不上号的 id。
    /// 2 → 稳定 id；3 → 频道 headers 加入源级 UA/Referer 兜底；
    /// 4 → 支持 TXT 源（`分组,#genre#` + `频道名,地址`）。
    ///
    /// 4 必须带上：旧缓存是按"M3U only"的解析器写的，TXT 源在里面一条频道
    /// 都没有；算法号不变就会一直命中那份空表，升级了也看不到台。
    static let cacheAlgo = 4

    static func merge(text rawText: String, into merged: inout [String: Channel],
                      urlById: inout [Int64: String],
                      headersById: inout [Int64: [String: String]],
                      defaultUA: String = "",
                      defaultReferer: String = "") {
        // 统一去掉 UTF-8 BOM：US/BOM 源在首行分组名/TXT 判定/M3U 首行上都会因此失配。
        var text = rawText
        while text.hasPrefix("\u{FEFF}") { text.removeFirst() }
        // ★ 先判格式，再分流。
        //
        // 以前这里只有 M3U 一条路：不是 `#EXTINF` 开头的地址行一律被
        // `if !pending { continue }` 丢掉。于是 TXT 源（国内 IPTV 的主流
        // 形态：`分组,#genre#` + `频道名,地址`）整份被跳过 —— 一条频道都
        // 构造不出来，用户看到的就是「这个源没识别出来」。
        //
        // 判据逐条对齐 edge/scripts/build.mjs 的 detectFormat 与
        // server/internal/parse 的 Detect：名字必须与 D1 里 channels.name
        // 一致，否则按名字下发的屏蔽清单（policy.channels_hidden）会全部失效。
        if detectFormat(text) == "txt" {
            mergeTXT(text, into: &merged, urlById: &urlById, headersById: &headersById,
                     defaultUA: defaultUA, defaultReferer: defaultReferer)
            return
        }
        mergeM3U(text, into: &merged, urlById: &urlById, headersById: &headersById,
                 defaultUA: defaultUA, defaultReferer: defaultReferer)
    }

    /// 格式嗅探：与 build.mjs 的 detectFormat、server 的 parse.Detect 同一套判据。
    static func detectFormat(_ text: String) -> String {
        var t = text
        if t.hasPrefix("\u{FEFF}") { t.removeFirst() }
        t = t.trimmingCharacters(in: .whitespacesAndNewlines)
        if t.isEmpty { return "empty" }
        guard let first = t.first else { return "empty" }
        if first == "{" || first == "[" { return "json" }
        if first == "<" { return "html" }
        let head = String(t.prefix(512))
        if head.contains("#EXTM3U") || head.contains("#EXTINF") { return "m3u" }
        if head.contains("#genre#") { return "txt" }
        for line in head.components(separatedBy: .newlines)
        where line.contains(",") && line.contains("://") {
            return "txt"
        }
        return "unknown"
    }

    static func mergeM3U(_ rawText: String, into merged: inout [String: Channel],
                         urlById: inout [Int64: String],
                         headersById: inout [Int64: [String: String]],
                         defaultUA: String, defaultReferer: String) {
        var name = "", tvgId = "", logo = "", group = "", ua = "", referer = ""
        var pending = false
        let text = rawText.hasPrefix("\u{FEFF}") ? String(rawText.dropFirst()) : rawText

        for raw in text.components(separatedBy: .newlines) {
            let line = raw.trimmingCharacters(in: .whitespaces)
            if line.isEmpty || line.hasPrefix("#EXTM3U") { continue }
            if line.hasPrefix("#EXTINF") {
                let (head, nm) = splitExtinf(line)
                name = nm.trimmingCharacters(in: .whitespaces)
                tvgId = attr(head, "tvg-id")
                logo = attr(head, "tvg-logo")
                group = attr(head, "group-title")
                ua = ""; referer = ""
                pending = true
                continue
            }
            if line.hasPrefix("#EXTGRP:") {
                if pending && group.isEmpty {
                    group = String(line.dropFirst("#EXTGRP:".count)).trimmingCharacters(in: .whitespaces)
                }
                continue
            }
            if line.hasPrefix("#EXTVLCOPT:") {
                let opt = String(line.dropFirst("#EXTVLCOPT:".count))
                if pending, let eq = opt.firstIndex(of: "=") {
                    let k = opt[..<eq].trimmingCharacters(in: .whitespaces).lowercased()
                    let v = opt[opt.index(after: eq)...].trimmingCharacters(in: .whitespaces)
                    if k == "http-user-agent" { ua = v }
                    else if k == "http-referrer" || k == "http-referer" { referer = v }
                }
                continue
            }
            if line.hasPrefix("#") { continue }
            if !pending { continue }

            putChannel(name: name, tvgId: tvgId, logo: logo, group: group,
                       url: line, ua: ua, referer: referer,
                       defaultUA: defaultUA, defaultReferer: defaultReferer,
                       merged: &merged, urlById: &urlById, headersById: &headersById)
            pending = false
        }
    }

    /// TXT 源：`分组,#genre#` 切组，`频道名,地址` 一条频道。
    ///
    /// 与 build.mjs 的 parseTXT 严格一致（不做 `$` 后缀剥离、不做额外过滤）——
    /// 服务端的 channels.name 就是那套规则算出来的，这里多改一处就会让
    /// 按名字下发的屏蔽/改名对不上。
    static func mergeTXT(_ rawText: String, into merged: inout [String: Channel],
                         urlById: inout [Int64: String],
                         headersById: inout [Int64: [String: String]],
                         defaultUA: String, defaultReferer: String) {
        var group = "未分组"
        let text = rawText.hasPrefix("\u{FEFF}") ? String(rawText.dropFirst()) : rawText
        for raw in text.components(separatedBy: .newlines) {
            let line = raw.trimmingCharacters(in: .whitespaces)
            if line.isEmpty || line.hasPrefix("#") { continue }

            if line.contains("#genre#") {
                let head = line.split(separator: ",", maxSplits: 1,
                                      omittingEmptySubsequences: false)[0]
                let g = String(head)
                    .replacingOccurrences(of: "#genre#", with: "")
                    .trimmingCharacters(in: .whitespaces)
                if !g.isEmpty { group = g }
                continue
            }

            let (name, url) = splitNameURL(line)
            if name.isEmpty {
                // 首行可能直接是分组名（无 #genre#）：如 `央视频道` 后跟频道行
                if !line.contains(",") { group = line; continue }
                continue
            }
            if url.isEmpty || !looksLikeURL(url) { continue }

            putChannel(name: name, tvgId: "", logo: "", group: group,
                       url: url, ua: "", referer: "",
                       defaultUA: defaultUA, defaultReferer: defaultReferer,
                       merged: &merged, urlById: &urlById, headersById: &headersById)
        }
    }

    /// 与 parse.go / build.mjs 同一份协议白名单。
    static let urlProtocols = [
        "http://", "https://", "rtsp://", "rtmp://", "rtp://", "udp://",
        "rtp2://", "p3p://", "p2p://", "mitv://", "igmp://", "file://",
    ]

    static func looksLikeURL(_ s: String) -> Bool {
        let t = s.trimmingCharacters(in: .whitespaces).lowercased()
        return urlProtocols.contains { t.hasPrefix($0) }
    }

    /// 把 `名字,地址` 拆开：从右往左找第一个后面紧跟协议头的逗号
    /// （频道名里可能带逗号，地址也可能是 `rtp://239.1.1.1:5002` 这种）。
    static func splitNameURL(_ line: String) -> (String, String) {
        var idx = line.endIndex
        while idx > line.startIndex {
            idx = line.index(before: idx)
            guard line[idx] == "," else { continue }
            let rest = String(line[line.index(after: idx)...])
                .trimmingCharacters(in: .whitespaces)
            if looksLikeURL(rest) {
                let name = String(line[..<idx]).trimmingCharacters(in: .whitespaces)
                return (name, rest)
            }
        }
        guard let comma = line.firstIndex(of: ",") else { return ("", "") }
        let name = String(line[..<comma]).trimmingCharacters(in: .whitespaces)
        let url = String(line[line.index(after: comma)...])
            .trimmingCharacters(in: .whitespaces)
        return (name, url)
    }

    /// 构造/合并一条频道（M3U 与 TXT 共用，保证两边的键与 headers 规则一致）。
    private static func putChannel(name: String, tvgId: String, logo: String, group: String,
                                   url: String, ua: String, referer: String,
                                   defaultUA: String, defaultReferer: String,
                                   merged: inout [String: Channel],
                                   urlById: inout [Int64: String],
                                   headersById: inout [Int64: [String: String]]) {
        let key = tvgId.isEmpty ? "name:" + normalizeName(name) : "id:" + tvgId
        let id = Self.stableId(key)
        if merged[key] != nil { return }

        var ch = Channel(id: id, number: merged.count + 1, name: name,
                         group: group.isEmpty ? "未分组" : group,
                         logo: logo, tvgId: tvgId, epgId: tvgId, enabled: true)
        ch.number = merged.count + 1
        merged[key] = ch
        urlById[id] = url
        var h: [String: String] = [:]
        // 频道自己没写 #EXTVLCOPT 时，用**源级别**的 UA/Referer 兜底。
        // 服务端 build 也是这么做的（把源 UA 继承给每条 stream）——
        // 少了这一步，同一条流在 edge 能播、在客户端却是「默认 UA」播不了。
        let effUA = ua.isEmpty ? defaultUA : ua
        let effRef = referer.isEmpty ? defaultReferer : referer
        if !effUA.isEmpty { h["User-Agent"] = effUA }
        if !effRef.isEmpty { h["Referer"] = effRef }
        if !h.isEmpty { headersById[id] = h }
    }

    private static func splitExtinf(_ line: String) -> (String, String) {
        var inQuote = false
        var idx = line.startIndex
        while idx < line.endIndex {
            let c = line[idx]
            if c == "\"" { inQuote.toggle() }
            else if c == ",", !inQuote {
                return (String(line[..<idx]), String(line[line.index(after: idx)...]))
            }
            idx = line.index(after: idx)
        }
        return (line, "")
    }

    private static func attr(_ head: String, _ key: String) -> String {
        var rest = Substring(head)
        while let eq = rest.firstIndex(of: "=") {
            // 只取 `=` 前**最后一个空白分隔的词**。
            // 以前这里是整段 `trimmingCharacters(.whitespaces)`：`head` 的
            // 开头是 `#EXTINF:-1`，于是第一个属性的名字被算成
            // `#EXTINF:-1 tvg-id`，永远比不中 `tvg-id`——
            // M3U 源的第一个属性（通常正是 tvg-id）一律解析成空串，
            // EPG 匹配整批失效，而 `group-title` 因为在第二个属性位置才侥幸正常。
            let name = rest[..<eq]
                .split(whereSeparator: { $0 == " " || $0 == "\t" })
                .last
                .map { $0.lowercased() } ?? ""
            var after = rest[rest.index(after: eq)...]
            guard after.hasPrefix("\"") else { rest = after; continue }
            after = after.dropFirst()
            guard let close = after.firstIndex(of: "\"") else { break }
            let value = String(after[..<close])
            if name == key { return value }
            rest = after[after.index(after: close)...]
        }
        return ""
    }

    private func writeCache(_ p: Parsed) {
        var arr: [[String: Any]] = []
        for ch in p.channels {
            var o: [String: Any] = ["id": ch.id, "n": ch.number, "name": ch.name,
                                    "g": ch.group, "logo": ch.logo, "tvg": ch.tvgId,
                                    "epg": ch.epgId, "url": p.urlById[ch.id] ?? ""]
            if let h = p.headersById[ch.id] { o["h"] = h }
            arr.append(o)
        }
        let root: [String: Any] = ["version": p.version, "algo": Self.cacheAlgo, "channels": arr]
        guard let url = cacheURL(),
              let data = try? JSONSerialization.data(withJSONObject: root) else { return }
        // 原子写避免半截缓存；完整文件保护，减少被离线读取的风险。
        try? data.write(to: url, options: [.atomic, .completeFileProtection])
    }

    private func readCache() -> Parsed? {
        guard let url = cacheURL(), let data = try? Data(contentsOf: url),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (root["algo"] as? Int) == Self.cacheAlgo,
              let arr = root["channels"] as? [[String: Any]], !arr.isEmpty else { return nil }
        var list: [Channel] = []
        var urlById: [Int64: String] = [:]
        var headersById: [Int64: [String: String]] = [:]
        for o in arr {
            let idNum = (o["id"] as? NSNumber)?.int64Value ?? 0
            if idNum == 0 { continue }
            list.append(Channel(id: idNum, number: (o["n"] as? NSNumber)?.intValue ?? 0,
                                name: o["name"] as? String ?? "",
                                group: o["g"] as? String ?? "未分组",
                                logo: o["logo"] as? String ?? "",
                                tvgId: o["tvg"] as? String ?? "",
                                epgId: o["epg"] as? String ?? "", enabled: true))
            if let u = o["url"] as? String, !u.isEmpty { urlById[idNum] = u }
            if let h = o["h"] as? [String: String] { headersById[idNum] = h }
        }
        return list.isEmpty ? nil
            : Parsed(version: root["version"] as? String ?? "0",
                     channels: list, urlById: urlById, headersById: headersById)
    }
}
