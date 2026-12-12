package api

import (
	"context"
	"encoding/base64"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/litv/litv/server/internal/logo"
	"github.com/litv/litv/server/internal/store"
)

// 1x1 透明 PNG：够小，但是真图（SaveBytes 会按 Content-Type / 内容嗅探认格式）。
const tinyPNGBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFAAH/q842iQAAAABJRU5ErkJggg=="

func TestIsRemoteLogo(t *testing.T) {
	cases := map[string]bool{
		"http://a/b.png":            true,
		"https://a/b.png":           true,
		"  https://a/b  ":           true,
		"/logo/12":                  false,
		"":                          false,
		"ftp://a/b.png":             false,
		"data:image/png;base64,xxx": false,
	}
	for in, want := range cases {
		if got := isRemoteLogo(in); got != want {
			t.Errorf("isRemoteLogo(%q)=%v，期望 %v", in, got, want)
		}
	}
}

// TestLogoCacheOnlyTouchesRemoteLogos 是批量缓存的核心回归。
//
// 必须同时成立的三件事：
//   - 外链台标被抓成本地文件，channels.logo 改写成 /logo/{id}；
//   - 已经本地化的（/logo/9）不重抓、不被改；
//   - 空台标不参与，也不能被写成空串（那是另一种数据损坏）。
func TestLogoCacheOnlyTouchesRemoteLogos(t *testing.T) {
	a, _ := newTestAPI(t)

	png, err := base64.StdEncoding.DecodeString(tinyPNGBase64)
	if err != nil {
		t.Fatal(err)
	}
	imgSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "image/png")
		_, _ = w.Write(png)
	}))
	defer imgSrv.Close()

	a.SetLogoStore(logo.New(filepath.Join(t.TempDir(), "logos")))
	// httptest 图床在 127.0.0.1，而台标下载默认拒绝回环（防 SSRF），测试期间显式放行
	logo.SetAllowLoopback(true)
	t.Cleanup(func() { logo.SetAllowLoopback(false) })

	ctx := context.Background()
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
	remoteID := mk("外链台标", imgSrv.URL+"/a.png")
	localID := mk("已本地", "/logo/9")
	emptyID := mk("空台标", "")

	rr := httptest.NewRecorder()
	a.startLogoCache(rr, httptest.NewRequest(http.MethodPost, "/api/v1/logos/cache", nil))
	if rr.Code != http.StatusAccepted {
		t.Fatalf("启动返回 %d，期望 202：%s", rr.Code, rr.Body.String())
	}

	deadline := time.Now().Add(10 * time.Second)
	for {
		a.logoCache.mu.Lock()
		running := a.logoCache.running
		cached, failed, skipped := a.logoCache.cached, a.logoCache.failed, a.logoCache.skipped
		lastErr := a.logoCache.lastErr
		a.logoCache.mu.Unlock()
		if !running {
			if failed != 0 {
				t.Fatalf("不该有失败，failed=%d last_err=%q", failed, lastErr)
			}
			if cached != 1 {
				t.Fatalf("cached=%d，期望 1", cached)
			}
			if skipped != 2 {
				t.Fatalf("skipped=%d，期望 2（已本地 + 空台标）", skipped)
			}
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("台标缓存 10s 内没有结束")
		}
		time.Sleep(20 * time.Millisecond)
	}

	if ch, err := a.st.GetChannel(ctx, remoteID); err != nil {
		t.Fatal(err)
	} else if !strings.HasPrefix(ch.Logo, "/logo/") {
		t.Errorf("外链台标应改写成 /logo/…，实际 %q", ch.Logo)
	}
	if ch, _ := a.st.GetChannel(ctx, localID); ch.Logo != "/logo/9" {
		t.Errorf("已本地化的台标被改了：%q", ch.Logo)
	}
	if ch, _ := a.st.GetChannel(ctx, emptyID); ch.Logo != "" {
		t.Errorf("空台标被改成：%q", ch.Logo)
	}
}

// TestStartLogoCacheRejectsWhenRunning 锁住单飞：正在跑时再点一次必须 429，
// 否则两个 worker 会同时往同一个台标目录写文件（SaveBytes 还会先 Delete）。
func TestStartLogoCacheRejectsWhenRunning(t *testing.T) {
	a, _ := newTestAPI(t)
	a.SetLogoStore(logo.New(filepath.Join(t.TempDir(), "logos")))

	a.logoCache.mu.Lock()
	a.logoCache.running = true
	a.logoCache.mu.Unlock()

	rr := httptest.NewRecorder()
	a.startLogoCache(rr, httptest.NewRequest(http.MethodPost, "/api/v1/logos/cache", nil))
	if rr.Code != http.StatusTooManyRequests {
		t.Fatalf("并发启动返回 %d，期望 429", rr.Code)
	}
}
