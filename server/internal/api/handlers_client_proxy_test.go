package api

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/litv/litv/server/internal/safedial"
	"github.com/litv/litv/server/internal/store"
)

// proxyURLFor 按 play 的规则拼一个 /px/ 地址，测试用它模拟服务端签发的入口。
func proxyURLFor(a *API, target string, exp int64, dk string) string {
	enc := base64.RawURLEncoding.EncodeToString([]byte(target))
	q := url.Values{}
	q.Set("exp", strconv.FormatInt(exp, 10))
	q.Set("dk", dk)
	q.Set("sig", a.signer.SignSegment(0, target, exp, dk))
	return "/px/" + enc + "?" + q.Encode()
}

// TestProxyStreamForwardsWithConfiguredUA 验证 /px/ 真的能取到上游，
// 并且用的是配置里的全局 UA——源站通常按 UA 放行，UA 不对就会拿到 302 测试片。
func TestProxyStreamForwardsWithConfiguredUA(t *testing.T) {
	a, _ := newTestAPI(t)

	var gotUA string
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotUA = r.Header.Get("User-Agent")
		w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
		_, _ = w.Write([]byte("#EXTM3U\n#EXT-X-VERSION:3\n"))
	}))
	defer up.Close()

	target := up.URL + "/mcp/cctv1.m3u8?token=abc"
	exp := time.Now().Add(time.Hour).Unix()
	rec := doRaw(a, httptest.NewRequest(http.MethodGet,
		proxyURLFor(a, target, exp, "proxy-test-device"), nil))

	if rec.Code != http.StatusOK {
		t.Fatalf("反代应返回 200，实际 %d: %s", rec.Code, rec.Body.String())
	}
	if got := rec.Body.String(); got != "#EXTM3U\n#EXT-X-VERSION:3\n" {
		t.Fatalf("响应体不符: %q", got)
	}
	wantUA := a.conf().Stream.UserAgent
	if wantUA == "" {
		wantUA = "qqlive"
	}
	if gotUA != wantUA {
		t.Fatalf("上游收到的 UA 是 %q，期望 %q", gotUA, wantUA)
	}
}

// TestProxyStreamAcceptsM3u8Suffix 锁定「反代地址带 .m3u8 后缀」这个契约。
//
// 2026-12-12 真机事故：play 只签发 /px/<base64>，没有扩展名，客户端播放器
// 按 URL 后缀选媒体源，把 m3u8 文本当渐进流解析，报
// PARSING_CONTAINER_UNSUPPORTED，表现为「有数据但永远不出画面」。
// 后缀只是线索：目标地址仍然只由 enc 决定，剥掉后缀再解码。
func TestProxyStreamAcceptsM3u8Suffix(t *testing.T) {
	a, _ := newTestAPI(t)

	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
		_, _ = w.Write([]byte("#EXTM3U\n"))
	}))
	defer up.Close()

	target := up.URL + "/mcp/cctv1.m3u8"
	exp := time.Now().Add(time.Hour).Unix()
	u := proxyURLFor(a, target, exp, "proxy-test-device")
	u = strings.Replace(u, "?", ".m3u8?", 1)

	rec := doRaw(a, httptest.NewRequest(http.MethodGet, u, nil))
	if rec.Code != http.StatusOK {
		t.Fatalf("带 .m3u8 后缀应返回 200，实际 %d: %s", rec.Code, rec.Body.String())
	}
	if got := rec.Body.String(); got != "#EXTM3U\n" {
		t.Fatalf("响应体不符: %q", got)
	}
}

// TestProxyStreamRejectsTamperedSignature 保证 /px/ 不是开放代理：
// 改签名、改目标、改到期任一都必须 403。
func TestProxyStreamRejectsTamperedSignature(t *testing.T) {
	a, _ := newTestAPI(t)
	target := "http://example.invalid/x.m3u8"
	exp := time.Now().Add(time.Hour).Unix()

	good := proxyURLFor(a, target, exp, "d")
	// 篡改：换目标但沿用旧签名
	other := base64.RawURLEncoding.EncodeToString([]byte("http://evil.invalid/y.m3u8"))
	u, _ := url.Parse(good)
	u.Path = "/px/" + other

	rec := doRaw(a, httptest.NewRequest(http.MethodGet, u.RequestURI(), nil))
	if rec.Code != http.StatusForbidden {
		t.Fatalf("篡改目标应 403，实际 %d: %s", rec.Code, rec.Body.String())
	}

	// 篡改：签名乱填
	q := u.Query()
	q.Set("sig", "deadbeef")
	u.RawQuery = q.Encode()
	rec = doRaw(a, httptest.NewRequest(http.MethodGet, u.RequestURI(), nil))
	if rec.Code != http.StatusForbidden {
		t.Fatalf("伪造签名应 403，实际 %d: %s", rec.Code, rec.Body.String())
	}
}

