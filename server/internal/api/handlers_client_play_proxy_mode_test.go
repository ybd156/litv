package api

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"testing"

	"github.com/litv/litv/server/internal/store"
)

// decodePlay 把 play 的响应体解成 map，测试要同时看 mode / url / proxy 三个键。
func decodePlay(t *testing.T, body []byte) map[string]any {
	t.Helper()
	var env struct {
		Code int            `json:"code"`
		Data map[string]any `json:"data"`
	}
	if err := json.Unmarshal(body, &env); err != nil {
		t.Fatalf("解析 play 响应失败: %v (%s)", err, body)
	}
	if env.Code != 0 {
		t.Fatalf("play 返回非 0：%s", body)
	}
	return env.Data
}

// newPlayFixture 建一个「源 + 频道 + 一条 HLS 线路」，返回频道 ID 与上游地址。
func newPlayFixture(t *testing.T, a *API, src store.Source, upstream string) int64 {
	t.Helper()
	ctx := context.Background()
	srcID, err := a.st.CreateSource(ctx, src)
	if err != nil {
		t.Fatalf("建源失败: %v", err)
	}
	chID, err := a.st.CreateChannel(ctx, store.Channel{
		Number: 1, Name: "测试台", Enabled: true, SourceID: srcID,
	})
	if err != nil {
		t.Fatalf("建频道失败: %v", err)
	}
	if _, err := a.st.AddStream(ctx, chID, upstream, "hd", 1); err != nil {
		t.Fatalf("加线路失败: %v", err)
	}
	return chID
}

// TestPlayFullModeForcesRelay 覆盖「全中转」语义：
//
// 源级 full 表示清单和分片都必须经服务端，所以客户端即使带 direct=1，
// 也只能拿到 relay 地址（/live/{id}/index.m3u8），而不是上游地址。
//
// 这条断言的意义：早先只有一个布尔开关，full 与 handshake 不可区分，
// 「全中转」实际上根本没实现，只是把首地址换成 /px/。
func TestPlayFullModeForcesRelay(t *testing.T) {
	a, _ := newTestAPI(t)
	next := *a.conf()
	next.Stream.DirectEnabled = true
	a.cfgPtr.Store(&next)

	chID := newPlayFixture(t, a, store.Source{
		Name: "全中转源", Type: "m3u", URL: "http://up.example/list.m3u",
		Enabled: true, ProxyMode: store.ProxyModeFull,
	}, "https://mursor.example/mcp/cctv1.m3u8?sign=abc")

	dev := boundDeviceToken(t, a, "full-mode-device")
	rec := deviceGET(t, a, fmt.Sprintf("/api/v1/tv/play/%d?direct=1", chID), dev)
	if rec.Code != http.StatusOK {
		t.Fatalf("play 失败：%d %s", rec.Code, rec.Body.String())
	}
	data := decodePlay(t, rec.Body.Bytes())

	if mode, _ := data["mode"].(string); mode != "relay" {
		t.Fatalf("full 模式必须返回 relay，实际 mode=%v url=%v", data["mode"], data["url"])
	}
	raw, _ := data["url"].(string)
	if strings.Contains(raw, "px/") {
		t.Fatalf("full 模式不应走 /px/（那只反代首地址），实际 %q", raw)
	}
	if !strings.Contains(raw, "/index.m3u8") {
		t.Fatalf("full 模式的地址应指向服务端清单，实际 %q", raw)
	}
}

