package com.litv.tv.data

import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 本地 HLS 代理的纯 JVM 校验逻辑（不碰 Android API，可在普通 JUnit 里断言）。
 *
 * 代理监听 127.0.0.1：本机任何 App / 网页都能连上来，所以只靠「只在本地用」是不够的。
 * 这里集中做四件事：
 *   1. 解析目标 URL：只允许 http/https，拒绝 userinfo、空 host、畸形端口；
 *   2. 目标 host 白名单：只允许当前播放源登记的域名（支持 *.example.com）；
 *   3. 重定向解析：交给调用方逐跳重新校验，禁止用 302 绕过白名单；
 *   4. 发现型媒体地址（播放列表里新出现的 CDN host）：只接受公网主机，
 *      避免用户导入的源借代理访问 127.0.0.1 / 192.168.x.x 等内网服务。
 */
object LocalProxySecurity {

    const val MAX_REDIRECTS = 3

    /** 央视频内置源可信域名（精确域名 + 子域名）。 */
    val CCTV_ALLOWED_HOSTS: Set<String> = setOf(
        "cctv.cn", "*.cctv.cn",
        "cctv.com", "*.cctv.com",
        "cntv.cn", "*.cntv.cn",
    )

    private val secureRandom = SecureRandom()

    /** 每进程一个随机 secret，编码为 URL 安全字符串（无填充）。 */
    fun newSecret(): String {
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        return base64UrlNoPad(bytes)
    }

