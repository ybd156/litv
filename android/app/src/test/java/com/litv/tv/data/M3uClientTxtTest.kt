package com.litv.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [M3uClient.mergeInto] 的格式分流与 TXT 解析。
 *
 * 守的是 2026-12-12 线上那个「源没识别出来」：TXT 源（`分组,#genre#` +
 * `频道名,地址`）送进只认 `#EXTINF` 的解析器，一条频道都构造不出来，
 * build() 拿到空表就回落，用户看到的就是"这个源没识别出来"。
 *
 * 断言都打在**结果**上（频道数 / 名字 / 分组 / 地址 / headers），
 * 不碰内部键名与解析细节。
 */
class M3uClientTxtTest {

    @Before
    fun quietLogs() {
        // 纯 JVM 单测里 android.util.Log 未实现，会抛 "Method ... not mocked"
        M3uClient.logInfo = {}
        M3uClient.logWarn = {}
    }

    private class Parsed(
        val merged: MutableMap<String, Channel>,
        val urlById: MutableMap<Long, String>,
        val headersById: MutableMap<Long, Map<String, String>>,
    )

    private fun parse(text: String, ua: String = "", referer: String = ""): Parsed {
        val merged = LinkedHashMap<String, Channel>()
        val urlById = HashMap<Long, String>()
        val headersById = HashMap<Long, Map<String, String>>()
        M3uClient.mergeInto(text, merged, urlById, headersById, ua, referer)
        return Parsed(merged, urlById, headersById)
    }

    /** 真实源（taoiptv 44025.txt）的形态：`#genre#` 分组 + 组播转单播地址。 */
    @Test
    fun parsesTxtSourceWithGenreGroups() {
        val text = """
            央视频道,#genre#
            CCTV1,http://120.234.187.66:10086/rtp/239.10.0.114:1025
            CCTV2,http://120.234.187.66:10086/rtp/239.10.0.115:1026
            卫视频道,#genre#
            湖南卫视,http://gzgxzm.dpdns.org:8080/rtp/239.10.2.1:5140
            更新时间,#genre#
            2026-10-10 08:04:02,https://taoiptv.com/time.mp4
        """.trimIndent()

        val p = parse(text)

        assertEquals("TXT 源必须解析出全部频道", 4, p.merged.size)

        val cctv1 = p.merged.getValue("name:cctv1")
        assertEquals("CCTV1", cctv1.name)
        assertEquals("央视频道", cctv1.group)
        assertEquals(1, cctv1.number)
        assertEquals(
            "http://120.234.187.66:10086/rtp/239.10.0.114:1025",
            p.urlById[cctv1.id],
        )

        val hnws = p.merged.getValue("name:湖南卫视")
        assertEquals("卫视频道", hnws.group)

        assertEquals("频道号必须连续", listOf(1, 2, 3, 4), p.merged.values.map { it.number })
    }

    /** 没有 `#genre#` 但有 `名字,协议头地址` 行，也要按 TXT 认。 */
    @Test
    fun detectsTxtWithoutGenreMarker() {
        val p = parse("CCTV5,http://example.com/5.m3u8")
        assertEquals(1, p.merged.size)
        assertEquals("未分组", p.merged.getValue("name:cctv5").group)
    }

    /** M3U 仍然走老路：tvg-id / group-title / EXTVLCOPT 全部照旧。 */
    @Test
    fun m3uStillParses() {
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-id="cctv1" tvg-logo="http://x/1.png" group-title="央视",CCTV-1 综合
            #EXTVLCOPT:http-user-agent=UA1
            #EXTVLCOPT:http-referrer=http://ref/
            http://a/1.m3u8
        """.trimIndent()

        val p = parse(text)
        assertEquals(1, p.merged.size)

        val ch = p.merged.getValue("id:cctv1")
        assertEquals("CCTV-1 综合", ch.name)
        assertEquals("央视", ch.group)
        assertEquals("cctv1", ch.epgId)
        assertEquals("http://a/1.m3u8", p.urlById[ch.id])
        assertEquals("UA1", p.headersById[ch.id]?.get("User-Agent"))
        assertEquals("http://ref/", p.headersById[ch.id]?.get("Referer"))
    }

    /** TXT 行没有 EXTVLCOPT，源级别的 UA/Referer 必须兜底到每条频道上。 */
    @Test
    fun txtInheritsSourceLevelHeaders() {
        val p = parse("CCTV1,http://a/1.m3u8", ua = "SRCUA", referer = "http://src/")
        val ch = p.merged.values.single()
        assertEquals("SRCUA", p.headersById[ch.id]?.get("User-Agent"))
        assertEquals("http://src/", p.headersById[ch.id]?.get("Referer"))
    }

    /** 频道名里带逗号：从右往左找紧跟协议头的那个逗号。 */
    @Test
    fun splitsNameContainingComma() {
        val p = parse("凤凰,资讯台,rtp://239.1.1.1:5002")
        val ch = p.merged.values.single()
        assertEquals("凤凰,资讯台", ch.name)
        assertEquals("rtp://239.1.1.1:5002", p.urlById[ch.id])
    }

    /** 同一频道多条线路只留第一条（与 M3U 的行为一致）。 */
    @Test
    fun keepsFirstUrlForDuplicateChannel() {
        val text = """
            CCTV1,http://a/1.m3u8
            CCTV1,http://b/2.m3u8
        """.trimIndent()
        val p = parse(text)
        assertEquals(1, p.merged.size)
        assertEquals("http://a/1.m3u8", p.urlById.getValue(p.merged.values.single().id))
    }

    /** 没有协议头的行不是频道，别造出空地址的假频道。 */
    @Test
    fun skipsLinesWithoutProtocol() {
        val text = """
            央视频道,#genre#
            坏行,这不是地址
            CCTV1,http://a/1.m3u8
        """.trimIndent()
        val p = parse(text)
        assertEquals(1, p.merged.size)
        assertEquals("CCTV1", p.merged.values.single().name)
    }

    /** HTML / JSON / 空响应不是源内容，不能当成频道表。 */
    @Test
    fun rejectsNonPlaylistPayloads() {
        assertEquals(0, parse("<!doctype html><html><body>403</body></html>").merged.size)
        assertEquals(0, parse("""{"code":403,"msg":"forbidden"}""").merged.size)
        assertEquals(0, parse("").merged.size)
        assertNull(parse("").urlById[0L])
    }

    /** 注释行（`#` 开头）跳过，但 `#genre#` 行的分组要生效。 */
    @Test
    fun skipsCommentsButKeepsGenre() {
        val text = """
            # 这是注释
            央视频道,#genre#
            CCTV1,http://a/1.m3u8
        """.trimIndent()
        val p = parse(text)
        assertEquals(1, p.merged.size)
        assertEquals("央视频道", p.merged.values.single().group)
        assertTrue(p.headersById.isEmpty())
    }
}