// TestProxyStreamRejectsLoopbackInProductionPolicy 验证生产策略下回环地址被拒。
//
// 测试环境会注入 AllowLoopback（httptest 都在 127.0.0.1），
// 这里显式换回 DefaultPolicy，确认防线本身还在。
func TestProxyStreamRejectsLoopbackInProductionPolicy(t *testing.T) {
	a, _ := newTestAPI(t)
	a.dialPolicy = safedial.DefaultPolicy()

	target := "http://127.0.0.1:1/secret"
	exp := time.Now().Add(time.Hour).Unix()
	rec := doRaw(a, httptest.NewRequest(http.MethodGet,
		proxyURLFor(a, target, exp, "d"), nil))

	if rec.Code != http.StatusForbidden {
		t.Fatalf("回环目标应 403，实际 %d: %s", rec.Code, rec.Body.String())
	}
}

// TestPlayDirectUsesProxyWhenSourceEnabled 是本功能的入口断言：
// 源上开了反代，direct 播放返回的地址必须是 /px/，不是上游原始地址。
func TestPlayDirectUsesProxyWhenSourceEnabled(t *testing.T) {
	a, _ := newTestAPI(t)
	ctx := context.Background()

	// 打开直连开关（默认可能关闭）
	next := *a.conf()
	next.Stream.DirectEnabled = true
	a.cfgPtr.Store(&next)

	srcID, err := a.st.CreateSource(ctx, store.Source{
		Name: "反代源", Type: "m3u", URL: "http://up.example/list.m3u",
		Enabled: true, ProxyEnabled: true,
	})
	if err != nil {
		t.Fatalf("建源失败: %v", err)
	}
	chID, err := a.st.CreateChannel(ctx, store.Channel{
		Number: 1, Name: "反代台", Enabled: true, SourceID: srcID,
	})
	if err != nil {
		t.Fatalf("建频道失败: %v", err)
	}
	upstream := "https://mursor.example/mcp/cctv1.m3u8?sign=abc"
	if _, err := a.st.AddStream(ctx, chID, upstream, "hd", 1); err != nil {
		t.Fatalf("加线路失败: %v", err)
	}

	dev := boundDeviceToken(t, a, "proxy-play-device")
	rec := deviceGET(t, a, fmt.Sprintf("/api/v1/tv/play/%d?direct=1", chID), dev)
	if rec.Code != http.StatusOK {
		t.Fatalf("play 失败：%d %s", rec.Code, rec.Body.String())
	}

	got := playURLString(t, rec.Body.Bytes())
	pu, err := url.Parse(got)
	if err != nil {
		t.Fatalf("解析播放地址失败: %v", err)
	}
	if !strings.Contains(pu.Path, "/px/") {
		t.Fatalf("源开了反代，direct 地址应以 /px/ 开头，实际 %q", got)
	}
	// 必须以 .m3u8 结尾：播放器按 URL 后缀选 MediaSource，
	// 没有后缀会把清单当渐进流解析（PARSING_CONTAINER_UNSUPPORTED）。
	if !strings.HasSuffix(pu.Path, ".m3u8") {
		t.Fatalf("反代地址应以 .m3u8 结尾，实际 %q", got)
	}
	// 反代地址必须带签名参数，否则 /px/ 会 403
	for _, k := range []string{"exp", "dk", "sig"} {
		if pu.Query().Get(k) == "" {
			t.Fatalf("反代地址缺少参数 %s: %q", k, got)
		}
	}

	// 对照组：源不开反代时应回到上游原始地址
	if err := a.st.UpdateSource(ctx, store.Source{
		ID: srcID, Name: "反代源", Type: "m3u", URL: "http://up.example/list.m3u",
		Enabled: true, ProxyEnabled: false,
	}); err != nil {
		t.Fatalf("关反代失败: %v", err)
	}
	rec = deviceGET(t, a, fmt.Sprintf("/api/v1/tv/play/%d?direct=1", chID), dev)
	got = playURLString(t, rec.Body.Bytes())
	if got != upstream {
		t.Fatalf("关掉反代后应直连上游，实际 %q", got)
	}
}

// TestListSourcesExposesProxyEnabled 锁定管理台开关的契约：
// GET /sources 必须把 proxy_enabled 带出来，否则前端开关永远显示「关」，
// 用户改完保存也看不到生效。
func TestListSourcesExposesProxyEnabled(t *testing.T) {
	a, _ := newTestAPI(t)
	ctx := context.Background()
	if _, err := a.st.CreateSource(ctx, store.Source{
		Name: "反代源", Type: "m3u", URL: "https://example.invalid/a.m3u",
		Enabled: true, ProxyEnabled: true,
	}); err != nil {
		t.Fatalf("建源失败: %v", err)
	}

	rec := adminRequest(t, a, http.MethodGet, "/api/v1/sources", nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("列源失败：%d %s", rec.Code, rec.Body.String())
	}
	var out struct {
		Data []map[string]any `json:"data"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &out); err != nil {
		t.Fatalf("解析失败: %v body=%s", err, rec.Body.String())
	}
	if len(out.Data) != 1 {
		t.Fatalf("期望 1 条源，实际 %d", len(out.Data))
	}
	if v, ok := out.Data[0]["proxy_enabled"].(bool); !ok || !v {
		t.Fatalf("proxy_enabled 未透出或为 false: %v", out.Data[0])
	}
}
