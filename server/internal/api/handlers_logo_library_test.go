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

	old := logoLibraryBase
	logoLibraryBase = srv.URL + "/%s.png"
	t.Cleanup(func() { logoLibraryBase = old })

	ctx := context.Background()
	if got := a.probeLibraryLogo(ctx, "ok"); !strings.HasSuffix(got, "/ok.png") {
		t.Errorf("image/png 应该命中，实际 %q", got)
	}
	if got := a.probeLibraryLogo(ctx, "html"); got != "" {
		t.Errorf("text/html 不该命中，实际 %q", got)
	}
	if got := a.probeLibraryLogo(ctx, "missing"); got != "" {
		t.Errorf("404 不该命中，实际 %q", got)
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

	old := logoLibraryBase
	logoLibraryBase = srv.URL + "/%s.png"
	t.Cleanup(func() { logoLibraryBase = old })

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
