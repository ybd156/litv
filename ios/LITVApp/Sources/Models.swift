import Foundation

// 与服务端 docs/design/01-API.md 严格对齐。
// 注意：服务端用 snake_case，这里统一用 CodingKeys 映射，不改服务端。
//
// R07：Swift **合成**的 Decodable 对非可选属性仍然要求 key 存在。
// 属性上写 `= 默认值` 只是 Swift 内部的初始化值，不是 JSON 缺省解码规则：
// 少一个键就直接 throw，整个响应在 ApiClient.send 里变成"解析失败"。
// 所以每个 DTO 都写了显式 `init(from:)`，逐字段 decodeIfPresent 回落到默认值。
//
// 这些 `init(from:)` 一律放在 extension 里。写进结构体本体的话，编译器不再合成
// 成员初始化器，`ServerInfo()` / `DeviceInfo()` / `PlayInfo.PlayChannel()` 这类
// 默认构造调用会一起编译不过（Bootstrap 的属性默认值就用了它们）。

// MARK: - 缺省字段解码

private extension KeyedDecodingContainerProtocol {
    /// 取可缺省字段：键不存在或显式 null 时回落到默认值。
    ///
    /// 只放宽"键不存在/null"，不放宽类型：类型不匹配照样 throw，
    /// 免得把真正的协议不一致（服务端把数字改成字符串之类）静默吞掉。
    ///
    /// 调用处一律给**写明类型**的回落值（`Int64(0)`、`[Channel]()`）而不是裸字面量：
    /// 裸 `0` 在无上下文时会默认推断成 `Int`，赋给 `Int64` 属性就编译不过。
    func litv<T: Decodable>(_ key: Key, _ fallback: T) throws -> T {
        try decodeIfPresent(T.self, forKey: key) ?? fallback
    }
}

// MARK: - 频道

/// 服务端来源：server/internal/store/models.go 的 Channel（json tag 与下面一致），
/// 由 handlers_client_browse.go 的 tvBootstrap / tvEPG / tvChannels 下发。
struct Channel: Codable, Identifiable, Hashable {
    /// 主键。服务端一定会带，缺了就退化成 0
    ///（宁可列表里 id 重复，也不要整页解析失败导致进不去首页）。
    let id: Int64
    var number: Int = 0
    var name: String = ""
    var group: String = ""
    var logo: String = ""
    var tvgId: String = ""
    var epgId: String = ""
    var enabled: Bool = true
    var sort: Int = 0
    var streamCount: Int = 0

    enum CodingKeys: String, CodingKey {
        case id, number, name, group, logo, enabled, sort
        case tvgId = "tvg_id"
        case epgId = "epg_id"
        case streamCount = "stream_count"
    }
}

extension Channel {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.litv(.id, Int64(0))
        number = try c.litv(.number, Int(0))
        name = try c.litv(.name, "")
        group = try c.litv(.group, "")
        logo = try c.litv(.logo, "")
        tvgId = try c.litv(.tvgId, "")
        epgId = try c.litv(.epgId, "")
        enabled = try c.litv(.enabled, true)
        sort = try c.litv(.sort, Int(0))
        streamCount = try c.litv(.streamCount, Int(0))
    }
}

/// 服务端来源：store.ListGroups（repo.go）直接返回 map{"name","count"}。
struct ChannelGroup: Codable, Identifiable, Hashable {
    var id: String { name }
    var name: String
    var count: Int

    enum CodingKeys: String, CodingKey {
        case name, count
    }
}

extension ChannelGroup {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        name = try c.litv(.name, "")
        count = try c.litv(.count, Int(0))
    }
}

// MARK: - 节目单

/// 服务端来源：server/internal/store/models.go 的 EPGProgram，
/// 由 handlers_client_browse.go 的 tvEPG 放进 {"channel":…,"programs":[…]} 的 programs 里。
/// 共享的 HH:mm formatter：以前每个 `timeText` 访问都 new 一个 DateFormatter，
/// 节目单几十行 × 每秒刷新时开销很大。只在主线程 UI 中使用。
private enum EpgProgramFormatting {
    static let timeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "HH:mm"
        return f
    }()
}

