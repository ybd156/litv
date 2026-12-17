import SwiftUI

/// 绑定页：iOS 上唯一需要手输的页面。
///
/// 地址输入有两种模式：
///   分框  四段 IP + 端口，纯数字键盘，输满自动跳下一格
///   域名  tv.example.com[:28027]，用 DDNS 或反向代理的走这个
///
/// 为什么两种都留：分框对遥控器/小屏更友好，但只收数字；
/// 用域名访问的人必须能填字母。
struct BindView: View {
    @EnvironmentObject var session: Session

    @State private var code = ""
    @State private var busy = false
    @State private var pending = false

    // 地址：分框模式
    @State private var ip = ["", "", "", ""]
    @State private var port = "28027"

    // 地址：域名模式
    @State private var domain = ""
    @State private var useDomain = false

    @FocusState private var focusedField: Int?

    private static let defaultPort = "28027"

    var body: some View {
        ScrollView {
            VStack(spacing: 20) {
                Spacer(minLength: 24)
                Text("LITV")
                    .font(.system(size: 40, weight: .bold))
                    .foregroundColor(.white)
                Text("直播多终端 · 私有部署")
                    .font(.subheadline)
                    .foregroundColor(.gray)

                VStack(spacing: 10) {
                    if useDomain {
                        domainField
                    } else {
                        ipFields
                    }

                    Button {
                        toggleMode()
                    } label: {
                        Text(useDomain ? "用 IP 分框输入" : "用域名访问")
                            .font(.footnote)
                            .foregroundColor(Color(red: 0.176, green: 0.831, blue: 0.749))
                            .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(useDomain ? "切换到 IP 分框输入" : "切换到域名输入")

                    // AGENTS §6：用户自有 LAN 服务允许 HTTP，但必须让用户明确知道是明文。
                    if usesPlaintext {
                        HStack(alignment: .top, spacing: 6) {
                            Image(systemName: "exclamationmark.triangle.fill")
                                .foregroundColor(.orange)
                            Text("当前地址使用 HTTP 明文传输。局域网自建服务可以这样用；公网访问请改用 HTTPS，避免绑定码与令牌被窃听。")
                                .font(.caption)
                                .foregroundColor(.orange)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .accessibilityElement(children: .combine)
                        .accessibilityLabel("警告：当前地址使用 HTTP 明文传输，公网访问请改用 HTTPS")
                    }

                    TextField("绑定码（可留空，去管理台批准）", text: $code)
                        .keyboardType(.numberPad)
                        .padding()
                        .background(Color.white.opacity(0.08))
                        .cornerRadius(10)
                        .accessibilityLabel("绑定码，可留空")
                }
                .padding(.horizontal, 28)

                Button(action: bind) {
                    HStack {
                        if busy { ProgressView().padding(.trailing, 6) }
                        Text(busy ? "处理中…" : (pending ? "等待批准" : "绑定"))
                            .fontWeight(.semibold)
                    }
                    .frame(maxWidth: .infinity, minHeight: 48)
                    .background(Color(red: 0.176, green: 0.831, blue: 0.749))
                    .foregroundColor(.black)
                    .cornerRadius(10)
                }
                .disabled(busy)
                .opacity(busy ? 0.7 : 1)
                .padding(.horizontal, 28)
                .accessibilityLabel(busy ? "正在绑定" : "绑定设备")

                if let err = session.errorText {
                    Text(err).foregroundColor(.red).font(.footnote)
                        .multilineTextAlignment(.center).padding(.horizontal, 28)
                        .accessibilityLabel("错误：\(err)")
                }
                if !session.statusText.isEmpty {
                    Text(session.statusText).foregroundColor(.gray).font(.footnote)
                        .multilineTextAlignment(.center).padding(.horizontal, 28)
                }

                Spacer(minLength: 24)
                Text("本 App 不提供任何直播源，请自行导入并确保来源合法")
                    .font(.caption2).foregroundColor(.gray.opacity(0.8))
                    .multilineTextAlignment(.center).padding(.horizontal, 40).padding(.bottom, 20)
            }
        }
        .onAppear { fill(from: session.serverBase) }
    }

    /// 当前拼出的地址是否为明文 HTTP（用于显示风险提示）。
    private var usesPlaintext: Bool {
        (composeAddr() ?? "").hasPrefix("http://")
    }

    // ---------------------------------------------------------------- 地址输入

    private var ipFields: some View {
        HStack(spacing: 4) {
            ForEach(0..<4, id: \.self) { i in
                TextField("", text: $ip[i])
                    .keyboardType(.numberPad)
                    .multilineTextAlignment(.center)
                    .focused($focusedField, equals: i)
                    .padding(.vertical, 14)
                    .background(Color.white.opacity(0.08))
                    .cornerRadius(10)
                    .frame(maxWidth: .infinity)
                    .onChange(of: ip[i]) { val in
                        // 只留数字，最多 3 位；输满自动跳到下一格
                        let digits = String(val.filter { $0.isNumber }.prefix(3))
                        if digits != val { ip[i] = digits }
                        if digits.count == 3, i < 3 { focusedField = i + 1 }
                    }
                    .accessibilityLabel("IP 第 \(i + 1) 段")
                if i < 3 {
                    Text(".").foregroundColor(.gray)
                }
            }
            Text(":").foregroundColor(.gray)
            TextField("", text: $port)
                .keyboardType(.numberPad)
                .multilineTextAlignment(.center)
                .focused($focusedField, equals: 4)
                .padding(.vertical, 14)
                .background(Color.white.opacity(0.08))
                .cornerRadius(10)
                .frame(width: 66)
                .onChange(of: port) { val in
                    let digits = String(val.filter { $0.isNumber }.prefix(5))
                    if digits != val { port = digits }
                }
                .accessibilityLabel("端口")
        }
    }

    private var domainField: some View {
        TextField("tv.example.com 或 tv.example.com:28027", text: $domain)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .keyboardType(.URL)
            .padding()
            .background(Color.white.opacity(0.08))
            .cornerRadius(10)
            .accessibilityLabel("服务器域名，可带端口；需要明文 HTTP 请以 http:// 开头")
    }

    private func toggleMode() {
        // 切模式时把已填的内容带过去，别让人重输
        if useDomain {
            // 域名 -> 分框：只有真的是 IPv4 才拆，否则清空。
            // 之前无脑按 "." 拆，iptv.683868.xyz 会变成 iptv/683868/xyz。
            let host = parseHostPort(domain).host
            let parts = host.split(separator: ".")
            let isIPv4 = parts.count == 4 && parts.allSatisfy { (0...255).contains(Int($0) ?? -1) }
            if isIPv4 {
                fillIPs(host)
            } else if !host.isEmpty {
                for i in 0..<4 { ip[i] = "" }
            }
            useDomain = false
        } else {
            let h = ip.joined(separator: ".")
            if !h.replacingOccurrences(of: ".", with: "").isEmpty {
                domain = "\(h):\(port.isEmpty ? Self.defaultPort : port)"
            }
            useDomain = true
        }
    }

    private func fill(from base: String) {
        guard !base.isEmpty else {
            port = Self.defaultPort
            return
        }
        let hp = parseHostPort(base)
        let octets = hp.host.split(separator: ".")
        let isIPv4 = octets.count == 4 && octets.allSatisfy { (0...255).contains(Int($0) ?? -1) }
        if isIPv4 {
            for (i, o) in octets.enumerated() { ip[i] = String(o) }
            port = hp.port.isEmpty ? Self.defaultPort : hp.port
            useDomain = false
        } else {
            domain = hp.port.isEmpty ? hp.host : "\(hp.host):\(hp.port)"
            useDomain = true
        }
    }

    private func fillIPs(_ host: String) {
        let parts = host.split(separator: ".").map(String.init)
        for i in 0..<4 { ip[i] = i < parts.count ? parts[i] : "" }
    }

    /// 从 "http://a.b.c.d:28027" / "a.b.c.d:28027" / "域名" 里拆出 host 和 port
    private func parseHostPort(_ raw: String) -> (host: String, port: String) {
        var s = raw.trimmingCharacters(in: .whitespaces)
        if s.hasPrefix("http://") { s.removeFirst(7) }
        if s.hasPrefix("https://") { s.removeFirst(8) }
        if let slash = s.firstIndex(of: "/") { s = String(s[..<slash]) }
        let parts = s.split(separator: ":", maxSplits: 1).map(String.init)
        if parts.count == 2 { return (parts[0], parts[1]) }
        return (s, "")
    }

    /// 拼出完整地址；不合法返回 nil
    private func composeAddr() -> String? {
        if useDomain {
            let raw = domain.trimmingCharacters(in: .whitespaces)
            guard !raw.isEmpty else { return nil }

            // 域名基本都是反向代理过来的，默认走 https。
            // 之前硬编码 http://，iOS 的 ATS 直接拦掉，报
            // "The resource could not be loaded because the App Transport Security
            //  policy requires the use of a secure connection"。
            let scheme = raw.hasPrefix("http://") ? "http" : "https"
            let hp = parseHostPort(raw)
            guard !hp.host.isEmpty else { return nil }

            // 没写端口就不拼端口：反代域名走 443，拼上服务端口反而连不上
            if hp.port.isEmpty {
                return "\(scheme)://\(hp.host)"
            }
            guard let n = Int(hp.port), (1...65535).contains(n) else { return nil }
            return "\(scheme)://\(hp.host):\(hp.port)"
        }
        guard ip.allSatisfy({ !$0.isEmpty }),
              ip.allSatisfy({ (0...255).contains(Int($0) ?? -1) }) else {
            return nil
        }
        let p = port.isEmpty ? Self.defaultPort : port
        guard let n = Int(p), (1...65535).contains(n) else { return nil }
        return "http://\(ip.joined(separator: ".")):\(p)"
    }

    // ---------------------------------------------------------------- 绑定

    private func bind() {
        guard let addr = composeAddr() else {
            session.errorText = useDomain
                ? "请填服务器域名（可带端口）"
                : "请把四段 IP 和端口填完整（每段 0-255）"
            return
        }
        busy = true
        session.errorText = nil
        Task {
            guard await session.probe(addr) else { busy = false; return }
            let bound = await session.register(code: code.isEmpty ? nil : code)
            busy = false
            if !bound {
                pending = true
                await session.waitForApproval()
                pending = false
            }
        }
    }
}
