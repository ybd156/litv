import XCTest

/// `ChannelStore.merge` 的格式分流与 TXT 解析。
///
/// 守的是 2026-12-12 线上那个「源没识别出来」：TXT 源（`分组,#genre#` +
/// `频道名,地址`）送进只认 `#EXTINF` 的解析器，一条频道都构造不出来，
/// 拉到的频道表是空的，用户看到的就是"这个源没识别出来"。
///
/// 断言打在结果上（频道数 / 名字 / 分组 / 地址 / headers），不碰解析细节。
final class ChannelStoreTxtTests: XCTestCase {

    private struct Parsed {
        var merged: [String: Channel] = [:]
        var urlById: [Int64: String] = [:]
        var headersById: [Int64: [String: String]] = [:]
    }

    private func parse(_ text: String, ua: String = "", referer: String = "") -> Parsed {
        var p = Parsed()
        ChannelStore.merge(text: text, into: &p.merged, urlById: &p.urlById,
                           headersById: &p.headersById, defaultUA: ua, defaultReferer: referer)
        return p
    }

    /// 真实源（taoiptv 44025.txt）的形态：`#genre#` 分组 + 组播转单播地址。
    func testParsesTxtSourceWithGenreGroups() {
        let text = """
        央视频道,#genre#
        CCTV1,http://120.234.187.66:10086/rtp/239.10.0.114:1025
        CCTV2,http://120.234.187.66:10086/rtp/239.10.0.115:1026
        卫视频道,#genre#
        湖南卫视,http://gzgxzm.dpdns.org:8080/rtp/239.10.2.1:5140
        更新时间,#genre#
        2026-10-10 08:04:02,https://taoiptv.com/time.mp4
        """

        let p = parse(text)

        XCTAssertEqual(p.merged.count, 4, "TXT 源必须解析出全部频道")
        XCTAssertEqual(p.urlById.count, 4)

        guard let cctv1 = p.merged["name:cctv1"] else {
            return XCTFail("没构造出 CCTV1")
        }
        XCTAssertEqual(cctv1.name, "CCTV1")
        XCTAssertEqual(cctv1.group, "央视频道")
        XCTAssertEqual(p.urlById[cctv1.id],
                       "http://120.234.187.66:10086/rtp/239.10.0.114:1025")

        XCTAssertEqual(p.merged["name:湖南卫视"]?.group, "卫视频道")
        XCTAssertEqual(p.merged.values.map(\.number).sorted(), [1, 2, 3, 4])
    }

    /// 没有 `#genre#` 但有 `名字,协议头地址` 行，也要按 TXT 认。
    func testDetectsTxtWithoutGenreMarker() {
        let p = parse("CCTV5,http://example.com/5.m3u8")
        XCTAssertEqual(p.merged.count, 1)
        XCTAssertEqual(p.merged["name:cctv5"]?.group, "未分组")
    }

    /// M3U 仍然走老路：tvg-id / group-title / EXTVLCOPT 全部照旧。
    func testM3UStillParses() {
        let text = """
        #EXTM3U
        #EXTINF:-1 tvg-id="cctv1" tvg-logo="http://x/1.png" group-title="央视",CCTV-1 综合
        #EXTVLCOPT:http-user-agent=UA1
        #EXTVLCOPT:http-referrer=http://ref/
        http://a/1.m3u8
        """

        let p = parse(text)
        XCTAssertEqual(p.merged.count, 1)

        guard let ch = p.merged["id:cctv1"] else {
            return XCTFail("没构造出 id:cctv1")
        }
        XCTAssertEqual(ch.name, "CCTV-1 综合")
        XCTAssertEqual(ch.group, "央视")
        XCTAssertEqual(ch.epgId, "cctv1")
        XCTAssertEqual(p.urlById[ch.id], "http://a/1.m3u8")
        XCTAssertEqual(p.headersById[ch.id]?["User-Agent"], "UA1")
        XCTAssertEqual(p.headersById[ch.id]?["Referer"], "http://ref/")
    }