struct EpgProgram: Codable, Identifiable, Hashable {
    let id: Int64
    var epgChannelId: Int64 = 0
    var startAt: Int64 = 0
    var endAt: Int64 = 0
    var title: String = ""
    var description: String = ""
    var category: String = ""

    enum CodingKeys: String, CodingKey {
        case id, title, description, category
        case epgChannelId = "epg_channel_id"
        case startAt = "start_at"
        case endAt = "end_at"
    }

    func isNow(at date: Date = Date()) -> Bool {
        let now = Int64(date.timeIntervalSince1970)
        return startAt <= now && endAt > now
    }

    var isNow: Bool { isNow(at: Date()) }

    var timeText: String {
        EpgProgramFormatting.timeFormatter.string(from: Date(timeIntervalSince1970: TimeInterval(startAt)))
    }

    var endTimeText: String {
        EpgProgramFormatting.timeFormatter.string(from: Date(timeIntervalSince1970: TimeInterval(endAt)))
    }
}

extension EpgProgram {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.litv(.id, Int64(0))
        epgChannelId = try c.litv(.epgChannelId, Int64(0))
        startAt = try c.litv(.startAt, Int64(0))
        endAt = try c.litv(.endAt, Int64(0))
        title = try c.litv(.title, "")
        description = try c.litv(.description, "")
        category = try c.litv(.category, "")
    }
}

/// `/api/v1/tv/epg/{id}` 的真实外壳。
///
/// 服务端 handlers_client_browse.go 的 tvEPG 有两个分支，data 都是**对象**而不是数组：
///   频道未关联 EPG：{"channel":{…},"programs":[],"note":"该频道未关联 EPG"}
///   正常：         {"channel":{…},"programs":[{…}]}
/// 历史上 iOS 按 `[EpgProgram]` 解数组，形状对不上，节目单永远是空。
struct EpgResponse: Codable {
    /// 节目单所属频道，服务端给的是完整的 store.Channel。
    var channel: Channel?
    /// 当天节目。ProgramsByXmltvID 返回 `[]EPGProgram{}`，所以通常是 [] 而不是 null。
    var programs: [EpgProgram] = []
    /// 仅"未关联 EPG"分支才有，用来把"没配 EPG"和"当天没数据"区分开。
    var note: String = ""
    /// 节目单所属日期，`YYYY-MM-DD`（**服务端时区**，见 tvEPG 的 start.Format）。
    /// "未关联 EPG"分支与旧服务端都不下发，回落空串。
    var date: String = ""
    /// 当天窗口起点，unix 秒（服务端时区当日 00:00）；缺省 0 = 服务端没给。
    var dayStart: Int64 = 0
    /// 当天窗口终点，unix 秒（次日 00:00，左闭右开）；缺省 0 = 服务端没给。
    var dayEnd: Int64 = 0

    enum CodingKeys: String, CodingKey {
        case channel, programs, note, date
        case dayStart = "day_start"
        case dayEnd = "day_end"
    }
}

extension EpgResponse {
    init(from decoder: Decoder) throws {
        // 先试对象外壳。取不到容器说明 data 整个不是对象（旧文档写的裸数组），
        // 走下面的兜底。
        if let c = try? decoder.container(keyedBy: CodingKeys.self) {
            channel = try c.decodeIfPresent(Channel.self, forKey: .channel)
            programs = try c.litv(.programs, [EpgProgram]())
            note = try c.litv(.note, "")
            // 日边界由服务端按 server.timezone 算好（handlers_client_browse.go 的
            // localDayRange）。缺键不能 throw：未关联 EPG 分支和老服务端都没有这三个键。
            date = try c.litv(.date, "")
            dayStart = try c.litv(.dayStart, Int64(0))
            dayEnd = try c.litv(.dayEnd, Int64(0))
            return
        }
        // 兼容旧形状：docs/design/01-API.md 里还写着 data 是
        // `[{start,end,title,desc}]` 裸数组（文档没跟上 handler 的改动）。
        // 只有"data 不是对象"才会走到这里，不是在放宽未知字段校验。
        let one = try decoder.singleValueContainer()
        programs = try one.decode([EpgProgram].self)
        channel = nil
        note = ""
        date = ""
        dayStart = 0
        dayEnd = 0
    }
}

// MARK: - 首页 / 设备

