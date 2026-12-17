package com.litv.tv.data

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import javax.crypto.KeyGenerator
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties

/**
 * 客户端自己解析频道。
 *
 * 服务端只下发「源 m3u 地址 + 显示规则」的**加密信封**（绑定本设备、60 秒有效），
 * 客户端解开后自己拉 m3u、解析、按规则过滤，并把结果连同版本号缓存到磁盘。
 * 版本没变就不重下 —— 服务端换源时 bump 了 channels_version，这才触发更新。
 *
 * 解析规则必须与 edge/scripts/build.mjs 一致：dedupeKey = id:tvgId 或 name:规范化名。
 * 否则同一个台在管理台和客户端是两个 stable_key，屏蔽/改名就对不上。
 */
object M3uClient {

    private const val TAG = "M3uClient"

    /**
     * 缓存格式版本：解析逻辑改了（如补 epgId）就 +1，强制重解析一次。
     *
     * 6：支持 TXT 源（`分组,#genre#` + `频道名,地址`）。旧缓存是按"M3U only"
     * 的解析器写的，TXT 源在里面一条频道都没有；不 +1 的话版本号没变，
     * build() 会一直命中那份空表，用户即使升级也看不到台。
     */
    private const val CACHE_FORMAT = 7
    private const val CACHE_MAGIC = "LITVM3U1"
    private const val CACHE_KEY_ALIAS = "litv_m3u_cache_v1"
    private const val MAX_CACHE_BYTES = 16L * 1024 * 1024
    private const val MAX_SOURCE_CHARS = 16 * 1024 * 1024
    private const val MAX_CHANNELS = 20_000
    private const val MAX_SOURCE_COUNT = 200

    data class Parsed(
        val version: String,
        val channels: List<Channel>,
        /** 频道 id → 直连地址（客户端模式下不再走 /tv/play） */
        val urlById: Map<Long, String>,
        /** 频道 id → 播放需要的头（UA / Referer） */
        val headersById: Map<Long, Map<String, String>>,
    )

    /** 内存副本：播放时按 id 取直连地址 */
    @Volatile
    var current: Parsed? = null
        private set

    fun urlOf(channelId: Long): String? = current?.urlById?.get(channelId)

    fun headersOf(channelId: Long): Map<String, String> =
        current?.headersById?.get(channelId) ?: emptyMap()

    private fun cacheFile(ctx: Context) = File(ctx.filesDir, "channels_client.json")

