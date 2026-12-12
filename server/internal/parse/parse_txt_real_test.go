package parse

import (
	"strings"
	"testing"
)

// realTxtHead 是线上源（taoiptv 44025）的真实前若干行：
// 分组行 `分组,#genre#` + 频道行 `名称,http://udpxy/rtp/...`。
//
// 线上事故形态（2026-12-12）：库里 1029 条的 streams.url 被存成整行
// `CCTV1,http://120.234.187.66:10086/rtp/239.10.0.114:1025`，
// 电视台标下所有线路都是这个形态，点开就解析失败。
const realTxtHead = `央视频道,#genre#
CCTV1,http://120.234.187.66:10086/rtp/239.10.0.114:1025
CCTV1,http://120.234.187.66:10086/rtp/239.10.0.202:1025
CCTV2,http://120.234.187.66:10086/rtp/239.10.0.186:1025
卫视,#genre#
湖南卫视,http://gzgxzm.dpdns.org:10086/rtp/239.253.64.3:5140
`

// 分组行绝不能变成频道，频道行的 url 绝不能带 `名称,` 前缀。
func TestParseTXTRealSourceNeverEmitsWholeLine(t *testing.T) {
	items := ParseTXT(realTxtHead)
	if len(items) != 4 {
		t.Fatalf("应解析出 4 条频道，实际 %d: %+v", len(items), items)
	}
	for _, it := range items {
		if strings.Contains(it.Name, "#genre#") {
			t.Errorf("分组行被当成了频道: %q", it.Name)
		}
		if strings.Contains(it.URL, "#genre#") {
			t.Errorf("分组行被当成了地址: %q", it.URL)
		}
		if !strings.HasPrefix(it.URL, "http://") {
			t.Errorf("地址必须以协议头开头，实际 %q（名称 %q）", it.URL, it.Name)
		}
		if strings.Contains(it.Name, ",") {
			t.Errorf("名称里不该残留逗号: %q", it.Name)
		}
		if it.Name == it.URL {
			t.Errorf("名字等于地址，整行没被拆开: %q", it.Name)
		}
		if it.Name == "" || it.Group == "" {
			t.Errorf("名称/分组不能为空: %+v", it)
		}
	}
	if items[0].Group != "央视频道" || items[3].Group != "卫视" {
		t.Errorf("分组归属错误: %q / %q", items[0].Group, items[3].Group)
	}
	if items[0].URL != "http://120.234.187.66:10086/rtp/239.10.0.114:1025" {
		t.Errorf("地址被改动: %q", items[0].URL)
	}
}

// 名称里带逗号时，必须从右往左找协议头，不能按第一个逗号切。
func TestParseTXTNameWithComma(t *testing.T) {
	items := ParseTXT("央视频道,#genre#\nCCTV1,高清,http://h/1.m3u8\n")
	if len(items) != 1 {
		t.Fatalf("应得 1 条，实际 %d", len(items))
	}
	if items[0].Name != "CCTV1,高清" {
		t.Errorf("名称应保留逗号，实际 %q", items[0].Name)
	}
	if items[0].URL != "http://h/1.m3u8" {
		t.Errorf("地址错误: %q", items[0].URL)
	}
}

// 只有名称、没有地址的行要丢掉，不能生成空地址频道。
func TestParseTXTSkipsNameOnlyLines(t *testing.T) {
	items := ParseTXT("央视频道,#genre#\nCCTV1\nCCTV2,\n")
	if len(items) != 0 {
		t.Fatalf("无地址的行应被跳过，实际 %+v", items)
	}
}

// 源里常有一行 `更新时间,https://…/time.mp4`，名字是时间戳。
// 它不是一个台，导进来只会在频道列表里多一行垃圾。
func TestParseTXTSkipsTimestampRows(t *testing.T) {
	raw := "央视频道,#genre#\n" +
		"CCTV1,http://h/1.m3u8\n" +
		"更新时间,#genre#\n" +
		"2026-10-10 08:04:02,https://taoitv.com/time.mp4\n"
	items := ParseTXT(raw)
	if len(items) != 1 {
		t.Fatalf("时间戳行应被跳过，实际 %d 条: %+v", len(items), items)
	}
	if items[0].Name != "CCTV1" {
		t.Errorf("应只留下 CCTV1，实际 %q", items[0].Name)
	}
}

// 名字本身长得像日期但不是纯时间戳时，不能误杀（比如带「重播」后缀）。
func TestParseTXTKeepsDateLikeChannelNames(t *testing.T) {
	items := ParseTXT("央视频道,#genre#\n2026-10-10 重播,http://h/2.m3u8\n")
	if len(items) != 1 {
		t.Fatalf("带后缀的名字不该被当成时间戳，实际 %d 条", len(items))
	}
}
