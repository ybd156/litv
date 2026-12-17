package ffproxy

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/litv/litv/server/internal/safedial"
)

// Options 控制本地受限 HTTP 代理的行为。
//
// 生产只填 Policy（零值即 DefaultPolicy）。Resolve / Transport / DialContext
// 是给测试注入替身用的；留空走真实网络与 safedial。
type Options struct {
	Policy      safedial.Policy
	Resolve     func(ctx context.Context, host string) ([]netip.Addr, error)
	Transport   http.RoundTripper
	DialContext func(ctx context.Context, network, address string) (net.Conn, error)
}

// Server 是只监听 127.0.0.1 的 HTTP 代理（支持普通代理请求与 CONNECT）。
//
// 为什么需要它：ffmpeg 自己解析域名、自己跟随 302，服务端没有 DialContext
// 可以挂钩。让 ffmpeg 的 http/https 输入全部走这个本地代理后，每一次建连
// （包括重定向后的新地址）都经过 safedial 的解析后 IP 校验，同时用
// -protocol_whitelist 把输入协议限制为 http/https。
type Server struct {
	ln        net.Listener
	srv       *http.Server
	policy    safedial.Policy
	resolve   func(ctx context.Context, host string) ([]netip.Addr, error)
	tr        *http.Transport
	client    *http.Client
	ownTr     bool
	transport http.RoundTripper
	dial      func(ctx context.Context, network, address string) (net.Conn, error)
}

// Start 启动本地受限代理。
func Start(opt Options) (*Server, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	resolve := opt.Resolve
	if resolve == nil {
		resolve = defaultResolve
	}
	dial := opt.DialContext
	if dial == nil {
		dial = opt.Policy.DialContext
	}
	s := &Server{
		ln:      ln,
		policy:  opt.Policy,
		resolve: resolve,
		dial:    dial,
	}
	if opt.Transport != nil {
		s.transport = opt.Transport
	} else {
		tr := &http.Transport{
			Proxy:                 nil,
			DialContext:           dial,
			TLSHandshakeTimeout:   10 * time.Second,
			ResponseHeaderTimeout: 15 * time.Second,
			MaxIdleConns:          16,
			IdleConnTimeout:       60 * time.Second,
		}
		s.tr = tr
		s.ownTr = true
		s.transport = tr
	}
	// 流式响应不设总超时；取消靠请求上下文。
	// CheckRedirect 对每一跳重新做解析后 IP 校验，防 302 跳到内网。
	s.client = &http.Client{Transport: s.transport}
	s.client.CheckRedirect = func(req *http.Request, via []*http.Request) error {
		if len(via) >= 10 {
			return errors.New("重定向次数过多")
		}
		return s.checkTarget(req.Context(), req.URL)
	}
	s.srv = &http.Server{Handler: http.HandlerFunc(s.handle), ReadHeaderTimeout: 10 * time.Second}
	go func() { _ = s.srv.Serve(ln) }()
	return s, nil
}

// URL 返回可交给 ffmpeg -http_proxy 的地址。
func (s *Server) URL() string {
	if s == nil || s.ln == nil {
		return ""
	}
	return "http://" + s.ln.Addr().String()
}

// Handler 便于测试直接挂到 httptest。
func (s *Server) Handler() http.Handler { return http.HandlerFunc(s.handle) }

// Close 关闭代理与空闲连接。
func (s *Server) Close() {
	if s == nil {
		return
	}
	if s.srv != nil {
		_ = s.srv.Close()
	}
	if s.ownTr && s.tr != nil {
		s.tr.CloseIdleConnections()
	}
}

func defaultResolve(ctx context.Context, host string) ([]netip.Addr, error) {
	ips, err := net.DefaultResolver.LookupIP(ctx, "ip", host)
	if err != nil {
		return nil, err
	}
	out := make([]netip.Addr, 0, len(ips))
	for _, ip := range ips {
		if a, ok := netip.AddrFromSlice(ip); ok {
			out = append(out, a.Unmap())
		}
	}
	return out, nil
}

func hostOnly(host string) (hostname, port string) {
	if h, p, err := net.SplitHostPort(host); err == nil {
		return h, p
	}
	return strings.Trim(host, "[]"), ""
}

// checkTarget 校验一次出站（URL 形式）的目标：先做语法校验，
// 再把 host 解析成 IP 逐个交给 safedial 的策略判段。
//
// 对域名做「任一解析结果被禁即拒绝」，避免把判定留给后续某一次拨号。
func (s *Server) checkTarget(ctx context.Context, u *url.URL) error {
	if u == nil {
		return errors.New("空目标")
	}
	// 这里只做协议与主机校验，IP 判定统一交给 s.policy（safedial）：
	// fetch.ValidateURL 会按 fetch 自己的开关拦回环，无法配合
	// safedial.Policy.AllowLoopback 这种测试注入策略。
	if u.Scheme != "http" && u.Scheme != "https" {
		return errors.New("仅支持 http/https")
	}
	host, _ := hostOnly(u.Host)
	if host == "" {
		return errors.New("目标缺少主机名")
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		return s.checkIP(ip)
	}
	ips, err := s.resolve(ctx, host)
	if err != nil {
		return fmt.Errorf("解析目标主机失败: %w", err)
	}
	if len(ips) == 0 {
		return errors.New("目标主机没有地址记录")
	}
	for _, ip := range ips {
		if err := s.checkIP(ip); err != nil {
			return err
		}
	}
	return nil
}

