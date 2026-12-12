package parse

import "testing"

// 真实源形态：`分组,#genre#` + `频道名,地址`，地址是组播转单播的 rtp 路径。
const txtSample = `央视频道,#genre#
CCTV1,http://120.234.187.66:10086/rtp/239.253.64.1:5140
CCTV2,http://120.234.187.66:10086/rtp/239.253.64.2:5140
卫视,#genre#
湖南卫视,http://gzgxzm.dpdns.org:10086/rtp/239.253.64.3:5140
更新时间,#genre#
时间,https://taoiptv.com/time.mp4
`

const m3uSample = `#EXTM3U
#EXTINF:-1 tvg-id="cctv1" tvg-logo="http://l/1.png" group-title="央视",CCTV1
http://120.234.187.66:10086/rtp/239.253.64.1:5140
#EXTINF:-1 tvg-id="cctv2" group-title="央视",CCTV2
http://120.234.187.66:10086/rtp/239.253.64.2:5140
`

const tvboxSample = `{"lives":[{"group":"央视","channels":[{"name":"CCTV1","urls":["http://120.234.187.66:10086/rtp/239.253.64.1:5140"]}]}]}`

// 这是线上事故的复现：源记录里 type 被存成 m3u（表单默认值），实际内容是 TXT。
// 旧代码 ParseM3U 会把每一行变成「名字等于整行」的假频道，一条都播不了。
func TestParseDeclaredTxtMislabeledAsM3U(t *testing.T) {
	items, typ, err := ParseDeclared([]byte(txtSample), "m3u")
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if typ != "txt" {
		t.Fatalf("格式应回退为 txt，实际 %q", typ)
	}
	if len(items) != 4 {
		t.Fatalf("应解析出 4 条，实际 %d", len(items))
	}
	first := items[0]
	if first.Name != "CCTV1" {
		t.Errorf("频道名应为 CCTV1，实际 %q", first.Name)
	}
	if first.Group != "央视频道" {
		t.Errorf("分组应为 央视频道，实际 %q", first.Group)
	}
	if first.URL != "http://120.234.187.66:10086/rtp/239.253.64.1:5140" {
		t.Errorf("地址错误: %q", first.URL)
	}
	if items[2].Group != "卫视" {
		t.Errorf("切组失效，湖南卫视分组为 %q", items[2].Group)
	}
	for _, it := range items {
		if it.Name == it.URL {
			t.Errorf("仍然产出「名字等于地址」的退化条目: %q", it.Name)
		}
	}
}

func TestParseDeclaredHonorsCorrectTxt(t *testing.T) {
	items, typ, err := ParseDeclared([]byte(txtSample), "txt")
	if err != nil || typ != "txt" || len(items) != 4 {
		t.Fatalf("typ=%q len=%d err=%v", typ, len(items), err)
	}
}

func TestParseDeclaredAuto(t *testing.T) {
	for _, declared := range []string{"", "auto"} {
		items, typ, err := ParseDeclared([]byte(txtSample), declared)
		if err != nil || typ != "txt" || len(items) != 4 {
			t.Fatalf("declared=%q typ=%q len=%d err=%v", declared, typ, len(items), err)
		}
	}
}

// 反向也要救：声明成 txt、内容是 M3U。旧代码 ParseTXT 会返回 0 条。
func TestParseDeclaredM3UMislabeledAsTxt(t *testing.T) {
	items, typ, err := ParseDeclared([]byte(m3uSample), "txt")
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if typ != "m3u" {
		t.Fatalf("格式应回退为 m3u，实际 %q", typ)
	}
	if len(items) != 2 || items[0].TvgID != "cctv1" || items[0].Group != "央视" {
		t.Fatalf("M3U 解析结果不对: %+v", items)
	}
}

func TestParseDeclaredKeepsCorrectM3U(t *testing.T) {
	items, typ, err := ParseDeclared([]byte(m3uSample), "m3u")
	if err != nil || typ != "m3u" || len(items) != 2 {
		t.Fatalf("typ=%q len=%d err=%v", typ, len(items), err)
	}
}

// 「一串裸地址」是合法源：名字就是地址，不能被当成退化结果换掉。
func TestParseDeclaredBareURLListStaysM3U(t *testing.T) {
	body := "http://120.234.187.66:10086/rtp/239.253.64.1:5140\nhttp://120.234.187.66:10086/rtp/239.253.64.2:5140\n"
	items, typ, err := ParseDeclared([]byte(body), "m3u")
	if err != nil || typ != "m3u" || len(items) != 2 {
		t.Fatalf("typ=%q len=%d err=%v", typ, len(items), err)
	}
	if items[0].Name != items[0].URL {
		t.Errorf("裸地址源应保留「地址当名字」，实际 name=%q url=%q", items[0].Name, items[0].URL)
	}
}

func TestParseDeclaredRecoversTVBox(t *testing.T) {
	items, typ, err := ParseDeclared([]byte(tvboxSample), "m3u")
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if typ != "tvbox" {
		t.Fatalf("格式应为 tvbox，实际 %q", typ)
	}
	if len(items) != 1 || items[0].Name != "CCTV1" {
		t.Fatalf("TVBox 解析结果不对: %+v", items)
	}
}

func TestDegenerate(t *testing.T) {
	if degenerate(nil) {
		t.Error("空结果不算退化")
	}
	if degenerate([]Item{{Name: "CCTV1", URL: "http://a"}}) {
		t.Error("名字与地址不同的单条不算退化")
	}
	if !degenerate([]Item{{Name: "x", URL: "x"}, {Name: "y", URL: "y"}}) {
		t.Error("过半条目名字等于地址应判为退化")
	}
}
