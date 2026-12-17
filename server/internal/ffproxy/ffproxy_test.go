package ffproxy

import (
	"bufio"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/litv/litv/server/internal/safedial"
)

// blockResolve 返回一个测试用解析器：hosts 中的名字映射到指定 IP，
// 其它名字解析失败。用于证明「按解析后的 IP」被拦截，而不是字符串匹配。
func blockResolve(hosts map[string]string) func(context.Context, string) ([]netip.Addr, error) {
	return func(_ context.Context, host string) ([]netip.Addr, error) {
		ip, ok := hosts[host]
		if !ok {
			return nil, errors.New("no such host")
		}
		a, err := netip.ParseAddr(ip)
		if err != nil {
			return nil, err
		}
		return []netip.Addr{a}, nil
	}
}

func proxyClient(t *testing.T, proxyURL string) *http.Client {
	t.Helper()
	u, err := url.Parse(proxyURL)
	if err != nil {
		t.Fatal(err)
	}
	return &http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(u)}}
}

// TestProxyBlocksHostnameResolvingToInternal 证明：域名解析到回环/云元数据
// 等禁止地址时，代理在预检阶段就拒绝，不会发起任何上游拨号。
//
// 旧实现把 URL 原样交给 ffmpeg，由 ffmpeg 自己解析 DNS；这个场景会直达内网。
func TestProxyBlocksHostnameResolvingToInternal(t *testing.T) {
	resolve := blockResolve(map[string]string{
		"loop.test":   "127.0.0.1",
		"meta.test":   "169.254.169.254",
		"v6loop.test": "::1",
		"badmix.test": "10.0.0.9", // 同时混入禁止地址时也拒绝（见下一条）
		"priv.test":   "10.0.0.9",
	})
	var dials atomic.Int32
	srv, err := Start(Options{
		Resolve: resolve,
		DialContext: func(ctx context.Context, network, address string) (net.Conn, error) {
			dials.Add(1)
			return nil, errors.New("不应被调用")
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()
	cli := proxyClient(t, srv.URL())

	for _, host := range []string{"loop.test", "meta.test", "v6loop.test"} {
		resp, err := cli.Get("http://" + host + "/x.ts")
		if err == nil {
			body, _ := io.ReadAll(resp.Body)
			resp.Body.Close()
			if resp.StatusCode != http.StatusForbidden {
				t.Fatalf("%s 未被代理拒绝: HTTP %d %s", host, resp.StatusCode, body)
			}
		}
		if dials.Load() != 0 {
			t.Fatalf("%s 被拒前仍发起了拨号", host)
		}
	}

	// 私网 10.0.0.9（非本机）允许，这是 LAN IPTV 源的产品能力；
	// 这里只要求它走到拨号层（随后因测试拨号器报错而返回 502）。
	resp, err := cli.Get("http://priv.test/x.ts")
	if err == nil {
		resp.Body.Close()
	}
	if dials.Load() == 0 {
		t.Fatal("LAN 地址应被放行到拨号层")
	}
}

// TestProxyBlockedErrorMapping：被策略拒绝返回 403，其它错误返回 502。
func TestProxyBlockedErrorMapping(t *testing.T) {
	resolve := blockResolve(map[string]string{"meta.test": "169.254.169.254"})
	srv, err := Start(Options{Resolve: resolve})
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()

	// 直接向代理发绝对 URL 请求，检查状态码。
	req, _ := http.NewRequest(http.MethodGet, "http://meta.test/latest/meta-data/", nil)
	rec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(rec, req)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("内网 hostname 应返回 403，得到 %d: %s", rec.Code, rec.Body.String())
	}
}

// TestProxyRejectsConnectToInternal 证明 https（CONNECT 隧道）同样按
// 解析后 IP 拒绝内网主机名。
func TestProxyRejectsConnectToInternal(t *testing.T) {
	resolve := blockResolve(map[string]string{"meta.test": "169.254.169.254"})
	var dialed atomic.Bool
	srv, err := Start(Options{
		Resolve: resolve,
		DialContext: func(ctx context.Context, network, address string) (net.Conn, error) {
			dialed.Store(true)
			return nil, errors.New("不应被调用")
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()

	conn, err := net.Dial("tcp", srv.ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_, _ = io.WriteString(conn, "CONNECT meta.test:443 HTTP/1.1\r\nHost: meta.test:443\r\n\r\n")
	resp, err := http.ReadResponse(bufioReader(conn), &http.Request{Method: http.MethodConnect})
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("CONNECT 到内网应返回 403，得到 %d", resp.StatusCode)
	}
	if dialed.Load() {
		t.Fatal("CONNECT 被拒后仍发起了拨号")
	}
}

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

// TestProxyBlocksRedirectToInternal 证明 302 跳到内网地址会被拒绝，
// 且拒绝发生在重定向后的目标校验（不依赖 ffmpeg 自己不再跟随）。
func TestProxyBlocksRedirectToInternal(t *testing.T) {
	resolve := blockResolve(map[string]string{
		"good.test": "1.1.1.1",
		"meta.test": "169.254.169.254",
	})
	rt := roundTripFunc(func(r *http.Request) (*http.Response, error) {
		return &http.Response{
			StatusCode: http.StatusFound,
			Header:     http.Header{"Location": []string{"http://meta.test/latest/meta-data/"}},
			Body:       io.NopCloser(strings.NewReader("")),
			Request:    r,
		}, nil
	})
	var dials atomic.Int32
	srv, err := Start(Options{
		Resolve:   resolve,
		Transport: rt,
		DialContext: func(ctx context.Context, network, address string) (net.Conn, error) {
			dials.Add(1)
			return nil, errors.New("不应被调用")
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()
	rec := httptest.NewRecorder()
	req, _ := http.NewRequest(http.MethodGet, "http://good.test/play.ts", nil)
	srv.Handler().ServeHTTP(rec, req)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("重定向到内网应返回 403，得到 %d: %s", rec.Code, rec.Body.String())
	}
	if dials.Load() != 0 {
		t.Fatal("重定向被拒后仍发起了拨号")
	}
}

// TestProxyAllowsNormalAndRedirect 正向路径：正常 http 请求、以及公网 302
// 继续跟随，都能经代理拿到内容（用 AllowLoopback 注入本地源站）。
func TestProxyAllowsNormalAndRedirect(t *testing.T) {
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/redir" {
			http.Redirect(w, r, "/final.ts", http.StatusFound)
			return
		}
		_, _ = io.WriteString(w, "video-bytes")
	}))
	defer origin.Close()

	srv, err := Start(Options{Policy: safedial.Policy{AllowLoopback: true}})
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()
	cli := proxyClient(t, srv.URL())

	for _, path := range []string{"/plain.ts", "/redir"} {
		resp, err := cli.Get(origin.URL + path)
		if err != nil {
			t.Fatalf("%s 请求失败: %v", path, err)
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if resp.StatusCode != 200 || string(body) != "video-bytes" {
			t.Fatalf("%s 响应异常: %d %q", path, resp.StatusCode, body)
		}
	}
}

func bufioReader(r io.Reader) *bufio.Reader { return bufio.NewReader(r) }

func TestProxyEnvDropsExternalProxyAndNoProxy(t *testing.T) {
	srv, err := Start(Options{})
	if err != nil {
		t.Fatal(err)
	}
	defer srv.Close()
	env := srv.ProxyEnv([]string{
		"PATH=/usr/bin",
		"http_proxy=http://evil.example:8080",
		"HTTPS_PROXY=http://evil.example:8080",
		"ALL_PROXY=socks5://evil.example:1080",
		"no_proxy=*",
		"NO_PROXY=internal.example,127.0.0.1",
	})
	joined := strings.Join(env, "\n")
	if strings.Contains(joined, "evil.example") || strings.Contains(joined, "no_proxy=") ||
		strings.Contains(joined, "NO_PROXY=") || strings.Contains(joined, "ALL_PROXY=") {
		t.Fatalf("外部代理或绕过变量泄漏给子进程: %q", env)
	}
	if !strings.Contains(joined, "PATH=/usr/bin") {
		t.Fatalf("无关环境变量丢失: %q", env)
	}
	if !strings.Contains(joined, "http_proxy="+srv.URL()) ||
		!strings.Contains(joined, "HTTPS_PROXY="+srv.URL()) {
		t.Fatalf("本地代理变量未注入: %q", env)
	}
}