/// 服务端来源：tvBootstrap 的 now 数组（map{"channel_id","title","start","end"}）。
struct NowPlaying: Codable {
    var channelId: Int64 = 0
    var title: String = ""
    var start: Int64 = 0
    var end: Int64 = 0

    enum CodingKeys: String, CodingKey {
        case title, start, end
        case channelId = "channel_id"
    }
}

extension NowPlaying {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        channelId = try c.litv(.channelId, Int64(0))
        title = try c.litv(.title, "")
        start = try c.litv(.start, Int64(0))
        end = try c.litv(.end, Int64(0))
    }
}

/// 设备配置。服务端来源：devices.config_json 反序列化后的 map。
///
/// 关键：它是**原样透传的 map**（handlers_client_browse.go tvBootstrap 里 `var devCfg map[string]any`）。
/// 设备还没下发配置时 map 是 nil→JSON `null`，配置存在但没填字段时是 `{}`。
/// 两种情况下每个键都可能缺，所以必须逐字段给默认值。
struct DeviceConfig: Codable {
    var decode: String = "auto"
    var bufferMs: Int = 3000
    var aspect: String = "auto"
    var autoplay: Bool = true
    var engine: String = "auto"

    enum CodingKeys: String, CodingKey {
        case decode, aspect, autoplay, engine
        case bufferMs = "buffer_ms"
    }
}

extension DeviceConfig {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        decode = try c.litv(.decode, "auto")
        bufferMs = try c.litv(.bufferMs, Int(3000))
        aspect = try c.litv(.aspect, "auto")
        autoplay = try c.litv(.autoplay, true)
        engine = try c.litv(.engine, "auto")
    }
}

struct DeviceInfo: Codable {
    var id: Int64 = 0
    var name: String = ""
    /// `null`：设备还没下发配置；`{}`：配置是空 map。
    /// 前者解成 nil，后者解成"全默认值的 DeviceConfig"——两者都不是错误。
    var config: DeviceConfig?

    enum CodingKeys: String, CodingKey {
        case id, name, config
    }
}

extension DeviceInfo {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.litv(.id, Int64(0))
        name = try c.litv(.name, "")
        config = try c.decodeIfPresent(DeviceConfig.self, forKey: .config)
    }
}

struct ServerInfo: Codable {
    var version: String = ""
    var name: String = "LITV"

    enum CodingKeys: String, CodingKey {
        case version, name
    }
}

extension ServerInfo {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        version = try c.litv(.version, "")
        name = try c.litv(.name, "LITV")
    }
}

/// 服务端来源：handlers_client_browse.go 的 tvBootstrap。
/// 服务端还多给一个 sources（源列表，只有 id/name），iOS 用不到，
/// 按未知键忽略即可（解码不会因为多键报错）。
struct Bootstrap: Codable {
    var server: ServerInfo = ServerInfo()
    var device: DeviceInfo = DeviceInfo()
    var groups: [ChannelGroup] = []
    var channels: [Channel] = []
    var favorites: [Int64] = []
    var now: [NowPlaying] = []
    /// xmltv 节目单地址：服务端只下发地址，客户端自己下载解析并本地缓存
    /// （与 Android 端 XmltvEpg 一致）。
    var epgUrl: String = ""
    /// 服务端处于「客户端解析」模式（0/1，SQLite 没有布尔类型）。
    /// 注意别声明成 Bool：Gson/JSONDecoder 遇到数字会直接整份解析失败，
    /// Android 端就是这么踩过一次。
    var clientParse: Int = 0

    enum CodingKeys: String, CodingKey {
        case server, device, groups, channels, favorites, now
        case epgUrl = "epg_url"
        case clientParse = "client_parse"
    }
}

extension Bootstrap {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        server = try c.litv(.server, ServerInfo())
        device = try c.litv(.device, DeviceInfo())
        groups = try c.litv(.groups, [ChannelGroup]())
        channels = try c.litv(.channels, [Channel]())
        favorites = try c.litv(.favorites, [Int64]())
        now = try c.litv(.now, [NowPlaying]())
        // ★ 这两个以前**漏解**了：字段声明了、CodingKeys 也写了，但自定义
        //   init 覆盖了合成解码器，于是它们永远是默认值。
        //   epgUrl 恒为空 → EpgStore.ensure(url:) 第一行就 return
        //   → iOS 节目单永久为空；clientParse 恒为 0 → 客户端解析分支是死代码。
        //   缺字段回落默认值，纯增量，不影响旧服务端。
        epgUrl = try c.litv(.epgUrl, "")
        clientParse = try c.litv(.clientParse, 0)
    }
}