func (s *Server) checkIP(ip netip.Addr) error {
	return s.policy.CheckAddr(ip)
}

func statusForErr(err error) int {
	if safedial.IsBlockedError(err) {
		return http.StatusForbidden
	}
	var uerr *url.Error
	if errors.As(err, &uerr) && safedial.IsBlockedError(uerr.Err) {
		return http.StatusForbidden
	}
	return http.StatusBadGateway
}

func (s *Server) handle(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodConnect {
		s.handleConnect(w, r)
		return
	}
	// 代理请求必须是绝对 URL 的 http(s) 请求。
	if r.URL == nil || !r.URL.IsAbs() {
		http.Error(w, "仅支持绝对 URL 的代理请求", http.StatusBadRequest)
		return
	}
	if err := s.checkTarget(r.Context(), r.URL); err != nil {
		http.Error(w, "目标被拒绝: "+err.Error(), statusForErr(err))
		return
	}
	out := r.Clone(r.Context())
	out.RequestURI = ""
	out.Host = ""
	out.Header.Del("Proxy-Connection")
	out.Header.Del("Proxy-Authorization")
	resp, err := s.client.Do(out)
	if err != nil {
		http.Error(w, "上游请求失败: "+err.Error(), statusForErr(err))
		return
	}
	defer resp.Body.Close()
	copyHeader(w.Header(), resp.Header)
	w.WriteHeader(resp.StatusCode)
	fl, _ := w.(http.Flusher)
	buf := make([]byte, 32*1024)
	for {
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			if _, werr := w.Write(buf[:n]); werr != nil {
				return
			}
			if fl != nil {
				fl.Flush()
			}
		}
		if rerr != nil {
			return
		}
	}
}

func copyHeader(dst, src http.Header) {
	for k, vv := range src {
		switch strings.ToLower(k) {
		case "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade":
			continue
		}
		for _, v := range vv {
			dst.Add(k, v)
		}
	}
}

func (s *Server) handleConnect(w http.ResponseWriter, r *http.Request) {
	host, port := hostOnly(r.Host)
	if host == "" {
		http.Error(w, "CONNECT 缺少目标", http.StatusBadRequest)
		return
	}
	if port == "" {
		port = "443"
	}
	target := net.JoinHostPort(host, port)
	if err := s.checkTarget(r.Context(), &url.URL{Scheme: "https", Host: target}); err != nil {
		http.Error(w, "目标被拒绝: "+err.Error(), statusForErr(err))
		return
	}
	up, err := s.dial(r.Context(), "tcp", target)
	if err != nil {
		http.Error(w, "上游连接失败: "+err.Error(), statusForErr(err))
		return
	}
	hj, ok := w.(http.Hijacker)
	if !ok {
		up.Close()
		http.Error(w, "不支持隧道", http.StatusInternalServerError)
		return
	}
	client, rw, err := hj.Hijack()
	if err != nil {
		up.Close()
		return
	}
	if rw.Reader.Buffered() > 0 {
		// CONNECT 后客户端不会提前发数据，这里只做防御。
		up.Close()
		client.Close()
		return
	}
	_, _ = client.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))
	go tunnel(client, up)
	go tunnel(up, client)
}

func tunnel(dst, src net.Conn) {
	_, _ = io.Copy(dst, src)
	// 半关闭：让另一端读到 EOF 后结束
	if tc, ok := dst.(*net.TCPConn); ok {
		_ = tc.CloseWrite()
	}
}

// ProxyEnv 返回让 ffmpeg 子进程走本地代理所需的环境变量。
// 去掉外部原有的代理变量，避免环境变量把出站指向别处。
func (s *Server) ProxyEnv(base []string) []string {
	u := s.URL()
	drop := map[string]bool{
		"http_proxy": true, "https_proxy": true, "HTTP_PROXY": true, "HTTPS_PROXY": true,
		"all_proxy": true, "ALL_PROXY": true,
		// 不禁用 NO_PROXY 的话，ffmpeg 会对匹配的主机绕过 -http_proxy 直连，
		// 本代理的解析后 IP 校验就被跳过了。
		"no_proxy": true, "NO_PROXY": true,
	}
	env := make([]string, 0, len(base)+4)
	for _, e := range base {
		k := e
		if i := strings.IndexByte(e, '='); i >= 0 {
			k = e[:i]
		}
		if drop[k] {
			continue
		}
		env = append(env, e)
	}
	a, b, c, d := "http_proxy="+u, "https_proxy="+u, "HTTP_PROXY="+u, "HTTPS_PROXY="+u
	return append(env, a, b, c, d)
}

// ProxyArgs 返回放在 -i 之前的 ffmpeg 输入参数。
// 除了显式 -http_proxy，还限制输入协议白名单，避免 rtsp/udp/file 等
// 绕过本地 HTTP 代理直连内网或读取本机文件。
func (s *Server) ProxyArgs() []string {
	if s == nil {
		return nil
	}
	return []string{
		"-http_proxy", s.URL(),
		"-protocol_whitelist", "http,https,tcp,tls,crypto",
	}
}

// Port 返回监听端口（日志/测试辅助）。
func (s *Server) Port() int {
	if s == nil || s.ln == nil {
		return 0
	}
	_, p, err := net.SplitHostPort(s.ln.Addr().String())
	if err != nil {
		return 0
	}
	n, _ := strconv.Atoi(p)
	return n
}
