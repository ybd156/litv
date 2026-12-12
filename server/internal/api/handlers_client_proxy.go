package api

import (
	"context"
	"encoding/base64"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/go-chi/chi/v5"
)

// proxyStream 是源级反代的出口：/px/{enc}?exp=&dk=&sig=
//
// enc 是 base64url(上游原始地址)。有些源站会被运营商按 SNI 阻断，
// 客户端直连必然 TLS RST；源上开了反代后，play 会把这个源换成反代地址，
// 客户端只连本服务，由服务端去取。
//
// 防的是什么：
//   - 开放代理：地址带 SignSegment 签名，绑定「目标 + 到期 + 设备」，
//     伪造或篡改任一参数都会 403；
//   - SSRF：只允许 http/https，目标解析后拒绝回环与链路本地地址
//     （私网仍放行——用户自有的 LAN 源本来就在私网）；
//   - 源站校验：用配置里的全局 UA。腾讯转发这类源只认精确的 qqlive。
//
// 还剩的局限：
//   - 不校验目标域名是否属于已配置的源。签名保证只有服务端签发的地址能用，
//     但拿到地址的人可以在到期前重放；
//   - 分片地址由客户端从 m3u8 里解析后直连 CDN，不经过这里；
//   - DNS 在请求路径上解析一次，理论上有 rebinding 窗口。
func (a *API) proxyStream(w http.ResponseWriter, r *http.Request) {
	// 末尾的 .m3u8 只是给客户端的「扩展名线索」：ExoPlayer / VLC / mpv 都按
	// URL 后缀判断该用哪种媒体源，/px/<base64> 没有后缀时它们会当渐进流去解析
	// m3u8 文本，直接报 PARSING_CONTAINER_UNSUPPORTED（2026-12-12 真机复现）。
	// 这里剥掉后缀再解 base64，路由仍然是 /px/{enc}，老地址继续可用。
	enc := strings.TrimSuffix(chi.URLParam(r, "enc"), ".m3u8")
	raw, err := base64.RawURLEncoding.DecodeString(enc)
	if err != nil || len(raw) == 0 {
		http.Error(w, "bad target", http.StatusBadRequest)
		return
	}
	target := string(raw)
	pu, err := url.Parse(target)
	if err != nil || (pu.Scheme != "http" && pu.Scheme != "https") || pu.Host == "" {
		http.Error(w, "bad target", http.StatusBadRequest)
		return
	}

	// 反代地址与频道无关，签名里的 channelID 固定 0；
	// 目标地址本身已经绑死在签名里，换地址就验不过。
	exp, _ := strconv.ParseInt(r.URL.Query().Get("exp"), 10, 64)
	if err := a.signer.VerifySegment(0, target, exp, r.URL.Query().Get("dk"), r.URL.Query().Get("sig")); err != nil {
		http.Error(w, "forbidden", http.StatusForbidden)
		return
	}
	if !a.proxyTargetAllowed(pu.Hostname()) {
		http.Error(w, "forbidden target", http.StatusForbidden)
		return
	}

	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, r.Method, target, nil)
	if err != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	// 只透传影响分片与缓存的条件头，其余一律不带。
	for _, h := range []string{"Range", "If-Range", "If-None-Match", "If-Modified-Since"} {
		if v := r.Header.Get(h); v != "" {
			req.Header.Set(h, v)
		}
	}
	ua := a.conf().Stream.UserAgent
	if ua == "" {
		ua = "qqlive"
	}
	req.Header.Set("User-Agent", ua)

	resp, err := a.proxyClientHTTP.Do(req)
	if err != nil {
		http.Error(w, "upstream error", http.StatusBadGateway)
		return
	}
	defer resp.Body.Close()

	for _, h := range []string{"Content-Type", "Content-Length", "Content-Range",
		"Accept-Ranges", "Last-Modified", "ETag", "Cache-Control"} {
		if v := resp.Header.Get(h); v != "" {
			w.Header().Set(h, v)
		}
	}
	w.WriteHeader(resp.StatusCode)
	_, _ = io.Copy(w, resp.Body)
}

// proxyTargetAllowed 拒绝回环、链路本地与未指定地址。
//
// 私网放行：用户自建的 LAN 源本来就在 192.168/10/172.16 里，
// 拒绝它会把这类源的反代一并打死。
func (a *API) proxyTargetAllowed(host string) bool {
	host = strings.Trim(host, "[]")
	if host == "" {
		return false
	}
	ok := func(ip net.IP) bool {
		// 回环只在测试里放行（httptest 上游监听 127.0.0.1），
		// 生产由 safedial.DefaultPolicy 关死。
		if ip.IsLoopback() && !a.dialPolicy.AllowLoopback {
			return false
		}
		return !(ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsUnspecified())
	}
	if ip := net.ParseIP(host); ip != nil {
		return ok(ip)
	}
	ips, err := net.LookupIP(host)
	if err != nil || len(ips) == 0 {
		return false
	}
	for _, ip := range ips {
		if !ok(ip) {
			return false
		}
	}
	return true
}

// proxyTransport 构造反代专用的 Transport。
//
// 和 segTransport 一样用闭包读 a.dialPolicy，测试注入 AllowLoopback 后能生效。
// DisableCompression 是必须的：源站若返回 gzip 而这里解压后仍透传
// Content-Encoding，客户端会拿到乱码。
func (a *API) proxyTransport() *http.Transport {
	t := a.dialPolicy.Transport()
	t.DialContext = func(ctx context.Context, network, address string) (net.Conn, error) {
		return a.dialPolicy.DialContext(ctx, network, address)
	}
	t.DisableCompression = true
	t.ForceAttemptHTTP2 = true
	t.MaxIdleConnsPerHost = 4
	t.IdleConnTimeout = 90 * time.Second
	return t
}