    private fun replaceAtomically(tmp: File, target: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            }.onSuccess { return }
        }
        if (!tmp.renameTo(target)) {
            // 兜底：同目录 rename 失败时覆盖写，再删除临时文件。
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    /** 把服务端下发的信封解成明文 JSON（v=0 时本来就是明文）。 */
    fun decrypt(env: JSONObject, dlKeyB64: String): JSONObject? {
        if (env.optInt("v", 0) != 1) return env
        val iv = Base64.decode(env.getString("iv"), Base64.NO_WRAP)
        val enc = Base64.decode(env.getString("enc"), Base64.NO_WRAP)
        val key = Base64.decode(dlKeyB64, Base64.NO_WRAP)
        if (key.size != 32 || iv.size != 12) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return JSONObject(String(cipher.doFinal(enc), Charsets.UTF_8))
    }

    /** 读磁盘缓存；没有/损坏返回 null。 */
    fun readCache(ctx: Context): Parsed? {
        return runCatching {
        val f = cacheFile(ctx)
        if (!f.exists()) return@runCatching null
        if (f.length() > MAX_CACHE_BYTES) {
            f.delete()
            return@runCatching null
        }
        val raw = f.readBytes()
        val plain = decryptCache(raw)
        if (plain == null) {
            // 旧版明文缓存（含源地址/headers）直接删除，绝不继续读取。
            f.delete()
            return@runCatching null
        }
        val root = JSONObject(String(plain, Charsets.UTF_8))
        // 缓存格式变了就丢弃：老版本写的缓存里 epgId 是空的，
        // 而频道版本号没变 → 会一直复用那份数据，节目单永远匹配不上。
        if (root.optInt("v", 0) != CACHE_FORMAT) return@runCatching null
        val arr = root.optJSONArray("channels") ?: return@runCatching null
        val list = ArrayList<Channel>(arr.length())
        val urlById = HashMap<Long, String>()
        val headersById = HashMap<Long, Map<String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optLong("id")
            list.add(
                Channel(
                    id = id,
                    number = o.optInt("n"),
                    name = o.optString("name"),
                    group = o.optString("g", "未分组"),
                    logo = o.optString("logo"),
                    tvgId = o.optString("tvg"),
                    epgId = o.optString("epg").ifBlank { o.optString("tvg") },
                    enabled = true,
                ),
            )
            val url = o.optString("url")
            if (url.isNotEmpty() && looksLikeURL(url)) urlById[id] = url
            val h = o.optJSONObject("h")
            if (h != null) {
                val m = HashMap<String, String>()
                for (k in h.keys()) m[k] = h.optString(k)
                headersById[id] = m
            }
        }
        Log.i(TAG, "读缓存：${list.size} 个，epgId 非空 ${list.count { it.epgId.isNotBlank() }} 个")
        if (list.isEmpty()) null
        else Parsed(root.optString("version", "0"), list, urlById, headersById)
        }.getOrNull()
    }

    /** 写磁盘缓存。 */
    fun writeCache(ctx: Context, p: Parsed) {
        runCatching {
            val arr = JSONArray()
            for (ch in p.channels) {
                val o = JSONObject()
                o.put("id", ch.id)
                o.put("n", ch.number)
                o.put("name", ch.name)
                o.put("g", ch.group)
                o.put("logo", ch.logo)
                o.put("tvg", ch.tvgId)
                o.put("epg", ch.epgId.ifBlank { ch.tvgId })
                o.put("url", p.urlById[ch.id] ?: "")
                val h = p.headersById[ch.id]
                if (h != null) o.put("h", JSONObject(h as Map<*, *>))
                arr.put(o)
            }
            val root = JSONObject()
            root.put("version", p.version)
            root.put("v", CACHE_FORMAT)
            root.put("channels", arr)
            val plain = root.toString().toByteArray(Charsets.UTF_8)
            if (plain.size > MAX_CACHE_BYTES) return@runCatching
            val encrypted = encryptCache(plain) ?: return@runCatching
            val target = cacheFile(ctx)
            val tmp = File(target.absolutePath + ".tmp")
            tmp.outputStream().use { out ->
                out.write(encrypted)
                out.fd.sync()
            }
            replaceAtomically(tmp, target)
            Log.i(TAG, "写缓存：${p.channels.size} 个，其中 epgId 非空 ${p.channels.count { it.epgId.isNotBlank() }} 个")
        }.onFailure {
            Log.w(TAG, "写缓存失败: ${it.javaClass.simpleName}")
            runCatching { cacheFile(ctx).delete() }
        }
    }

    /** AES-GCM 密钥保存在 Android Keystore，磁盘缓存不再落明文。API 21/22 无 Keystore AES，缓存只留内存。 */
    @Synchronized
    private fun cacheKey(): SecretKey? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(CACHE_KEY_ALIAS, null) as? SecretKey) ?: run {
                val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                gen.init(
                    KeyGenParameterSpec.Builder(
                        CACHE_KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
                gen.generateKey()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "缓存加密密钥不可用: ${t.javaClass.simpleName}")
            null
        }
    }

    private fun encryptCache(plain: ByteArray): ByteArray? {
        val key = cacheKey() ?: return null
        return try {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val enc = cipher.doFinal(plain)
            CACHE_MAGIC.toByteArray(Charsets.UTF_8) + iv + enc
        } catch (t: Throwable) {
            Log.w(TAG, "缓存加密失败: ${t.javaClass.simpleName}")
            null
        }
    }

    private fun decryptCache(raw: ByteArray): ByteArray? {
        val magic = CACHE_MAGIC.toByteArray(Charsets.UTF_8)
        if (raw.size < magic.size + 12 + 16) return null
        for (i in magic.indices) if (raw[i] != magic[i]) return null
        val key = cacheKey() ?: return null
        return try {
            val iv = raw.copyOfRange(magic.size, magic.size + 12)
            val enc = raw.copyOfRange(magic.size + 12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.doFinal(enc)
        } catch (t: Throwable) {
            Log.w(TAG, "缓存解密失败: ${t.javaClass.simpleName}")
            null
        }
    }

    // ---------------------------------------------------------------- 入口

    /**
     * 加载频道：版本一致直接用磁盘缓存，否则重新拉源解析。
     * 任何一步失败都回调 null，由调用方回落到服务端下发的频道。
     */
    @Volatile
    private var loading = false
    private val loadLock = Any()
    private val pendingLoad = ArrayList<(Parsed?) -> Unit>()
    private val buildExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "litv-m3u").apply { isDaemon = true }
    }

    private fun dispatchMain(action: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) action()
        else android.os.Handler(android.os.Looper.getMainLooper()).post { runCatching { action() } }
    }

    /** 补 epgId 时要用到节目单的 名称→id 映射 */
    @Volatile
    private var ctxRef: Context? = null
    @Volatile
    private var epgRef: XmltvEpg? = null

    fun load(
        ctx: Context,
        api: Api,
        dlKey: String,
        epg: XmltvEpg? = null,
        onDone: (Parsed?) -> Unit,
    ) {
        val appCtx = ctx.applicationContext
        this.ctxRef = appCtx
        this.epgRef = epg
        // 幂等：bootstrap 可能被调用两次（缓存 + 网络、或界面重建），
        // 不去重就会重复下载 m3u、并且回调打到已经销毁的 Activity 上。
        synchronized(loadLock) {
            if (loading) {
                Log.i(TAG, "已在加载中，合并重复请求")
                // 合并进最终结果的通知列表；即使下面直接回了旧缓存，
                // 新拉取完成后也要再次通知它刷新界面。
                pendingLoad.add(onDone)
                // 有缓存先给缓存（调用方立刻可用），最终结果仍会再回调一次。
                val cached = current
                if (cached != null) {
                    dispatchMain { onDone(cached) }
                }
                return
            }
            loading = true
        }

        fun finish(result: Parsed?, msg: String? = null) {
            val callbacks: List<(Parsed?) -> Unit>
            synchronized(loadLock) {
                loading = false
                callbacks = ArrayList(pendingLoad)
                pendingLoad.clear()
            }
            msg?.let { Log.w(TAG, "channel-src 失败（$it），回落服务端频道") }
            dispatchMain {
                runCatching { onDone(result) }
                for (cb in callbacks) runCatching { cb(result) }
            }
        }

        // 磁盘读取与解析都放到后台线程，避免 bootstrap 时在主线程读文件。
        buildExecutor.execute {
            runCatching {
                // ★ 先用磁盘缓存顶上：起播不该等网络。
                readCache(appCtx)?.let { cached ->
                    val shown = adopt(cached)
                    dispatchMain { runCatching { onDone(shown) } }
                }
            }
            runCatching {
                api.channelSrc(
                    onOk = { env ->
                        buildExecutor.execute {
                            val result = runCatching { build(appCtx, api, env, dlKey) }.getOrNull()
                            if (result == null) Log.w(TAG, "客户端解析失败，回落服务端频道")
                            else Log.i(TAG, "客户端频道就绪：${result.channels.size} 个 / 版本 ${result.version}")
                            finish(result)
                        }
                    },
                    onErr = { msg ->
                        finish(null, msg)
                    },
                )
            }.onFailure { t ->
                finish(null, t.javaClass.simpleName)
            }
        }
    }

    /** 后台线程里跑：解密 → 版本比对 → 拉源 → 解析 → 过滤 → 缓存。 */
    private fun build(ctx: Context, api: Api, env: JSONObject, dlKey: String): Parsed? {
        val payload = decrypt(env, dlKey) ?: return readCache(ctx)
        val version = payload.optString("version", "0")

        readCache(ctx)?.let { cached ->
            if (cached.version == version) return adopt(cached)
        }

        val urls = payload.optJSONArray("urls") ?: return null
        val policy = payload.optJSONObject("policy")
        val hiddenGroups = policy?.optJSONArray("groups_hidden").strList()
        val hiddenChannels = policy?.optJSONArray("channels_hidden").strList()

        val merged = LinkedHashMap<String, Channel>()
        val urlById = HashMap<Long, String>()
        val headersById = HashMap<Long, Map<String, String>>()

        val sourceLimit = minOf(urls.length(), MAX_SOURCE_COUNT)
        for (i in 0 until sourceLimit) {
            val u = urls.optJSONObject(i) ?: continue
            val text = api.fetchText(u.optString("url"), u.optString("ua"), u.optString("referer"))
            if (text.isNullOrBlank()) {
                Log.w(TAG, "源拉取失败：" + u.optString("name"))
                continue
            }
            if (text.length > MAX_SOURCE_CHARS) {
                Log.w(TAG, "源内容超限，跳过")
                continue
            }
            mergeInto(
                text, merged, urlById, headersById,
                defaultUa = u.optString("ua"),
                defaultReferer = u.optString("referer"),
            )
        }

        val kept = merged.values.filter { it.group !in hiddenGroups && it.name !in hiddenChannels }
        if (kept.isEmpty()) return readCache(ctx)

        val keepIds = kept.map { it.id }.toSet()
        urlById.keys.retainAll(keepIds)
        headersById.keys.retainAll(keepIds)

        // 没有 tvg-id 的频道：用显示名去 xmltv 的 <display-name> 里找回 epg_id。
        // 服务端入库时就是这么对的（build.mjs），客户端跳过后节目单会全空。
        val epg = epgRef
        val fixed = if (epg == null) kept else kept.map { ch ->
            if (ch.epgId.isNotBlank()) ch
            else {
                val id = epg.idByName(ch.name)
                if (id.isBlank()) ch else ch.copy(epgId = id)
            }
        }
        Log.i(TAG, "epgId 补齐：" + fixed.count { it.epgId.isNotBlank() } + "/" + fixed.size)

        val parsed = Parsed(version, fixed, urlById, headersById)
        writeCache(ctx, parsed)
        return adopt(parsed)
    }

    // ---------------------------------------------------------------- m3u 解析

    /** 与 build.mjs 的 normalizeName 等价（不用正则，避免多层转义被吃掉）。 */
    private fun normalizeName(name: String): String {
        val sb = StringBuilder()
        for (ch in name.lowercase()) {
            val c = ch.code
            if (c <= 32 || c == 92 || c == 47 || c == 124 || c == 183) continue
            if (ch == '-' || ch == '_' || ch == '.') continue
            sb.append(ch)
        }
        return sb.toString()
    }

    /** #EXTINF 的属性段与名字之间用逗号分隔，但属性值里也可能有逗号。 */
    private fun commaOutsideQuotes(line: String): Int {
        var inQuote = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') inQuote = !inQuote
            else if (c == ',' && !inQuote) return i
        }
        return -1
    }

    private val ATTR_RE = Regex("([A-Za-z0-9_-]+)=\"([^\"]*)\"")

    private fun attr(head: String, key: String): String {
        for (m in ATTR_RE.findAll(head)) {
            if (m.groupValues[1].lowercase() == key) return m.groupValues[2]
        }
        return ""
    }

    private fun JSONArray?.strList(): List<String> {
        if (this == null) return emptyList()
        val out = ArrayList<String>(length())
        for (i in 0 until length()) if (!isNull(i)) out.add(optString(i))
        return out
    }

    /** 把一个源的文件内容合并进总表；同一频道的备用线路只保留第一条。 */
    fun mergeInto(
        text: String,
        merged: MutableMap<String, Channel>,
        urlById: MutableMap<Long, String>,
        headersById: MutableMap<Long, Map<String, String>>,
        defaultUa: String = "",
        defaultReferer: String = "",
    ) {
        // ★ 先判格式，再分流。
        //
        // 以前这里只有 M3U 一条路：不是 `#EXTINF` 开头的地址行一律被
        // `if (!pending) continue` 丢掉。于是 TXT 源（`分组,#genre#` +
        // `频道名,地址`）整份被跳过 —— 一条频道都构造不出来，build() 拿到
        // 空表就回落，用户看到的就是「这个源没识别出来」。
        // 国内 IPTV 源里 TXT 是主流形态，不是边缘格式。
        //
        // 判据逐条对齐 edge/scripts/build.mjs 的 detectFormat：
        // 名字必须与 D1 里 channels.name 一致，否则按名字下发的
        // 屏蔽清单（policy.channels_hidden）会全部失效。
        if (detectFormat(text) == "txt") {
            mergeTXT(text, merged, urlById, headersById, defaultUa, defaultReferer)
            return
        }
        mergeM3U(text, merged, urlById, headersById, defaultUa, defaultReferer)
    }

    /** 格式嗅探：与 build.mjs 的 detectFormat、server 的 parse.Detect 同一套判据。 */
    private fun detectFormat(text: String): String {
        val t = text.removePrefix("\uFEFF").trimStart()
        if (t.isEmpty()) return "empty"
        if (t[0] == '{' || t[0] == '[') return "json"
        if (t[0] == '<') return "html"
        val head = t.take(512)
        if (head.contains("#EXTM3U") || head.contains("#EXTINF")) return "m3u"
        if (head.contains("#genre#")) return "txt"
        for (line in head.lines()) {
            if (line.contains(',') && line.contains("://")) return "txt"
        }
        return "unknown"
    }

    private fun mergeM3U(
        text: String,
        merged: MutableMap<String, Channel>,
        urlById: MutableMap<Long, String>,
        headersById: MutableMap<Long, Map<String, String>>,
        defaultUa: String,
        defaultReferer: String,
    ) {
        var name = ""
        var tvgId = ""
        var logo = ""
        var group = ""
        var ua = ""
        var referer = ""
        var pending = false

        // lines() 按任意换行符切分，省掉转义
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#EXTM3U")) continue
            if (line.startsWith("#EXTINF")) {
                val comma = commaOutsideQuotes(line)
                val head = if (comma > 0) line.substring(0, comma) else line
                name = if (comma > 0) line.substring(comma + 1).trim() else ""
                tvgId = attr(head, "tvg-id")
                logo = attr(head, "tvg-logo")
                group = attr(head, "group-title")
                ua = ""
                referer = ""
                pending = true
                continue
            }
            if (line.startsWith("#EXTGRP:")) {
                if (pending && group.isEmpty()) group = line.removePrefix("#EXTGRP:").trim()
                continue
            }
            if (line.startsWith("#EXTVLCOPT:")) {
                val opt = line.removePrefix("#EXTVLCOPT:")
                val eq = opt.indexOf('=')
                if (pending && eq > 0) {
                    val k = opt.substring(0, eq).trim().lowercase()
                    val v = opt.substring(eq + 1).trim()
                    if (k == "http-user-agent") ua = v
                    else if (k == "http-referrer" || k == "http-referer") referer = v
                }
                continue
            }
            if (line.startsWith("#")) continue
            if (!pending) continue

            putChannel(name, tvgId, logo, group, line, ua, referer, defaultUa, defaultReferer,
                merged, urlById, headersById)
            pending = false
        }
    }

    /**
     * TXT 源：`分组,#genre#` 切组，`频道名,地址` 一条频道。
     *
     * 与 build.mjs 的 parseTXT 严格一致（不做 `$` 后缀剥离、不做额外过滤）——
     * 服务端的 channels.name 就是那套规则算出来的，这里多改一处就会让
     * 按名字下发的屏蔽/改名对不上。
     */
    private fun mergeTXT(
        text: String,
        merged: MutableMap<String, Channel>,
        urlById: MutableMap<Long, String>,
        headersById: MutableMap<Long, Map<String, String>>,
        defaultUa: String,
        defaultReferer: String,
    ) {
        var group = "未分组"
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue

            if (line.contains("#genre#")) {
                val g = line.substringBefore(',').replace("#genre#", "").trim()
                if (g.isNotEmpty()) group = g
                continue
            }

            val (name, url) = splitNameURL(line)
            if (url.isEmpty() || !looksLikeURL(url)) continue

            putChannel(name, "", "", group, url, "", "", defaultUa, defaultReferer,
                merged, urlById, headersById)
        }
    }

    /** 与 parse.go / build.mjs 同一份协议白名单。 */
    private val URL_PROTOCOLS = listOf(
        "http://", "https://", "rtsp://", "rtmp://", "rtp://", "udp://",
        "rtp2://", "p3p://", "p2p://", "mitv://", "igmp://",
    )

    private fun looksLikeURL(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty() || t.length > 4096) return false
        if (t.any { it.code <= 0x20 || it.code == 0x7f }) return false
        val lower = t.lowercase()
        if (!URL_PROTOCOLS.any { lower.startsWith(it) }) return false
        // 拒绝 file://、data: 等协议以及 `http://` 后没有目标的情况。
        val rest = lower.substringAfter("://")
        return rest.isNotEmpty() && !rest.startsWith("/")
    }

    /**
     * 把 `名字,地址` 拆开：从右往左找第一个后面紧跟协议头的逗号
     * （频道名里可能带逗号，地址也可能是 `rtp://239.1.1.1:5002` 这种）。
     */
    private fun splitNameURL(line: String): Pair<String, String> {
        for (i in line.length - 1 downTo 0) {
            if (line[i] != ',') continue
            val rest = line.substring(i + 1).trim()
            if (looksLikeURL(rest)) return line.substring(0, i).trim() to rest
        }
        val idx = line.indexOf(',')
        if (idx < 0) return "" to ""
        return line.substring(0, idx).trim() to line.substring(idx + 1).trim()
    }

    /** 构造/合并一条频道（M3U 与 TXT 共用，保证两边的键与 headers 规则一致）。 */
    private fun putChannel(
        name: String,
        tvgId: String,
        logo: String,
        group: String,
        url: String,
        ua: String,
        referer: String,
        defaultUa: String,
        defaultReferer: String,
        merged: MutableMap<String, Channel>,
        urlById: MutableMap<Long, String>,
        headersById: MutableMap<Long, Map<String, String>>,
    ) {
        if (merged.size >= MAX_CHANNELS) return
        if (!looksLikeURL(url)) return
        val key = if (tvgId.isNotEmpty()) "id:$tvgId" else "name:" + normalizeName(name)
        if (merged.containsKey(key)) return
        // 稳定 63 位 id：SHA-256 前 8 字节；真遇到碰撞则加盐重算，保证同一份源内唯一。
        var id = stableId(key)
        var salt = 0
        // urlById 与 merged 一一对应，使用它的 keySet 做 O(1) 碰撞检测。
        while (urlById.containsKey(id)) {
            salt++
            id = stableId("$key#$salt")
        }

        merged[key] = Channel(
            id = id,
            number = merged.size + 1,
            name = name.take(200),
            group = group.ifEmpty { "未分组" }.take(100),
            logo = logo.take(2048),
            tvgId = tvgId.take(200),
            epgId = tvgId.take(200),
            enabled = true,
        )
        urlById[id] = url
        // 频道自己没写 #EXTVLCOPT 时，用**源级别**的 UA/Referer 兜底。
        // 源的 UA 配在管理台的 sources 里，只用在"拉 m3u"上一次是不够的：
        // 播放同样要带，否则源站校验不通过 —— 用户看到的就是"手动选台 UA 没了"。
        val effUa = ua.ifEmpty { defaultUa }
        val effReferer = referer.ifEmpty { defaultReferer }
        if (effUa.isNotEmpty() || effReferer.isNotEmpty()) {
            val h = HashMap<String, String>()
            if (effUa.isNotEmpty()) h["User-Agent"] = effUa
            if (effReferer.isNotEmpty()) h["Referer"] = effReferer
            headersById[id] = h
        }
    }

    private fun stableId(key: String): Long {
        val d = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (d[i].toLong() and 0xffL)
        val id = v and 0x7FFFFFFFFFFFFFFFL
        return if (id == 0L) 1L else id
    }

    /**
     * 记到内存（播放时按 id 取地址）。
     *
     * 这里统一追加**央视频内置源**：
     * - 它是静态频道表 + 起播时现算地址，所以不进磁盘缓存（缓存只存 m3u 解析结果）；
     * - 放在 adopt 里追加，[build] 与 [readCache] 两条路径一次覆盖；
     * - 频道 id 用负数（见 YspClient.SOURCE_ID），不会与服务端分配的 id 冲突。
     */
    fun adopt(p: Parsed): Parsed {
        val withBuiltin = p.copy(channels = p.channels + com.litv.tv.data.YspClient.toChannels())
        current = withBuiltin
        return withBuiltin
    }
}