// TestPlayHandshakeModeUsesPxAndKeepsDirect 锁定 handshake 语义：
// 首地址换成 /px/，但 mode 仍是 direct——分片由客户端自己连 CDN。
func TestPlayHandshakeModeUsesPxAndKeepsDirect(t *testing.T) {
	a, _ := newTestAPI(t)
	next := *a.conf()
	next.Stream.DirectEnabled = true
	a.cfgPtr.Store(&next)

	chID := newPlayFixture(t, a, store.Source{
		Name: "握手源", Type: "m3u", URL: "http://up.example/list.m3u",
		Enabled: true, ProxyMode: store.ProxyModeHandshake,
	}, "https://mursor.example/mcp/cctv2.m3u8?sign=abc")

	dev := boundDeviceToken(t, a, "handshake-mode-device")
	rec := deviceGET(t, a, fmt.Sprintf("/api/v1/tv/play/%d?direct=1", chID), dev)
	if rec.Code != http.StatusOK {
		t.Fatalf("play 失败：%d %s", rec.Code, rec.Body.String())
	}
	data := decodePlay(t, rec.Body.Bytes())

	if mode, _ := data["mode"].(string); mode != "direct" {
		t.Fatalf("handshake 模式仍应是 direct，实际 mode=%v", data["mode"])
	}
	raw, _ := data["url"].(string)
	if !strings.Contains(raw, "/px/") {
		t.Fatalf("handshake 模式地址应含 /px/，实际 %q", raw)
	}
	if proxied, _ := data["proxy"].(bool); !proxied {
		t.Fatalf("handshake 模式 proxy 标记应为 true")
	}
}

// TestPlayOffModeReturnsUpstream 锁定 off 语义：原样给上游地址。
func TestPlayOffModeReturnsUpstream(t *testing.T) {
	a, _ := newTestAPI(t)
	next := *a.conf()
	next.Stream.DirectEnabled = true
	a.cfgPtr.Store(&next)

	upstream := "https://mursor.example/mcp/cctv3.m3u8?sign=abc"
	chID := newPlayFixture(t, a, store.Source{
		Name: "直连源", Type: "m3u", URL: "http://up.example/list.m3u",
		Enabled: true, ProxyMode: store.ProxyModeOff,
	}, upstream)

	dev := boundDeviceToken(t, a, "off-mode-device")
	rec := deviceGET(t, a, fmt.Sprintf("/api/v1/tv/play/%d?direct=1", chID), dev)
	data := decodePlay(t, rec.Body.Bytes())

	if raw, _ := data["url"].(string); raw != upstream {
		t.Fatalf("off 模式应原样返回上游地址，实际 %q", raw)
	}
	if proxied, _ := data["proxy"].(bool); proxied {
		t.Fatalf("off 模式 proxy 标记应为 false")
	}
}

// TestListSourcesExposesProxyMode 锁定管理台契约：
// 列表必须同时给出 proxy_mode 与兼容的 proxy_enabled，
// 否则老前端读不到状态、新前端拿不到三态。
func TestListSourcesExposesProxyMode(t *testing.T) {
	a, _ := newTestAPI(t)
	ctx := context.Background()
	if _, err := a.st.CreateSource(ctx, store.Source{
		Name: "全中转源", Type: "m3u", URL: "https://example.invalid/a.m3u",
		Enabled: true, ProxyMode: store.ProxyModeFull,
	}); err != nil {
		t.Fatalf("建源失败: %v", err)
	}

	rec := adminRequest(t, a, http.MethodGet, "/api/v1/sources", nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("列源失败：%d %s", rec.Code, rec.Body.String())
	}
	var env struct {
		Code int              `json:"code"`
		Data []map[string]any `json:"data"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &env); err != nil {
		t.Fatalf("解析失败: %v", err)
	}
	if len(env.Data) != 1 {
		t.Fatalf("应有 1 个源，实际 %d", len(env.Data))
	}
	row := env.Data[0]
	if mode, _ := row["proxy_mode"].(string); mode != store.ProxyModeFull {
		t.Fatalf("proxy_mode=%v，期望 full", row["proxy_mode"])
	}
	if v, ok := row["proxy_enabled"].(bool); !ok || v {
		t.Fatalf("full 模式下 proxy_enabled 应为 false（它只表示 handshake），实际 %v", row["proxy_enabled"])
	}
}
