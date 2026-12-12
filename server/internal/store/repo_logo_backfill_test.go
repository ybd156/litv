package store

import (
	"context"
	"testing"
)

// TestNormalizeChannelKey 锁住「哪些名字算同一个台」的边界。
//
// 这个函数一旦放宽就会张冠李戴（CCTV5 拿到 CCTV5+ 的台标），
// 一旦收紧就补不上（CCTV1 与 CCTV1综合 明明是一个台）。
func TestNormalizeChannelKey(t *testing.T) {
	cases := []struct{ in, want string }{
		{"CCTV1", "cctv1"},
		{"CCTV1综合", "cctv1"},
		{"CCTV-1", "cctv1"},
		{"CCTV1 高清", "cctv1"},
		{"cctv13新闻", "cctv13"},
		{"CCTV10科教", "cctv10"},
		{"CCTV5", "cctv5"},
		{"CCTV5+", "cctv5+"},
		{"CCTV5+体育赛事", "cctv5+"},
		{"湖南卫视", "湖南卫视"},
		{"湖南卫视高清", "湖南卫视"},
		{"湖南卫视 HD", "湖南卫视"},
		{"", ""},
		{"   ", ""},
	}
	for _, c := range cases {
		if got := NormalizeChannelKey(c.in); got != c.want {
			t.Errorf("NormalizeChannelKey(%q) = %q，期望 %q", c.in, got, c.want)
		}
	}
}

// TestImportBackfillsLogosFromOtherSource 是本次需求的正面用例：
// TXT 源没有台标字段，导入后应自动从 m3u 源的同名台继承过来。
func TestImportBackfillsLogosFromOtherSource(t *testing.T) {
	st := openImportStore(t)
	ctx := context.Background()

	m3u := seedSource(t, st, "m3u-source")
	txt := seedSource(t, st, "txt-source")

	if _, err := st.ImportChannels(ctx, m3u, []Channel{
		item("CCTV1综合", "央视", "cctv1.epg", "https://cdn.example/cctv1.png", "http://origin.example/a/1.ts"),
		item("CCTV5体育", "央视", "cctv5.epg", "https://cdn.example/cctv5.png", "http://origin.example/a/5.ts"),
		item("CCTV5+体育赛事", "央视", "cctv5plus.epg", "https://cdn.example/cctv5plus.png", "http://origin.example/a/5p.ts"),
	}, ImportOptions{Align: true}); err != nil {
		t.Fatalf("导入 m3u 源失败: %v", err)
	}

	// TXT 源：格式里没有台标，Logo 全是空串
	if _, err := st.ImportChannels(ctx, txt, []Channel{
		item("CCTV1", "央视", "", "", "http://239.10.0.114:1025/rtp"),
		item("CCTV5", "央视", "", "", "http://239.10.0.115:1025/rtp"),
		item("CCTV5+", "央视", "", "", "http://239.10.0.116:1025/rtp"),
		item("某个没对应的台", "地方", "", "", "http://239.10.0.117:1025/rtp"),
	}, ImportOptions{Align: true}); err != nil {
		t.Fatalf("导入 txt 源失败: %v", err)
	}

	want := map[string]string{
		"CCTV1":  "https://cdn.example/cctv1.png",
		"CCTV5":  "https://cdn.example/cctv5.png",
		"CCTV5+": "https://cdn.example/cctv5plus.png",
	}
	for name, logo := range want {
		c := chanByName(t, st, txt, name)
		if c.Logo != logo {
			t.Errorf("%s 的台标应继承为 %q，实际 %q", name, logo, c.Logo)
		}
	}

	if c := chanByName(t, st, txt, "某个没对应的台"); c.Logo != "" {
		t.Errorf("没有对应台的频道不该被填上台标，实际 %q", c.Logo)
	}
}

