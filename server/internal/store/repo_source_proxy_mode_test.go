package store

import (
	"context"
	"testing"
)

// TestNormalizeProxyMode 锁住三态语义。
//
// 这条测试的存在理由：早先只有一个布尔 proxy_enabled，
// 界面写「流量全走服务端」而实际只反代了播放列表首地址（handshake），
// 用户真机上看 NAS 带宽就知道描述不对。拆成三态后必须防止
// 有人再把 handshake 与 full 折叠成一个 bool。
func TestNormalizeProxyMode(t *testing.T) {
	cases := []struct {
		raw    string
		legacy bool
		want   string
	}{
		{"", false, ProxyModeOff},
		{"", true, ProxyModeHandshake}, // 老库布尔位 = 只反代首地址
		{"handshake", false, ProxyModeHandshake},
		{"full", false, ProxyModeFull},
		{"full", true, ProxyModeFull}, // 显式 full 优先于遗留布尔位
		{"nonsense", false, ProxyModeOff},
		{"nonsense", true, ProxyModeHandshake},
	}
	for _, c := range cases {
		if got := normalizeProxyMode(c.raw, c.legacy); got != c.want {
			t.Errorf("normalizeProxyMode(%q,%v)=%q，期望 %q", c.raw, c.legacy, got, c.want)
		}
	}
}

// TestSourceProxyModeRoundTrip 保证 full 能落库、能读回，且不会退化成 handshake。
func TestSourceProxyModeRoundTrip(t *testing.T) {
	st := openTestStore(t)
	ctx := context.Background()

	id, err := st.CreateSource(ctx, Source{
		Name: "src-full", Type: "auto", URL: "http://example/live.txt",
		Enabled: true, ProxyMode: ProxyModeFull,
	})
	if err != nil {
		t.Fatalf("建源失败: %v", err)
	}
	got, err := st.GetSource(ctx, id)
	if err != nil {
		t.Fatalf("读源失败: %v", err)
	}
	if got.ProxyMode != ProxyModeFull {
		t.Fatalf("ProxyMode=%q，期望 full", got.ProxyMode)
	}
	// full 不该被当成 handshake 暴露给老客户端。
	if got.ProxyEnabled {
		t.Fatalf("full 模式下 ProxyEnabled 应为 false（它只表示 handshake）")
	}

	got.ProxyMode = ProxyModeHandshake
	if err := st.UpdateSource(ctx, *got); err != nil {
		t.Fatalf("更新源失败: %v", err)
	}
	again, err := st.GetSource(ctx, id)
	if err != nil {
		t.Fatalf("再次读源失败: %v", err)
	}
	if again.ProxyMode != ProxyModeHandshake || !again.ProxyEnabled {
		t.Fatalf("改回 handshake 后 ProxyMode=%q ProxyEnabled=%v", again.ProxyMode, again.ProxyEnabled)
	}
}

// TestSourceProxyModeLegacyBoolStillWorks 覆盖「老管理台只发 proxy_enabled」。
func TestSourceProxyModeLegacyBoolStillWorks(t *testing.T) {
	st := openTestStore(t)
	ctx := context.Background()

	id, err := st.CreateSource(ctx, Source{
		Name: "src-legacy", Type: "auto", URL: "http://example/live.txt",
		Enabled: true, ProxyEnabled: true,
	})
	if err != nil {
		t.Fatalf("建源失败: %v", err)
	}
	got, err := st.GetSource(ctx, id)
	if err != nil {
		t.Fatalf("读源失败: %v", err)
	}
	if got.ProxyMode != ProxyModeHandshake {
		t.Fatalf("老布尔位应映射成 handshake，实际 %q", got.ProxyMode)
	}
}
