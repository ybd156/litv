import SwiftUI
import Combine

/// 首页：分组横向 chip + 频道列表。
struct HomeView: View {
    @EnvironmentObject var session: Session
    @State private var selectedGroup: String? = nil
    @State private var onlyFav = false
    @State private var showSettings = false
    @State private var keyword = ""
    /// 过滤结果缓存：频道表 / 收藏 / 分组 / 筛选条件变化时才重算，
    /// 不在每次 body 求值时重复扫描全部频道。
    @State private var filtered: [Channel] = []

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                // 搜索：频道一多就必须能搜（和 Android 端保持一致）
                HStack(spacing: 6) {
                    Image(systemName: "magnifyingglass").foregroundColor(.gray).font(.caption)
                        .accessibilityHidden(true)
                    TextField("搜频道名 / 分组", text: $keyword)
                        .textFieldStyle(.plain)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                        .accessibilityLabel("搜索频道名或分组")
                    if !keyword.isEmpty {
                        Button { keyword = "" } label: {
                            Image(systemName: "xmark.circle.fill").foregroundColor(.gray)
                                .frame(minWidth: 44, minHeight: 44)
                                .contentShape(Rectangle())
                        }
                        .accessibilityLabel("清除搜索")
                    }
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 2)
                .background(Color.white.opacity(0.06))
                .cornerRadius(9)
                .padding(.horizontal, 14)
                .padding(.top, 8)

                // 解析状态必须可见：解析失败时列表里显示的是服务端旧频道，
                // 点播才会报「本地表未就绪」——原因只能从这里看出来。
                if !session.statusText.isEmpty {
                    Text(session.statusText)
                        .font(.caption2)
                        .foregroundColor(.gray)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 16)
                }
                groupBar
                list
            }
            .navigationTitle("LITV")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button {
                        showSettings = true
                    } label: {
                        Image(systemName: "gearshape")
                            .frame(minWidth: 44, minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .accessibilityLabel("设置")
                }
            }
            .sheet(isPresented: $showSettings) { SettingsView() }
            .refreshable { session.bootstrap() }
        }
        .onAppear { recomputeFiltered() }
        .onChange(of: keyword) { _ in recomputeFiltered() }
        .onChange(of: selectedGroup) { _ in recomputeFiltered() }
        .onChange(of: onlyFav) { _ in recomputeFiltered() }
        .onReceive(session.$channels.combineLatest(session.$favorites, session.$groups)) { _ in
            recomputeFiltered()
        }
    }

    private func recomputeFiltered() {
        let base = onlyFav
            ? session.channels.filter { session.favorites.contains($0.id) }
            : session.channels(in: selectedGroup)
        let k = keyword.trimmingCharacters(in: .whitespaces)
        if k.isEmpty {
            filtered = base
        } else {
            filtered = base.filter {
                $0.name.localizedCaseInsensitiveContains(k) ||
                    $0.group.localizedCaseInsensitiveContains(k)
            }
        }
    }

    private var groupBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                chip("全部", active: selectedGroup == nil && !onlyFav) {
                    selectedGroup = nil; onlyFav = false
                }
                if !session.favorites.isEmpty {
                    chip("★ 收藏", active: onlyFav) {
                        onlyFav = true; selectedGroup = nil
                    }
                }
                ForEach(session.groups) { g in
                    chip("\(g.name) \(g.count)", active: selectedGroup == g.name) {
                        selectedGroup = g.name; onlyFav = false
                    }
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 8)
        }
    }

    private func chip(_ label: String, active: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(label)
                .font(.system(size: 13))
                .padding(.horizontal, 14)
                .frame(minHeight: 36)
                .background(active
                            ? Color(red: 0.176, green: 0.831, blue: 0.749).opacity(0.25)
                            : Color.white.opacity(0.07))
                .foregroundColor(active
                                 ? Color(red: 0.176, green: 0.831, blue: 0.749)
                                 : .gray)
                .cornerRadius(14)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
        .accessibilityAddTraits(active ? .isSelected : [])
    }

    /// 列表为空时的原因。以前只有一句「还没有频道」，
    /// 分不清是「真没数据」「搜索没命中」还是「分组对不上」——
    /// 用户反馈过两次「频道都没有了」，两次原因都不同。
    private var emptyReason: String {
        if session.loading { return "加载中…" }
        if session.channels.isEmpty { return "还没有频道，先去管理台导入直播源" }
        if !keyword.trimmingCharacters(in: .whitespaces).isEmpty { return "搜索没有匹配的频道" }
        if onlyFav { return "收藏里还没有频道" }
        return "当前分组没有频道（分组名可能变了）"
    }

    private var list: some View {
        List {
            if filtered.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    Text(emptyReason)
                        .foregroundColor(.gray)
                    // 把三个关键值直接摊开：下次再出现白屏，一眼就知道卡在哪
                    Text("总频道 \(session.channels.count) · 分组 \(session.groups.count) · 选中 \(selectedGroup ?? "全部")")
                        .font(.caption2)
                        .foregroundColor(.gray.opacity(0.75))
                    if !keyword.trimmingCharacters(in: .whitespaces).isEmpty {
                        Button("清除搜索") { keyword = "" }
                            .font(.caption)
                            .frame(minHeight: 44)
                    }
                    if onlyFav {
                        Button("看全部频道") { onlyFav = false }
                            .font(.caption)
                            .frame(minHeight: 44)
                    } else if !session.channels.isEmpty {
                        Button("看全部频道") { selectedGroup = nil }
                            .font(.caption)
                            .frame(minHeight: 44)
                    }
                }
                .listRowBackground(Color.clear)
            }
            ForEach(filtered) { ch in
                // 不在这里直接 push PlayerView：TabView 会同时保留
                // 「播放」tab 和这里推入的播放器，导致两个画面同时出声。
                // 改成发一个播放请求，由「播放」tab 独占唯一播放器。
                Button {
                    session.requestPlay(ch)
                } label: {
                    row(ch)
                        // 整行可点：默认只能点图标和文字，右侧大片空白没反应（用户实测）。
                        .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("播放 \(ch.name)\(ch.group.isEmpty ? "" : "，分组 \(ch.group)")")
                .listRowBackground(Color.white.opacity(0.04))
                .swipeActions(edge: .trailing) {
                    Button {
                        session.toggleFavorite(ch)
                    } label: {
                        Label("收藏", systemImage: "star")
                    }
                    .tint(.orange)
                }
            }
        }
        .listStyle(.plain)
        .overlay {
            if session.loading && session.channels.isEmpty {
                ProgressView("正在加载频道…")
                    .padding(16)
                    .background(Color.black.opacity(0.5))
                    .cornerRadius(12)
            }
        }
    }

    private func row(_ ch: Channel) -> some View {
        HStack(spacing: 12) {
            // 台号：和 Android 端一致，方便按数字找台
            if ch.number > 0 {
                Text("\(ch.number)")
                    .font(.system(size: 12, weight: .medium))
                    .monospacedDigit()
                    .foregroundColor(Color(red: 0.176, green: 0.831, blue: 0.749))
                    .frame(minWidth: 26, alignment: .trailing)
            }

            AsyncImage(url: URL(string: ch.logo)) { phase in
                switch phase {
                case .success(let img):
                    img.resizable().scaledToFit()
                case .failure:
                    Image(systemName: "tv")
                        .foregroundColor(.gray.opacity(0.6))
                case .empty:
                    if ch.logo.isEmpty {
                        Image(systemName: "tv").foregroundColor(.gray.opacity(0.6))
                    } else {
                        ProgressView().scaleEffect(0.6)
                    }
                @unknown default:
                    Color.clear
                }
            }
            .frame(width: 44, height: 44)
            .background(Color.white.opacity(0.04))
            .cornerRadius(6)
            .accessibilityHidden(true)

            VStack(alignment: .leading, spacing: 2) {
                Text(ch.name)
                    .foregroundColor(.white)
                    .font(.system(size: 16))
                if let now = session.nowTitles[ch.id], !now.isEmpty {
                    Text(now)
                        .foregroundColor(.gray)
                        .font(.system(size: 12))
                        .lineLimit(1)
                }
            }
            Spacer()
            if session.favorites.contains(ch.id) {
                Image(systemName: "star.fill").foregroundColor(.orange)
                    .accessibilityLabel("已收藏")
            }
        }
        .padding(.vertical, 4)
    }
}

