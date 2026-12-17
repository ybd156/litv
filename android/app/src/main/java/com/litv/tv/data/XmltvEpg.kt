package com.litv.tv.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * 客户端自己下载并解析 xmltv 节目单。
 *
 * ## 为什么放客户端
 *
 * 服务端（edge）跑在 D1 免费额度上，**按行计费**。一份全量节目单几千行，
 * 每天刷一次就是几千行写入 —— 而节目单本质上是「客户端要看的参考数据」，
 * 不是「服务端要算的状态」。所以：
 *
 *   · 服务端只下发 xmltv 的地址（bootstrap 的 `epg_url`）
 *   · 客户端下载一次、解析一次、缓存在本地，之后切台查内存
 *   · 服务端 0 行写入、0 行读取
 *
 * 副作用是节目单永远是最新的：不用等重建，客户端自己决定多久刷一次。
 *
 * ## 体积
 *
 * 典型 xmltv 约 7 MB、3~4 万条节目。解析后常驻内存约 10 MB ——
 * 对电视盒子（1.5 GB 起）可以接受，但**不要**把它塞进 ViewPager 那种
 * 会被反复重建的组件里，这个类是进程级单例。
 *
 * ## 失败策略
 *
 * 任何一步失败都返回 null / 空列表，绝不抛给调用方：
 * 节目单是锦上添花，不能因为它让播放页崩掉。调用方拿到 null 时会回落到
 * 服务端接口（`/api/v1/tv/epg/{id}`），那条路在 [LITV_EPG_IN_D1] 模式下仍然有效。
 */
class XmltvEpg(private val context: Context) {

    data class Program(
        val start: Long,
        val end: Long,
        val title: String,
        val description: String,
        val category: String,
    )

    /** epg_id（= m3u 的 tvg-id / xmltv 的 channel id）→ 该频道的节目，按开始时间升序 */
    private val byChannel = HashMap<String, MutableList<Program>>()

    /**
     * 规范化显示名 → xmltv channel id。
     *
     * 为什么需要：不少源的 m3u 条目**没有 tvg-id**（实测一个源 65 个频道全空），
     * 而服务端入库时会拿频道名去对 xmltv 的 <display-name> 算出 epg_id。
     * 客户端解析要走同一条路，否则节目单永远匹配不上。
     */
    private val nameToId = HashMap<String, String>()
    @Volatile private var loaded = false
    @Volatile private var loading = false
    @Volatile private var loadedAtMs = 0L
    @Volatile private var loadedFrom = ""

    /** 同一时刻只允许一个加载任务；并发调用者排队等同一结果。 */
    private val pendingReady = ArrayList<(Boolean) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 已解析到多少条节目（调试/统计用） */
    @Volatile var programCount = 0
        private set