// TestBackfillLogosNeverOverwrites 锁住「已有台标不被冲掉」。
//
// 用户手动上传或缓存过的台标优先级最高：一次自动补全把它换掉，
// 等于把用户的劳动抹了，而且不会有任何提示。
func TestBackfillLogosNeverOverwrites(t *testing.T) {
	st := openImportStore(t)
	ctx := context.Background()

	a := seedSource(t, st, "src-a")
	b := seedSource(t, st, "src-b")

	if _, err := st.ImportChannels(ctx, a, []Channel{
		item("CCTV1综合", "央视", "cctv1.epg", "https://cdn.example/cctv1.png", "http://origin.example/a/1.ts"),
	}, ImportOptions{Align: true}); err != nil {
		t.Fatalf("导入源 a 失败: %v", err)
	}
	if _, err := st.ImportChannels(ctx, b, []Channel{
		item("CCTV1", "央视", "", "https://mine.example/mine.png", "http://origin.example/b/1.ts"),
	}, ImportOptions{Align: true}); err != nil {
		t.Fatalf("导入源 b 失败: %v", err)
	}

	if c := chanByName(t, st, b, "CCTV1"); c.Logo != "https://mine.example/mine.png" {
		t.Errorf("已有台标被覆盖成 %q", c.Logo)
	}

	// 再手动跑一次全库回填，同样不该动它
	if _, err := st.BackfillLogos(ctx, 0); err != nil {
		t.Fatalf("全库回填失败: %v", err)
	}
	if c := chanByName(t, st, b, "CCTV1"); c.Logo != "https://mine.example/mine.png" {
		t.Errorf("全库回填覆盖了已有台标：%q", c.Logo)
	}
}

// TestBackfillLogosPrefersLocal 锁住「本地化优先」：同名的两个台，
// 一个台标已缓存到 /logo/，另一个还是外链，应该选本地那个——
// 外链会受源站防盗链、域名变更影响，本地文件不会。
func TestBackfillLogosPrefersLocal(t *testing.T) {
	st := openImportStore(t)
	ctx := context.Background()

	a := seedSource(t, st, "src-a")
	b := seedSource(t, st, "src-b")
	c := seedSource(t, st, "src-c")

	if _, err := st.ImportChannels(ctx, a, []Channel{
		item("CCTV1综合", "央视", "cctv1.a", "https://cdn.example/cctv1.png", "http://origin.example/a/1.ts"),
	}, ImportOptions{Align: true}); err != nil {
		t.Fatalf("导入源 a 失败: %v", err)
	}
	if _, err := st.ImportChannels(ctx, b, []Channel{
		item("CCTV1高清", "央视", "cctv1.b", "/logo/42", "http://origin.example/b/1.ts"),
	}, ImportOptions{Align: true}); err != nil {
		t.Fatalf("导入源 b 失败: %v", err)
	}
	if _, err := st.ImportChannels(ctx, c, []Channel{
		item("CCTV1", "央视", "", "", "http://origin.example/c/1.ts"),
	}, ImportOptions{Align: true}); err != nil {
		t.Fatalf("导入源 c 失败: %v", err)
	}

	if got := chanByName(t, st, c, "CCTV1").Logo; got != "/logo/42" {
		t.Errorf("应优先复用已本地化的台标 /logo/42，实际 %q", got)
	}
}

// TestSetChannelLogoIfEmptySkipsExisting 锁住「单条写入也不覆盖」。
//
// 为什么单独测它：库补全走的是「先查空台标、再并发写回」，
// 查询与写入之间可能被另一个协程/另一次请求填过（TOCTOU）。
// 真正兜住这种情况的是这条 SQL 的 `AND TRIM(logo)=”`，
// 而它在端到端用例里测不到——查询层已经先把非空的过滤掉了。
func TestSetChannelLogoIfEmptySkipsExisting(t *testing.T) {
	st := openImportStore(t)
	ctx := context.Background()
	src := seedSource(t, st, "src")

	// 一条已有台标、一条空台标
	if _, err := st.ImportChannels(ctx, src, []Channel{
		item("已有", "测试", "", "https://old.example/a.png", "http://origin.example/1.ts"),
		item("空的", "测试", "", "", "http://origin.example/2.ts"),
	}, ImportOptions{Align: true}); err != nil {
		t.Fatalf("导入失败: %v", err)
	}

	hasID := chanByName(t, st, src, "已有").ID
	emptyID := chanByName(t, st, src, "空的").ID

	if ok, err := st.SetChannelLogoIfEmpty(ctx, hasID, "https://new.example/b.png"); err != nil {
		t.Fatal(err)
	} else if ok {
		t.Error("已有台标的频道不该被写入，返回了 true")
	}
	if got := chanByName(t, st, src, "已有").Logo; got != "https://old.example/a.png" {
		t.Errorf("已有台标被改成 %q", got)
	}

	if ok, err := st.SetChannelLogoIfEmpty(ctx, emptyID, "https://new.example/b.png"); err != nil {
		t.Fatal(err)
	} else if !ok {
		t.Error("空台标的频道应该被写入，返回了 false")
	}
	if got := chanByName(t, st, src, "空的").Logo; got != "https://new.example/b.png" {
		t.Errorf("空台标没写上，实际 %q", got)
	}
}