/// 设置页。
struct SettingsView: View {
    /// 解码方式的显示文案。
    static func decodeLabel(_ mode: String) -> String {
        switch mode {
        case "hard": return "强制硬件解码"
        case "soft": return "强制软件解码"
        default: return "自动"
        }
    }

    /// 播放内核的显示文案。
    ///
    /// VLCKit 没装时必须把话说清楚（选了也用不上），否则用户会以为设置没生效——
    /// 这个仓库里已经因为「改了设置但什么都没变」排查过好几轮。
    static func engineLabel(_ mode: String, vlcAvailable: Bool) -> String {
        switch mode {
        case "vlc":
            return vlcAvailable ? "强制 VLCKit" : "VLCKit 未安装（只能用 AVPlayer）"
        case "avplayer":
            return "强制 AVPlayer"
        default:
            return vlcAvailable ? "自动（优先 VLCKit）" : "自动（AVPlayer）"
        }
    }

    /// 从 Info.plist 读真实版本号（project.yml 里注入）。
    static var appVersion: String {
        let v = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "—"
        let b = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "—"
        return "\(v) (\(b))"
    }

    @EnvironmentObject var session: Session
    @Environment(\.dismiss) private var dismiss
    @State private var confirmUnbind = false

    private var plaintextServer: Bool {
        session.serverBase.lowercased().hasPrefix("http://")
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack {
                        Text("服务器")
                        Spacer()
                        Text(session.serverBase).foregroundColor(.gray).lineLimit(1)
                    }
                    HStack {
                        Text("名称")
                        Spacer()
                        Text(session.deviceName.isEmpty ? "iPhone" : session.deviceName)
                            .foregroundColor(.gray)
                    }
                } header: {
                    Text("设备")
                } footer: {
                    if plaintextServer {
                        Text("当前使用 HTTP 明文连接。局域网自建服务可以这样用；公网访问请改用 HTTPS。")
                            .foregroundColor(.orange)
                    }
                }
                Section("播放") {
                    // 播放内核：对齐 Android 设置页的「播放内核」。
                    // 自动 = VLCKit 优先、AVPlayer 兜底；强制某一项用于排查
                    // 「同一个台换个内核还能不能播」——没有这个开关时，
                    // iOS 只能靠卸 Pod 才能见到 AVPlayer 路径。
                    Button {
                        let opts = ["auto", "vlc", "avplayer"]
                        let i = opts.firstIndex(of: session.engineMode) ?? 0
                        session.engineMode = opts[(i + 1) % opts.count]
                    } label: {
                        HStack {
                            Text("播放内核").foregroundColor(.primary)
                            Spacer()
                            Text(Self.engineLabel(session.engineMode,
                                                  vlcAvailable: VLCPlayerView.isAvailable))
                                .foregroundColor(.gray)
                        }
                        .contentShape(Rectangle())
                    }
                    .accessibilityLabel("播放内核，当前 \(Self.engineLabel(session.engineMode, vlcAvailable: VLCPlayerView.isAvailable))，点按切换")
                    // 解码方式：老设备硬解会花屏/卡住，需要能手动切软解。
                    // 用 HStack + 点击循环切换，和「关于」的写法保持一致。
                    Button {
                        switch session.decodeMode {
                        case "auto": session.decodeMode = "hard"
                        case "hard": session.decodeMode = "soft"
                        default: session.decodeMode = "auto"
                        }
                    } label: {
                        HStack {
                            Text("解码方式").foregroundColor(.primary)
                            Spacer()
                            Text(Self.decodeLabel(session.decodeMode))
                                .foregroundColor(.gray)
                        }
                        .contentShape(Rectangle())
                    }
                    .accessibilityLabel("解码方式，当前 \(Self.decodeLabel(session.decodeMode))，点按切换")
                    // 缓冲 / 直播延迟：以前在 VLCPlayerView 里写死 1500ms，
                    // 弱网或源站抖动时只能干等。档位与 Android 设置页对齐。
                    Button {
                        let opts = [1000, 1500, 2000, 3000, 5000, 8000]
                        let i = opts.firstIndex(of: session.bufferMs) ?? 0
                        session.bufferMs = opts[(i + 1) % opts.count]
                    } label: {
                        HStack {
                            Text("网络缓冲").foregroundColor(.primary)
                            Spacer()
                            Text("\(session.bufferMs / 1000) 秒").foregroundColor(.gray)
                        }
                        .contentShape(Rectangle())
                    }
                    .accessibilityLabel("网络缓冲，当前 \(session.bufferMs / 1000) 秒，点按切换")
                    Button {
                        let opts = [0, 2000, 4000, 6000, 8000, 10000]
                        let i = opts.firstIndex(of: session.liveDelayMs) ?? 0
                        session.liveDelayMs = opts[(i + 1) % opts.count]
                    } label: {
                        HStack {
                            Text("直播延迟").foregroundColor(.primary)
                            Spacer()
                            Text(session.liveDelayMs == 0
                                 ? "不额外延迟"
                                 : "\(session.liveDelayMs / 1000) 秒")
                                .foregroundColor(.gray)
                        }
                        .contentShape(Rectangle())
                    }
                    .accessibilityLabel("直播延迟，当前 \(session.liveDelayMs == 0 ? "不额外延迟" : "\(session.liveDelayMs / 1000) 秒")，点按切换")
                }

                Section {
                    Button(role: .destructive) {
                        confirmUnbind = true
                    } label: {
                        Text("解绑本机")
                            .frame(minHeight: 44)
                    }
                } footer: {
                    Text("解绑会清除本机登录凭据与上次播放的频道，需要在管理台重新批准")
                }
                Section("关于") {
                    HStack {
                        Text("版本")
                        Spacer()
                        // 改为读 Info.plist（由 project.yml 的 CFBundleShortVersionString 注入）。
                        Text(SettingsView.appVersion).foregroundColor(.gray)
                    }
                    Text("本 App 不提供任何直播源")
                        .font(.caption).foregroundColor(.gray)
                }
            }
            .navigationTitle("设置")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("完成") { dismiss() }
                        .frame(minWidth: 44, minHeight: 44)
                }
            }
            .confirmationDialog("解绑本机？", isPresented: $confirmUnbind, titleVisibility: .visible) {
                Button("解绑", role: .destructive) {
                    session.unbind()
                    dismiss()
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text("将清除本机 Keychain 中的设备凭据、服务端地址与上次播放的频道；重新使用需在管理台批准。")
            }
        }
    }
}