    private fun dispatchMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action()
        else mainHandler.post { runCatching { action() } }
    }


    fun isReady(): Boolean = loaded

    /**
     * 取某个频道的节目。返回 null 表示「还没准备好」，调用方该回落到服务端。
     * 返回空列表表示「确实没有这个频道的节目」。
     */
    /** xmltv 是否已下载并解析完。用来区分"还没加载"和"这个台确实没有节目单"。 */
    val ready: Boolean get() = loaded

    /**
     * 是否已有可用的解析结果缓存。
     *
     * 有缓存时加载只要几百毫秒，可以很早就开始；
     * 没缓存时要解析 3.7 万条 XML（几秒 + 大量 GC），必须错开播放起播。
     */
    fun hasParsedCache(): Boolean {
        val xml = cacheFile()
        return xml.exists() && !expired() && binUsable(xml)
    }

    /**
     * 按频道显示名找 xmltv id。
     *
     * 先精确匹配；失败再做**前缀匹配** —— 源里常见「CCTV1-MCP」「CCTV1-HD」这种
     * 带后缀的写法，而 xmltv 里只有 CCTV1。规范化把 - 去掉后是
     * cctv1mcp vs cctv1，精确比必然落空，这就是节目单一直空的原因。
     * 取"最长且是频道名前缀"的那个，避免 CCT1/CCTV1 这类误配。
     */
    fun idByName(name: String): String {
        if (name.isBlank()) return ""
        val n = normalizeName(name)
        if (n.isEmpty()) return ""
        synchronized(this) {
            nameToId[n]?.let { return it }
            var bestId = ""
            var bestLen = 0
            for ((k, v) in nameToId) {
                if (k.isNotEmpty() && k.length > bestLen && n.startsWith(k)) {
                    bestId = v
                    bestLen = k.length
                }
            }
            return bestId
        }
    }

    /** 与 build.mjs 的 normalizeName 一致 */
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

    fun programsFor(epgId: String): List<Program>? {
        synchronized(this) {
            if (!loaded) return null
            if (epgId.isBlank()) return emptyList()
            // 返回快照引用即可：列表在发布后不再修改。
            return byChannel[epgId] ?: emptyList()
        }
    }

    /**
     * 确保数据就绪，然后回调（主线程之外调用）。
     *
     * @param url bootstrap 下发的 xmltv 地址
     * @param onReady 成功与否都会回调；失败时 loaded 仍是 false，调用方回落到服务端
     */
    /** 强制重新下载（跨天时调用）。 */
    fun forceRefresh(url: String, onReady: (Boolean) -> Unit) {
        synchronized(this) {
            loaded = false
            loadedFrom = ""
            loadedAtMs = 0
            cacheFile().delete()
        }
        ensure(url, onReady)
    }

    fun ensure(url: String, onReady: (Boolean) -> Unit) {
        if (url.isBlank()) {
            // 静默返回过一次，结果节目列整列空白却查不到原因（用户报「节目单没了」时
            // logcat 里一条 XmltvEpg 相关的行都没有）。前置条件不满足必须留下痕迹。
            Log.w(TAG, "节目单地址为空，跳过加载（服务端没下发 epg_url）")
            dispatchMain { onReady(false) }
            return
        }
        synchronized(this) {
            // 同一个地址、缓存未过期：直接复用
            if (loaded && loadedFrom == url && !expired()) {
                dispatchMain { onReady(true) }
                return
            }
            if (loading) {
                pendingReady.add(onReady)
                return
            }
            loading = true
            pendingReady.add(onReady)
        }

        EPG_EXECUTOR.execute {
            val ok = try {
                val file = cacheFile()
                if (!file.exists() || file.length() < 1024 || expired()) {
                    download(url, file)
                    // xml 换了，旧的解析结果作废
                    binFile().delete()
                }
                // ★ 先试解析结果缓存：xmltv 有 3.7 万条，解析一次要好几秒
                //   （模拟器上量到 25 秒，含下载）。二进制缓存读起来是百毫秒级。
                val fromBin = if (binUsable(file)) loadBinary(binFile()) else false
                if (!fromBin) {
                    parse(file)
                    saveBinary(binFile())
                }
                synchronized(this) {
                    loadedFrom = url
                    loadedAtMs = System.currentTimeMillis()
                }
                true
            } catch (t: Throwable) {
                Log.w(TAG, "节目单解析失败：${t.javaClass.simpleName}")
                false
            }
            // ★ 这里以前只清了 loading，**从没把 loaded 置成 true**。
            // 于是 ready 永远 false、programsFor() 永远返回 null ——
            // "用本地节目单"这条路根本没生效过（列表里的节目名一直是服务端的 now，
            // 服务端一空，整列节目名和进度条就一起消失）。
            val callbacks: List<(Boolean) -> Unit>
            synchronized(this) {
                loading = false
                loaded = ok
                callbacks = ArrayList(pendingReady)
                pendingReady.clear()
            }
            dispatchMain {
                for (cb in callbacks) runCatching { cb(ok) }
            }
        }
    }

    /**
     * 缓存是否过期。
     *
     * ★ 用**文件修改时间**判断，不是内存里的 loadedAtMs。
     * 原来只看内存时间戳：进程重启后 loadedAtMs 会被设成"现在"，
     * 于是磁盘上那份哪怕是一周前的 xmltv 也被当成刚下过，永远不刷新——
     * 电视盒子常年不关机、但会因升级/断电重启，这个坑一定会踩到。
     */
    private fun expired(): Boolean {
        val f = cacheFile()
        if (!f.exists()) return true
        val age = System.currentTimeMillis() - f.lastModified()
        return age > REFRESH_MS
    }


    /**
     * 解析结果缓存文件。
     *
     * xmltv 是 7 MB 的 XML、3.7 万条节目，每次启动重新解析要好几秒
     * （模拟器上含下载共 25 秒）。解析结果落成一个紧凑二进制，
     * 下次启动直接读，几百毫秒。
     */
    private fun binFile(): File = File(context.filesDir, "epg.bin")

    /** 二进制缓存是否比 xml 新（xml 重新下过就作废）。 */
    private fun binUsable(xml: File): Boolean {
        val bin = binFile()
        return bin.exists() && bin.length() > 1024 &&
            bin.lastModified() >= xml.lastModified()
    }

    private fun saveBinary(target: File) {
        val tmp = File(target.absolutePath + ".tmp")
        val channelsSnapshot: Map<String, List<Program>>
        val namesSnapshot: Map<String, String>
        synchronized(this) {
            channelsSnapshot = byChannel.mapValues { it.value.toList() }
            namesSnapshot = HashMap(nameToId)
        }
        try {
            java.io.DataOutputStream(
                java.io.BufferedOutputStream(tmp.outputStream(), 64 * 1024)
            ).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(channelsSnapshot.size)
                for ((id, list) in channelsSnapshot) {
                    out.writeUTF(id)
                    out.writeInt(list.size)
                    for (p in list) {
                        out.writeLong(p.start)
                        out.writeLong(p.end)
                        out.writeUTF(p.title)
                        out.writeUTF(p.description)
                        out.writeUTF(p.category)
                    }
                }
                // 名称→id 映射（给没有 tvg-id 的频道兜底）
                out.writeInt(namesSnapshot.size)
                for ((n, id) in namesSnapshot) {
                    out.writeUTF(n)
                    out.writeUTF(id)
                }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            Log.i(TAG, "节目单解析结果已缓存：${target.length() / 1024} KB")
        } catch (t: Throwable) {
            Log.w(TAG, "写解析缓存失败：${t.javaClass.simpleName}")
            tmp.delete()
        }
    }

    /** 读二进制缓存。成功返回 true；任何异常都返回 false，让调用方回退到解析 XML。 */
    private fun loadBinary(src: File): Boolean {
        return try {
            if (src.length() > MAX_BIN_BYTES) return false
            java.io.DataInputStream(
                java.io.BufferedInputStream(src.inputStream(), 64 * 1024)
            ).use { input ->
                if (input.readInt() != MAGIC) return false
                val channels = input.readInt()
                if (channels <= 0 || channels > MAX_CHANNELS) return false
                val map = HashMap<String, MutableList<Program>>(channels * 2)
                var count = 0
                repeat(channels) {
                    val id = input.readUTF()
                    val n = input.readInt()
                    if (id.length > 256) return false
                    if (n < 0 || n > MAX_PROGRAMS || count + n > MAX_PROGRAMS) return false
                    val list = ArrayList<Program>(n)
                    repeat(n) {
                        val title = input.readUTF()
                        val desc = input.readUTF()
                        val category = input.readUTF()
                        list.add(
                            Program(
                                start = input.readLong(),
                                end = input.readLong(),
                                title = title.take(MAX_TITLE_CHARS),
                                description = desc.take(MAX_DESC_CHARS),
                                category = category.take(MAX_TITLE_CHARS),
                            )
                        )
                    }
                    list.sortBy { it.start }
                    map[id] = list
                    count += n
                }
                val nameCount = runCatching { input.readInt() }.getOrDefault(0)
                if (nameCount < 0 || nameCount > MAX_NAMES) return false
                val names = HashMap<String, String>(nameCount * 2)
                repeat(nameCount) {
                    val k = input.readUTF()
                    val v = input.readUTF()
                    if (k.length <= 256 && v.length <= 256) names[k] = v
                }
                synchronized(this) {
                    byChannel.clear()
                    byChannel.putAll(map)
                    nameToId.clear()
                    nameToId.putAll(names)
                    programCount = count
                    loaded = byChannel.isNotEmpty()
                }
                Log.i(TAG, "节目单读自缓存：${map.size} 个频道 / $count 条")
                true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "读解析缓存失败，回退解析 XML：${t.javaClass.simpleName}")
            false
        }
    }

    private fun cacheFile(): File = File(context.filesDir, "epg.xml")

    private fun download(url: String, target: File) {
        val tmp = File(target.absolutePath + ".tmp")
        var current = url
        var redirects = 0
        try {
            while (true) {
                // XMLTV 地址可以指向用户自己的局域网服务：允许 http/https，但拒绝 file://、userinfo 等。
                val parsed = LocalProxySecurity.parseHttpUrl(current)
                    ?: throw java.io.IOException("bad epg url")
                val conn = (URL(parsed.original).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    instanceFollowRedirects = false
                    setRequestProperty("Accept-Encoding", "identity")
                }
                var next: String? = null
                try {
                    val code = conn.responseCode
                    if (code in 300..399 && code != 304) {
                        if (redirects >= LocalProxySecurity.MAX_REDIRECTS) {
                            throw java.io.IOException("too many redirects")
                        }
                        next = LocalProxySecurity.resolveRedirect(current, conn.getHeaderField("Location"))
                            ?: throw java.io.IOException("bad redirect")
                    } else {
                        if (code != 200) throw java.io.IOException("HTTP $code")
                        if (conn.contentLengthLong > MAX_XML_BYTES) throw java.io.IOException("epg too large")
                        var total = 0L
                        conn.inputStream.use { input ->
                            tmp.outputStream().use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    total += n
                                    if (total > MAX_XML_BYTES) throw java.io.IOException("epg too large")
                                    out.write(buf, 0, n)
                                }
                                out.fd.sync()
                            }
                        }
                        replaceAtomically(tmp, target)
                        return
                    }
                } finally {
                    runCatching { conn.disconnect() }
                }
                current = next ?: throw java.io.IOException("bad redirect")
                redirects++
            }
        } finally {
            // 失败/中断时不能留下半截临时文件。
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun replaceAtomically(tmp: File, target: File) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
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
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun parse(file: File) {
        val map = HashMap<String, MutableList<Program>>()
        val names = HashMap<String, String>()
        var count = 0
        // xmltv 常见是 .gz：按文件头判断，不靠扩展名（重定向后名字可能丢）
        val raw = java.io.BufferedInputStream(file.inputStream(), 64 * 1024)
        raw.mark(4)
        val b0 = raw.read(); val b1 = raw.read()
        raw.reset()
        val input: java.io.InputStream =
            if (b0 == 0x1f && b1 == 0x8b) java.util.zip.GZIPInputStream(raw, 64 * 1024) else raw
        input.use { stream ->
        val parser = XmlPullParserFactory.newInstance().newPullParser().apply {
            setInput(stream, "UTF-8")
        }
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            // <channel id="x"><display-name>名称</display-name></channel>
            if (event == XmlPullParser.START_TAG && parser.name == "channel") {
                val cid = (parser.getAttributeValue(null, "id") ?: "").take(256)
                var dn = ""
                val depth = parser.depth
                while (true) {
                    val ev = parser.next()
                    if (ev == XmlPullParser.END_DOCUMENT) break
                    if (ev == XmlPullParser.END_TAG && parser.depth == depth) break
                    if (ev == XmlPullParser.START_TAG && parser.name == "display-name" && dn.isEmpty()) {
                        dn = parser.nextText().trim()
                    }
                }
                if (cid.isNotEmpty()) {
                    if (dn.isNotEmpty() && names.size < MAX_NAMES) names[normalizeName(dn)] = cid
                    if (names.size < MAX_NAMES) names[normalizeName(cid)] = cid
                }
                event = parser.next()
                continue
            }

            if (event == XmlPullParser.START_TAG && parser.name == "programme") {
                val ch = (parser.getAttributeValue(null, "channel") ?: "").take(256)
                val start = parseTime(parser.getAttributeValue(null, "start"))
                val stop = parseTime(parser.getAttributeValue(null, "stop"))

                // 进到 programme 内部，把它的子标签一次读完再出来。
                // 用 depth 收口：`nextText()` 自己会跳到对应的 END_TAG，
                // 但 title/desc/category 之外的子标签（episode-num 之类）要跳过。
                var title = ""
                var desc = ""
                var cat = ""
                val depth = parser.depth
                while (true) {
                    val ev = parser.next()
                    if (ev == XmlPullParser.END_DOCUMENT) break
                    if (ev == XmlPullParser.END_TAG && parser.depth == depth) break
                    if (ev != XmlPullParser.START_TAG) continue
                    when (parser.name) {
                        "title" -> title = parser.nextText()
                        "desc" -> desc = parser.nextText()
                        "category" -> cat = parser.nextText()
                    }
                }

                if (ch.isNotBlank() && start > 0 && count < MAX_PROGRAMS) {
                    // 没有 stop 的用 +30 分钟兜底，否则进度条会除以零
                    val end = if (stop > start) stop else start + 1800
                    val existing = map[ch]
                    if (existing != null || map.size < MAX_CHANNELS) {
                        map.getOrPut(ch) { mutableListOf() }.add(
                            Program(
                                start = start,
                                end = end,
                                title = title.trim().take(MAX_TITLE_CHARS),
                                description = desc.trim().take(MAX_DESC_CHARS),
                                category = cat.trim().take(MAX_TITLE_CHARS),
                            )
                        )
                        count++
                    }
                }
                event = parser.eventType
                continue
            }
            event = parser.next()
        }

        for ((_, v) in map) v.sortBy { it.start }
        synchronized(this) {
            // 在候选结果读完后一次性替换（避免占用全局锁做 IO）。
            byChannel.replaceWith(map)
            nameToId.clear()
            nameToId.putAll(names)
            programCount = count
            loaded = byChannel.isNotEmpty()
        }
        Log.i(TAG, "节目单就绪：${map.size} 个频道 / $count 条")
        }
    }

    /**
     * xmltv 时间：`20261112155000 +0800`（本地时间是带时区的墙上时间）。
     * 解析成 Unix 秒，客户端一律用秒比较。
     */
    private fun parseTime(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0
        val s = raw.trim()
        val m = TIME_RE.matchEntire(s) ?: return 0
        return try {
            val year = m.groupValues[1].toInt()
            val month = m.groupValues[2].toInt()
            val day = m.groupValues[3].toInt()
            val hour = m.groupValues[4].toInt()
            val minute = m.groupValues[5].toInt()
            val second = m.groupValues[6].toInt()
            val cal = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
                isLenient = false
                clear()
                set(year, month - 1, day, hour, minute, second)
            }
            val sign = m.groupValues[7]
            // 缺省时区按东八区（中文 XMLTV 惯例）；带 ±HHMM 的严格按其偏移换算成 UTC。
            val offsetSeconds = if (sign.isEmpty()) {
                8 * 3600
            } else {
                val oh = m.groupValues[8].toInt()
                val om = m.groupValues[9].toInt()
                if (oh > 14 || om > 59) return 0
                val v = oh * 3600 + om * 60
                if (sign == "-") -v else v
            }
            cal.timeInMillis / 1000 - offsetSeconds
        } catch (t: Throwable) {
            0
        }
    }

    private fun <K, V> HashMap<K, V>.replaceWith(src: Map<K, V>) {
        clear()
        putAll(src)
    }

    private companion object {
        const val TAG = "LITV"
        val TIME_RE = Regex("""^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(?:\s*([+-])(\d{2})(\d{2}))?""")
        const val MAX_XML_BYTES = 128L * 1024 * 1024
        const val MAX_BIN_BYTES = 160L * 1024 * 1024
        const val MAX_CHANNELS = 10_000
        const val MAX_PROGRAMS = 300_000
        const val MAX_NAMES = 100_000
        const val MAX_TITLE_CHARS = 200
        const val MAX_DESC_CHARS = 2_000
        val EPG_EXECUTOR: java.util.concurrent.ExecutorService =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "litv-xmltv").apply { isDaemon = true }
            }
        /** 缓存有效期：节目单一天一变，24 小时足够 */
        const val REFRESH_MS = 24 * 60 * 60 * 1000L
        /** 二进制缓存文件头。改格式就换这个值，旧缓存自动作废。 */
        // v2：多了 名称→xmltv id 映射。老缓存没这段，必须作废重解析，
        // 否则客户端解析的频道找不到 epg_id，节目单永远是空的。
        const val MAGIC = 0x4C495457  // "LITW"（v2）
    }
}