// MARK: - 播放地址

/// 服务端来源：handlers_client_play.go 的 tvPlay。
///
/// relay 分支：{"channel":…,"kind":…,"mode":"relay","url":…,"expires":…,"stream_id":…,"ua":…}
/// direct 分支：同上，另外多一个 headers（源站请求头）和 stream_id。
/// kind / mode / expires / ua / channel 都可能缺，所以全部给默认值。
struct PlayInfo: Codable {
    /// "ts" 裸 TS / "hls" 上游本来就是 HLS / "remux" 服务端转封装出来的 HLS
    var kind: String = "ts"
    var url: String = ""
    /// 签名过期时间（unix 秒）。目前 tvPlay 两个分支都会给，但不能当必存在。
    var expires: Int64 = 0
    var channel: PlayChannel = PlayChannel()
    /// 这条线路专属的 User-Agent（来自源的配置）。空 = 用默认。
    /// 源站校验 UA 时不带会 403。
    var ua: String = ""
    /// direct = 客户端直连源站；relay = 走服务端中转
    var mode: String = "relay"
    /// 这条线路的完整请求头（服务端已清洗，剔除了 Authorization / Cookie / X-Trim-*）。
    ///
    /// R09：以前只解 ua。要求 Referer / Origin 校验的源，
    /// direct 直连只带 UA 必然 403，而 relay 因为服务端带头反而正常
    /// ——表现就是"直连打不开、中转能看"，用户完全猜不到原因。
    var headers: [String: String] = [:]
    /// 服务端**实际选中**的线路 id（tvPlay 两个分支都会给）。
    ///
    /// 为什么必须解出来：Android 一直有，iOS 一直缺 —— 结果 iOS 无法
    /// 「记住这条线路能播」，重播时也没法把 `stream_id=` 回传，
    /// 于是同一个台两端会选中不同线路，排查"为什么手机上能播、iPad 上不能"时
    /// 缺少最关键的那个变量。0 = 服务端没给（老 NAS）。
    var streamId: Int64 = 0

    enum CodingKeys: String, CodingKey {
        case kind, url, expires, channel, ua, mode, headers
        case streamId = "stream_id"
    }

    /// 交给播放内核的最终请求头。
    ///
    /// ua 是历史字段；headers 里已有 User-Agent 时以 headers 为准。
    /// 含换行的值一律丢弃，避免头注入。
    func playHeaders(defaultUA: String) -> [String: String] {
        var out = headers.filter { k, v in
            !k.isEmpty && !v.isEmpty && !k.contains("\n") && !k.contains("\r")
                && !v.contains("\n") && !v.contains("\r")
        }
        if !out.keys.contains(where: { $0.caseInsensitiveCompare("User-Agent") == .orderedSame }) {
            out["User-Agent"] = ua.isEmpty ? defaultUA : ua
        }
        return out
    }

    struct PlayChannel: Codable {
        var id: Int64 = 0
        var name: String = ""
        var logo: String = ""

        enum CodingKeys: String, CodingKey {
            case id, name, logo
        }
    }
}

extension PlayInfo {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        kind = try c.litv(.kind, "ts")
        url = try c.litv(.url, "")
        expires = try c.litv(.expires, Int64(0))
        channel = try c.litv(.channel, PlayChannel())
        ua = try c.litv(.ua, "")
        mode = try c.litv(.mode, "relay")
        headers = try c.litv(.headers, [:])
        // ★ 新增字段必须加到这里。
        //   这个 struct 有**手写** init(from:)，合成的解码器不参与——
        //   只往 CodingKeys 里加一行，字段会永远静默保持默认值 0，
        //   而所有"字段存在"检查（包括 grep 型门禁）都会通过。
        streamId = try c.litv(.streamId, Int64(0))
    }
}

extension PlayInfo.PlayChannel {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.litv(.id, Int64(0))
        name = try c.litv(.name, "")
        logo = try c.litv(.logo, "")
    }
}