    /** 纯 Kotlin base64url（无填充），兼容 minSdk 21 且可在 JVM 单测里直接调用。 */
    private fun base64UrlNoPad(bytes: ByteArray): String {
        val table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val sb = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
            sb.append(table[b0 ushr 2])
            sb.append(table[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (i + 1 < bytes.size) sb.append(table[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            if (i + 2 < bytes.size) sb.append(table[b2 and 0x3F])
            i += 3
        }
        return sb.toString()
    }

    /** 每个 raw 播放会话的不可猜 id。 */
    fun newSessionId(): String = newSecret()

    /** 常量时间比较，避免 secret 前缀比较泄漏时序。 */
    fun secretEquals(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    /** 解析出的 HTTP(S) 目标。host 已转小写；original 保留调用方传入的完整 URL。 */
    data class Target(val scheme: String, val host: String, val port: Int, val original: String)

    /**
     * 解析并严格校验一个 URL（不检查白名单）。
     * 拒绝：非 http/https、带 userinfo（含 `@`）、空 host、含反斜杠/控制字符、非法端口。
     */
    fun parseHttpUrl(raw: String): Target? {
        val s = raw.trim()
        if (s.isEmpty() || s.length > 8192) return null
        if (s.any { it.isISOControl() || it == '\\' }) return null
        val uri = runCatching { URI(s) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (!uri.isAbsolute || uri.isOpaque) return null
        if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) return null
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
        if (host.isEmpty()) return null
        val port = uri.port
        if (port != -1 && port !in 1..65535) return null
        return Target(scheme, host, port, s)
    }

    /** host 是否命中白名单；条目 `*.example.com` 同时匹配 `example.com` 与其子域名。 */
    fun hostAllowed(host: String, allowedHosts: Set<String>): Boolean {
        val h = host.lowercase().trimEnd('.')
        if (h.isEmpty()) return false
        for (entry in allowedHosts) {
            val e = entry.lowercase().trimEnd('.')
            if (e.startsWith("*.")) {
                val suffix = e.substring(2)
                if (h == suffix || h.endsWith(".$suffix")) return true
            } else if (h == e) {
                return true
            }
        }
        return false
    }

    /** 解析 + 白名单校验；不通过返回 null。 */
    fun validateHttpUrl(raw: String, allowedHosts: Set<String>): Target? {
        val t = parseHttpUrl(raw) ?: return null
        if (!hostAllowed(t.host, allowedHosts)) return null
        return t
    }

    /** 把 Location 解析成绝对 URL；解析失败或非 http(s) 返回 null（后续还会重新过白名单）。 */
    fun resolveRedirect(currentUrl: String, location: String?): String? {
        val loc = location?.trim().orEmpty()
        if (loc.isEmpty() || loc.any { it.isISOControl() }) return null
        val base = runCatching { URL(currentUrl) }.getOrNull() ?: return null
        val resolved = runCatching { URL(base, loc).toString() }.getOrNull() ?: return null
        return if (parseHttpUrl(resolved) != null) resolved else null
    }

    /**
     * 供播放列表解析后「登记媒体 CDN」用：只允许公网地址/域名。
     * 拒绝 localhost、*.local、*.internal、单标签内网主机，以及解析到环回/私网/链路本地/组播的域名。
     * 目的：即便源站被攻陷、在播放列表里塞内网地址，代理也不会替它去取。
     */
    fun isPublicMediaHost(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        if (h.isEmpty()) return false
        if (h == "localhost" || h.endsWith(".localhost") ||
            h.endsWith(".local") || h.endsWith(".internal") || !h.contains('.')
        ) return false
        // IP 字面量直接判断，避免依赖 DNS 行为。
        if (looksLikeIpv4(h)) {
            val parts = h.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size == 4 && parts.all { it in 0..255 }) {
                return isPublicIpv4(parts[0], parts[1], parts[2], parts[3])
            }
            return false
        }
        if (h.contains(':')) {
            return runCatching {
                val a = InetAddress.getByName(h)
                isPublicAddress(a)
            }.getOrDefault(false)
        }
        return runCatching {
            val addrs = InetAddress.getAllByName(h)
            addrs.isNotEmpty() && addrs.all { isPublicAddress(it) }
        }.getOrDefault(false)
    }

    private fun looksLikeIpv4(h: String): Boolean =
        h.count { it == '.' } == 3 && h.all { it.isDigit() || it == '.' }

    private fun isPublicAddress(a: InetAddress): Boolean {
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress ||
            a.isSiteLocalAddress || a.isMulticastAddress
        ) return false
        val b = a.address
        if (b.size == 4) {
            val u0 = b[0].toInt() and 0xFF
            val u1 = b[1].toInt() and 0xFF
            val u2 = b[2].toInt() and 0xFF
            val u3 = b[3].toInt() and 0xFF
            return isPublicIpv4(u0, u1, u2, u3)
        }
        // IPv6：拒绝 ULA (fc00::/7) 与 link-local 已由 isLinkLocalAddress 覆盖；另外拒绝 IPv4 映射。
        if (b.size == 16) {
            if ((b[0].toInt() and 0xFE) == 0xFC) return false
            val mapped = b.take(10).all { it == 0.toByte() } &&
                b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()
            if (mapped) {
                return isPublicIpv4(
                    b[12].toInt() and 0xFF, b[13].toInt() and 0xFF,
                    b[14].toInt() and 0xFF, b[15].toInt() and 0xFF,
                )
            }
        }
        return true
    }

    private fun isPublicIpv4(a: Int, b: Int, c: Int, d: Int): Boolean {
        if (a == 0 || a == 10 || a == 127) return false
        if (a == 100 && b in 64..127) return false           // CGNAT 100.64/10
        if (a == 169 && b == 254) return false               // link-local
        if (a == 172 && b in 16..31) return false            // 172.16/12
        if (a == 192 && b == 168) return false               // 192.168/16
        if (a == 192 && b == 0 && c == 0) return false       // 192.0.0/24
        if (a == 198 && (b == 18 || b == 19)) return false   // benchmark
        if (a >= 224) return false                           // multicast / reserved / broadcast
        if (a == 192 && b == 0 && c == 2) return false       // TEST-NET-1
        if (a == 198 && b == 51 && c == 100) return false    // TEST-NET-2
        if (a == 203 && b == 0 && c == 113) return false     // TEST-NET-3
        // 允许普通公网地址（d 仅用于可读性，范围已由 a/b/c 判断覆盖）
        return d in 0..255
    }

    /** 从播放列表里抽取需要登记/校验的引用地址（媒体行 + EXT-X-MAP/KEY/MEDIA 的 URI）。 */
    fun referencedUrls(playlistText: String, playlistUrl: String): List<String> {
        val out = ArrayList<String>(16)
        val uriAttr = Regex("URI=\"([^\"]*)\"")
        for (raw in playlistText.split('\n')) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-MAP:") || line.startsWith("#EXT-X-KEY:") ||
                    line.startsWith("#EXT-X-MEDIA:")
                ) {
                    uriAttr.findAll(line).forEach { m ->
                        val ref = m.groupValues[1]
                        if (ref.isNotBlank()) out.add(PlaylistRewrite.resolve(ref, playlistUrl))
                    }
                }
            } else {
                out.add(PlaylistRewrite.resolve(line, playlistUrl))
            }
        }
        return out
    }
}