    /// TXT 行没有 EXTVLCOPT，源级别的 UA/Referer 必须兜底到每条频道上。
    func testTxtInheritsSourceLevelHeaders() {
        let p = parse("CCTV1,http://a/1.m3u8", ua: "SRCUA", referer: "http://src/")
        guard let ch = p.merged.values.first else {
            return XCTFail("没构造出频道")
        }
        XCTAssertEqual(p.headersById[ch.id]?["User-Agent"], "SRCUA")
        XCTAssertEqual(p.headersById[ch.id]?["Referer"], "http://src/")
    }

    /// 频道名里带逗号：从右往左找紧跟协议头的那个逗号。
    func testSplitsNameContainingComma() {
        let p = parse("凤凰,资讯台,rtp://239.1.1.1:5002")
        guard let ch = p.merged.values.first else {
            return XCTFail("没构造出频道")
        }
        XCTAssertEqual(ch.name, "凤凰,资讯台")
        XCTAssertEqual(p.urlById[ch.id], "rtp://239.1.1.1:5002")
    }

    /// 同一频道多条线路只留第一条（与 M3U 的行为一致）。
    func testKeepsFirstUrlForDuplicateChannel() {
        let p = parse("""
        CCTV1,http://a/1.m3u8
        CCTV1,http://b/2.m3u8
        """)
        XCTAssertEqual(p.merged.count, 1)
        guard let ch = p.merged.values.first else {
            return XCTFail("没构造出频道")
        }
        XCTAssertEqual(p.urlById[ch.id], "http://a/1.m3u8")
    }

    /// 没有协议头的行不是频道，别造出空地址的假频道。
    func testSkipsLinesWithoutProtocol() {
        let p = parse("""
        央视频道,#genre#
        坏行,这不是地址
        CCTV1,http://a/1.m3u8
        """)
        XCTAssertEqual(p.merged.count, 1)
        XCTAssertEqual(p.merged.values.first?.name, "CCTV1")
    }

    /// HTML / JSON / 空响应不是源内容，不能当成频道表。
    func testRejectsNonPlaylistPayloads() {
        XCTAssertEqual(parse("<!doctype html><html><body>403</body></html>").merged.count, 0)
        XCTAssertEqual(parse(#"{"code":403,"msg":"forbidden"}"#).merged.count, 0)
        XCTAssertEqual(parse("").merged.count, 0)
    }

    /// 缓存算法号必须跟着解析能力走：TXT 支持是 4，退回 3 会继续吃旧的空表。
    func testCacheAlgoCoversTxtSupport() {
        XCTAssertEqual(ChannelStore.cacheAlgo, 4)
    }

    /// Windows 工具导出的源常带 UTF-8 BOM：BOM 不能粘在分组名/频道名上。
    func testTxtWithBOMDoesNotPolluteGroupName() {
        let text = "\u{FEFF}央视频道,#genre#\nCCTV1,http://a/1.m3u8\n"
        let p = parse(text)
        XCTAssertEqual(p.merged.count, 1)
        guard let ch = p.merged["name:cctv1"] else {
            return XCTFail("BOM 导致频道名没解析出来")
        }
        XCTAssertEqual(ch.name, "CCTV1")
        XCTAssertEqual(ch.group, "央视频道")
        XCTAssertEqual(p.urlById[ch.id], "http://a/1.m3u8")
    }

    /// M3U 带 BOM 同样要能识别并去掉 BOM。
    func testM3UWithBOMStillParses() {
        let text = "\u{FEFF}#EXTM3U\n#EXTINF:-1 group-title=\"央视\",CCTV1\nhttp://a/1.m3u8\n"
        let p = parse(text)
        XCTAssertEqual(p.merged.count, 1)
        guard let ch = p.merged.values.first else {
            return XCTFail("BOM 导致 M3U 没解析出来")
        }
        XCTAssertEqual(ch.name, "CCTV1")
        XCTAssertEqual(ch.group, "央视")
        XCTAssertEqual(p.urlById[ch.id], "http://a/1.m3u8")
    }
}