/// 服务端来源：handlers_client_browse.go 的 tvStreams（map，字段名与下面一致）。
struct TvStream: Codable, Identifiable {
    let id: Int64
    var label: String = ""
    var quality: String = ""
    var priority: Int = 0
    /// 1 健康 / 0 失效 / -1 未探测
    var health: Int = -1
    var latencyMs: Int = 0

    enum CodingKeys: String, CodingKey {
        case id, label, quality, priority, health
        case latencyMs = "latency_ms"
    }

    var healthText: String {
        switch health {
        case 1: return "正常"
        case 0: return "失效"
        default: return "未检测"
        }
    }
}

extension TvStream {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.litv(.id, Int64(0))
        label = try c.litv(.label, "")
        quality = try c.litv(.quality, "")
        priority = try c.litv(.priority, Int(0))
        health = try c.litv(.health, Int(-1))
        latencyMs = try c.litv(.latencyMs, Int(0))
    }
}

// MARK: - 绑定 / 心跳 / 时移

/// 服务端来源：handlers_client_device.go 的 deviceRegister。
struct RegisterResult: Codable {
    var deviceId: Int64 = 0
    var token: String = ""
    var status: String = "pending"
    var hint: String = ""

    enum CodingKeys: String, CodingKey {
        case token, status, hint
        case deviceId = "device_id"
    }
}

extension RegisterResult {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        deviceId = try c.litv(.deviceId, Int64(0))
        // token 是设备凭据，缺了就回落成空串
        //（Session 里空 token 不会被当成"已登录"，见 Session.isBound 的注释）。
        token = try c.litv(.token, "")
        status = try c.litv(.status, "pending")
        hint = try c.litv(.hint, "")
    }
}

/// 服务端来源：handlers_client_play.go 的 tvTimeshift。
/// 时移未开启时只回 {"available_seconds":0,"enabled":false} —— **没有 url 键**。
/// 局域网里一个可投屏的 DLNA 设备（GET /tv/dlna/renderers）。
///
/// 发现是**服务端**做的：iOS 14+ 对本地网络多播有限制，SSDP 需要 Apple
/// 单独批准的 multicast 权限，自签包拿不到。服务端和电视在同一局域网，
/// 由它发 M-SEARCH 没有限制，手机只要调接口拿列表。
struct DlnaRenderer: Codable, Identifiable, Hashable {
    var udn: String = ""
    var name: String = ""
    var model: String = ""
    var location: String = ""
    var controlUrl: String = ""

    var id: String { udn.isEmpty ? name : udn }

    enum CodingKeys: String, CodingKey {
        case udn, name, model, location
        case controlUrl = "control_url"
    }
}

extension DlnaRenderer {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        udn = try c.litv(.udn, "")
        name = try c.litv(.name, "")
        model = try c.litv(.model, "")
        location = try c.litv(.location, "")
        controlUrl = try c.litv(.controlUrl, "")
    }
}

/// /tv/dlna/renderers 的返回外壳
struct DlnaRenderersResponse: Codable {
    var total: Int = 0
    var items: [DlnaRenderer] = []
}

extension DlnaRenderersResponse {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        total = try c.litv(.total, Int(0))
        items = try c.litv(.items, [DlnaRenderer]())
    }
}

/// 可被遥控的设备（GET /tv/remote/targets）。
struct RemoteTarget: Codable, Identifiable, Hashable {
    var id: Int64 = 0
    var name: String = ""
    var platform: String = ""
    var model: String = ""
    var online: Bool = false
}

extension RemoteTarget {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.litv(.id, Int64(0))
        name = try c.litv(.name, "")
        platform = try c.litv(.platform, "")
        model = try c.litv(.model, "")
        online = try c.litv(.online, false)
    }
}

struct TimeshiftInfo: Codable {
    var enabled: Bool = false
    var availableSeconds: Int = 0
    var url: String = ""

    enum CodingKeys: String, CodingKey {
        case enabled, url
        case availableSeconds = "available_seconds"
    }
}

extension TimeshiftInfo {
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        enabled = try c.litv(.enabled, false)
        availableSeconds = try c.litv(.availableSeconds, Int(0))
        url = try c.litv(.url, "")
    }
}
