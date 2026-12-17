package stream

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/litv/litv/server/internal/fetch"
)

// TestUpstreamReadSanitizesHeaders 证明 stream 出站请求（不走 fetch 的直连路径）
// 也统一清洗线路请求头：身份头/逐跳头/CRLF 注入都不能带到上游（审计 #9）。
func TestUpstreamReadSanitizesHeaders(t *testing.T) {
	fetch.SetAllowLoopback(true)
	t.Cleanup(func() { fetch.SetAllowLoopback(false) })

	got := make(chan http.Header, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case got <- r.Header.Clone():
		default:
		}
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(make([]byte, 188*4))
		if f, ok := w.(http.Flusher); ok {
			f.Flush()
		}
		<-r.Context().Done()
	}))
	defer srv.Close()

	h := NewHub(testOptions())
	defer h.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	sub, err := h.Subscribe(ctx, 1, srv.URL, map[string]string{
		"Authorization": "Bearer leaked-secret",
		"Cookie":        "session=leaked",
		"X-Trim-User":   "admin",
		"X-Litv-Debug":  "1",
		"X-Inject":      "ok\r\nEvil: injected",
		"Referer":       "http://source.example/",
		"User-Agent":    "CustomUA/1.0",
	})
	if err != nil {
		t.Fatalf("订阅失败: %v", err)
	}

	var hdr http.Header
	select {
	case hdr = <-got:
	case <-time.After(3 * time.Second):
		t.Fatal("上游未收到请求")
	}
	for _, k := range []string{"Authorization", "Cookie", "X-Trim-User", "X-Litv-Debug", "X-Inject", "Evil"} {
		if v := hdr.Get(k); v != "" {
			t.Errorf("敏感/注入头 %s 泄露到上游: %q", k, v)
		}
	}
	if hdr.Get("Referer") != "http://source.example/" {
		t.Errorf("合法的 Referer 被误删: %q", hdr.Get("Referer"))
	}
	if hdr.Get("User-Agent") != "CustomUA/1.0" {
		t.Errorf("线路自定义 UA 未生效: %q", hdr.Get("User-Agent"))
	}

	// 至少能读到一块数据，确认这条链路本身是通的
	select {
	case <-sub.C:
	case <-time.After(3 * time.Second):
		t.Fatal("订阅者未收到数据")
	}
}

// TestHubStatsRedactsUpstreamURL 证明 /api/v1/system/streams 的 url 字段
// 不含 userinfo / query / fragment（审计 #9）。
func TestHubStatsRedactsUpstreamURL(t *testing.T) {
	h := NewHub(testOptions())
	defer h.Close()

	u := makeTestUpstream(h.opts, 7, "http://user:pass@up.example:8080/live.ts?token=secret#frag")
	u.tee = make(chan []byte, 4)
	u.teeDone = make(chan struct{})
	upsPutLocked(h, u)

	stats := h.Stats()
	if len(stats) != 1 {
		t.Fatalf("期望 1 条上游统计，实际 %d", len(stats))
	}
	got, _ := stats[0]["url"].(string)
	if got != "http://up.example:8080/live.ts" {
		t.Fatalf("统计 URL 未正确脱敏: %q", got)
	}
}

// TestStopTeeBeforeStartDoesNotLeakBudget 回归 tee 预算释放竞态（审计 #6）：
// stopTee 先于 startTee 执行（上游读循环尚未跑起来的窗口）时，
// 之后 startTee 必须拒绝启动，且预算名额不泄漏。
func TestStopTeeBeforeStartDoesNotLeakBudget(t *testing.T) {
	b := newTeeBudget(1)
	opts := testOptions()
	opts.tee = b
	opts.OnData = func(int64, []byte) {}
	u := makeTestUpstream(opts, 1, "http://127.0.0.1:1/")
	u.tee = make(chan []byte, 4)
	u.teeDone = make(chan struct{})

	u.stopTee()
	if u.startTee() {
		t.Fatal("已 stop 的上游仍能启动 tee 协程")
	}
	if got := len(b.slots); got != 0 {
		t.Fatalf("tee 预算泄漏: used=%d", got)
	}
	// 预算应仍可被其它频道使用
	if !b.acquire() {
		t.Fatal("预算名额已被泄漏的 tee 占用")
	}
	b.release()
}
