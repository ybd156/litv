package api

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"github.com/litv/litv/server/internal/store"
)

// TestProbeLibraryLogoAcceptsImageOnly 锁住「只认 200 + image/*」。
//
// jsdelivr 找不到文件时返回 404 且 Content-Type 是 text/plain。
// 如果只判"请求成功"，就会把那个文本地址写进 channels.logo，
// 电视上表现为裂图——比没有台标更难看，也更难查。
func TestProbeLibraryLogoAcceptsImageOnly(t *testing.T) {
	a, _ := newTestAPI(t)

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasSuffix(r.URL.Path, "/ok.png"):
			w.Header().Set("Content-Type", "image/png")
			w.WriteHeader(http.StatusOK)
		case strings.HasSuffix(r.URL.Path, "/html.png"):
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			w.WriteHeader(http.StatusOK)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	ctx := context.Background()
	id, err := a.st.CreateLogoSource(ctx, store.LogoSource{
		Name: "测试库", URLTemplate: srv.URL + "/%s.png", Enabled: true, Priority: 1,
	})
	if err != nil {
		t.Fatal(err)
	}
	srcs, err := a.st.LogoSourcesEnabled(ctx)
	if err != nil || len(srcs) != 1 {
		t.Fatalf("应有 1 个启用的台标源，实际 %d（err=%v）", len(srcs), err)
	}

	if got := a.probeLibraryLogo(ctx, srcs, "ok"); !strings.HasSuffix(got, "/ok.png") {
		t.Errorf("image/png 应该命中，实际 %q", got)
	}
	if got := a.probeLibraryLogo(ctx, srcs, "html"); got != "" {
		t.Errorf("text/html 不该命中，实际 %q", got)
	}
	if got := a.probeLibraryLogo(ctx, srcs, "missing"); got != "" {
		t.Errorf("404 不该命中，实际 %q", got)
	}

	// 命中过的库要记一笔，界面靠它判断这个库有没有用
	got, err := a.st.GetLogoSource(ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	if got.HitCount != 1 {
		t.Errorf("hit_count=%d，期望 1", got.HitCount)
	}
}

// TestBackfillFromLibraryFillsEmptyOnly 是库补全的核心回归：
// 只填空台标，库里没有的不编地址，已有台标绝不覆盖。
func TestBackfillFromLibraryFillsEmptyOnly(t *testing.T) {
	a, _ := newTestAPI(t)
	ctx := context.Background()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// 库里只有「湖南卫视」这一张
		if strings.Contains(r.URL.Path, "湖南卫视") {
			w.Header().Set("Content-Type", "image/png")
			w.WriteHeader(http.StatusOK)
			return
		}
		w.WriteHeader(http.StatusNotFound)
	}))
	defer srv.Close()

	if _, err := a.st.CreateLogoSource(ctx, store.LogoSource{
		Name: "测试库", URLTemplate: srv.URL + "/%s.png", Enabled: true, Priority: 1,
	}); err != nil {
		t.Fatal(err)
	}

	mk := func(name, logoURL string) int64 {
		t.Helper()
		id, err := a.st.CreateChannel(ctx, store.Channel{
			Name: name, Group: "测试", Logo: logoURL, Enabled: true,
		})
		if err != nil {
			t.Fatalf("建频道 %s 失败: %v", name, err)
		}
		return id
	}
	emptyID := mk("湖南卫视", "")
	missID := mk("库里没有的台", "")
	hasID := mk("已有台标", "https://cdn.example/x.png")

	if n := a.backfillFromLibrary(ctx, 0); n != 1 {
		t.Fatalf("应补上 1 个，实际 %d", n)
	}

	want := srv.URL + "/" + url.PathEscape("湖南卫视") + ".png"
	if ch, err := a.st.GetChannel(ctx, emptyID); err != nil {
		t.Fatal(err)
	} else if ch.Logo != want {
		t.Errorf("空台标应被库补成 %q，实际 %q", want, ch.Logo)
	}
	if ch, _ := a.st.GetChannel(ctx, missID); ch.Logo != "" {
		t.Errorf("库里没有的台不该被填，实际 %q", ch.Logo)
	}
	if ch, _ := a.st.GetChannel(ctx, hasID); ch.Logo != "https://cdn.example/x.png" {
		t.Errorf("已有台标被覆盖成 %q", ch.Logo)
	}
}

// 多个台标源按优先级试：第一个库里没有、第二个库里有，要能命中第二个。
//
// 这是「台标源可配多个」的核心行为——单一来源总会有覆盖不到的名字。
func TestProbeLibraryLogoFallsThroughToNextLibrary(t *testing.T) {
	a, _ := newTestAPI(t)

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.URL.Path, "/two/") {
			w.Header().Set("Content-Type", "image/png")
			w.WriteHeader(http.StatusOK)
			return
		}
		w.WriteHeader(http.StatusNotFound)
	}))
	defer srv.Close()

	ctx := context.Background()
	if _, err := a.st.CreateLogoSource(ctx, store.LogoSource{
		Name: "备用库", URLTemplate: srv.URL + "/one/%s.png", Enabled: true, Priority: 1,
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := a.st.CreateLogoSource(ctx, store.LogoSource{
		Name: "主库", URLTemplate: srv.URL + "/two/%s.png", Enabled: true, Priority: 9,
	}); err != nil {
		t.Fatal(err)
	}
	srcs, _ := a.st.LogoSourcesEnabled(ctx)

	got := a.probeLibraryLogo(ctx, srcs, "CCTV1")
	want := srv.URL + "/two/" + url.PathEscape("CCTV1") + ".png"
	if got != want {
		t.Errorf("应按优先级命中主库 %q，实际 %q", want, got)
	}
}

// TestSeedLogoSourcesOnlyWhenEmpty 锁住种子的两个边界：
// 空表时写入内置库；已有数据时一个字都不动（用户删光了不该被复活）。
func TestSeedLogoSourcesOnlyWhenEmpty(t *testing.T) {
	a, _ := newTestAPI(t)
	ctx := context.Background()

	old := a.conf().Logo.LibraryURLs
	a.conf().Logo.LibraryURLs = nil // 走内置
	t.Cleanup(func() { a.conf().Logo.LibraryURLs = old })

	a.SeedLogoSources(ctx)
	items, err := a.st.ListLogoSources(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if len(items) != len(defaultLogoLibraryURLs) {
		t.Fatalf("应种入 %d 条，实际 %d", len(defaultLogoLibraryURLs), len(items))
	}
	if !strings.Contains(items[0].URLTemplate, "CCSH/IPTV") {
		t.Errorf("首条应是 CCSH 库，实际 %q", items[0].URLTemplate)
	}
	if items[0].Priority <= items[len(items)-1].Priority {
		t.Error("种子优先级应递减")
	}

	// 再跑一次：不该翻倍
	a.SeedLogoSources(ctx)
	items2, _ := a.st.ListLogoSources(ctx)
	if len(items2) != len(items) {
		t.Fatalf("重复 Seed 不该新增，实际 %d -> %d", len(items), len(items2))
	}
}
