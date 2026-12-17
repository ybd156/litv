package dlna

import (
	"context"
	"encoding/xml"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/litv/litv/server/internal/safedial"
)

// Renderer 是局域网里一个可被投屏的 DLNA 设备。
type Renderer struct {
	UDN        string `json:"udn"`
	Name       string `json:"name"`
	Model      string `json:"model"`
	Location   string `json:"location"`
	ControlURL string `json:"control_url"`
}

const ssdpMulticast = "239.255.255.250:1900"

// SSDP 应答来自局域网里的任意主机，属于不可信输入：
//   - LOCATION 收集设上限，避免伪造应答撑爆内存；
//   - describe 扇出设上限与并发上限，避免「每个伪造 LOCATION 一个 goroutine +
//     3s HTTP + 1MB body」被放大成资源耗尽。
const (
	maxSSDPLocations    = 128
	maxDescribeFanout   = 32
	describeConcurrency = 8
	describeBodyLimit   = 1 << 20
	describeTimeout     = 3 * time.Second
	soapTimeout         = 8 * time.Second
)

// dlnaHTTPClient 复用一个带 safedial 策略的 Transport：
//   - describe 与 soapCall 共用连接池，连续投屏操作（SetURI→Play→Stop）
//     可以复用同一条 TCP 连接，不再每次新建 Transport 留下一堆空闲连接；
//   - 连接策略仍然拒绝本机/链路本地/元数据端点（默认档放行 LAN RFC1918）。
var dlnaHTTPClient = &http.Client{
	Transport: safedial.DefaultPolicy().Transport(),
}

// avTransportType 是投屏需要的服务类型。
const avTransportType = "urn:schemas-upnp-org:service:AVTransport:1"

// DiscoverRenderers 在局域网里找可投屏的设备。
//
// 为什么放在服务端而不是手机端：
//
//	iOS 从 14 开始对本地网络多播有严格限制，SSDP 需要 Apple 单独批准的
//	multicast 权限（要审核，自签包拿不到）。而 NAS 和电视在同一个局域网，
//	由服务端发 M-SEARCH 没有任何限制——手机只需要调接口拿列表。
//	顺带安卓也不用申请多播权限，两端逻辑还能完全一致。
func DiscoverRenderers(ctx context.Context, timeout time.Duration) ([]Renderer, error) {
	if timeout <= 0 {
		timeout = 2 * time.Second
	}

	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
	if err != nil {
		return nil, fmt.Errorf("创建 UDP 失败: %w", err)
	}
	defer conn.Close()

	msg := strings.Join([]string{
		"M-SEARCH * HTTP/1.1",
		"HOST: " + ssdpMulticast,
		`MAN: "ssdp:discover"`,
		"MX: 2",
		"ST: urn:schemas-upnp-org:device:MediaRenderer:1",
		"", "",
	}, "\r\n")

	dst, err := net.ResolveUDPAddr("udp4", ssdpMulticast)
	if err != nil {
		return nil, fmt.Errorf("解析组播地址失败: %w", err)
	}
	// 发两次：UDP 不可靠，丢一个包就搜不到设备
	for i := 0; i < 2; i++ {
		if _, err := conn.WriteToUDP([]byte(msg), dst); err != nil {
			return nil, fmt.Errorf("发送 M-SEARCH 失败: %w", err)
		}
		time.Sleep(120 * time.Millisecond)
	}

	// 收应答。同一个设备可能回多条，按 LOCATION 去重。
	locations := map[string]bool{}
	deadline := time.Now().Add(timeout)
	_ = conn.SetReadDeadline(deadline)
	buf := make([]byte, 4096)
	for {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		default:
		}
		n, _, err := conn.ReadFromUDP(buf)
		if err != nil {
			break // 超时即结束
		}
		if loc := strings.TrimSpace(headerValue(string(buf[:n]), "location")); loc != "" &&
			(len(locations) < maxSSDPLocations || locations[loc]) {
			locations[loc] = true
		}
		if time.Now().After(deadline) {
			break
		}
	}

	if len(locations) == 0 {
		return []Renderer{}, nil
	}

	out := describeLocations(ctx, dlnaHTTPClient, locations)

	// 按名字排序，界面列表稳定
	for i := 0; i < len(out); i++ {
		for j := i + 1; j < len(out); j++ {
			if out[j].Name < out[i].Name {
				out[i], out[j] = out[j], out[i]
			}
		}
	}
	return out, nil
}

// describeLocations 以有界扇出（最多 maxDescribeFanout 个 LOCATION，
// 最多 describeConcurrency 个并发）拉取设备描述并去重。
func describeLocations(ctx context.Context, cli *http.Client, locations map[string]bool) []Renderer {
	locs := make([]string, 0, len(locations))
	for loc := range locations {
		if len(locs) >= maxDescribeFanout {
			break
		}
		locs = append(locs, loc)
	}

	var (
		mu   sync.Mutex
		wg   sync.WaitGroup
		out  []Renderer
		seen = map[string]bool{}
		sem  = make(chan struct{}, describeConcurrency)
	)
	for _, loc := range locs {
		select {
		case sem <- struct{}{}:
		case <-ctx.Done():
			wg.Wait()
			return out
		}
		wg.Add(1)
		go func(loc string) {
			defer wg.Done()
			defer func() { <-sem }()
			r, err := describe(ctx, cli, loc)
			if err != nil || r == nil {
				return
			}
			mu.Lock()
			if !seen[r.UDN] {
				seen[r.UDN] = true
				out = append(out, *r)
			}
			mu.Unlock()
		}(loc)
	}
	wg.Wait()
	return out
}

// deviceDescription 只取我们需要的字段。
type deviceDescription struct {
	Device struct {
		FriendlyName string `xml:"friendlyName"`
		ModelName    string `xml:"modelName"`
		UDN          string `xml:"UDN"`
		ServiceList  struct {
			Services []struct {
				ServiceType string `xml:"serviceType"`
				ControlURL  string `xml:"controlURL"`
			} `xml:"service"`
		} `xml:"serviceList"`
	} `xml:"device"`
}

// describe 拉 LOCATION 指向的 XML，解析出名字和 AVTransport 控制地址。
func describe(ctx context.Context, cli *http.Client, location string) (*Renderer, error) {
	rctx, cancel := context.WithTimeout(ctx, describeTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(rctx, http.MethodGet, location, nil)
	if err != nil {
		return nil, err
	}
	resp, err := cli.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, describeBodyLimit))
	if err != nil {
		return nil, err
	}

	var d deviceDescription
	if err := xml.Unmarshal(body, &d); err != nil {
		return nil, err
	}

	var ctrl string
	for _, s := range d.Device.ServiceList.Services {
		if strings.EqualFold(s.ServiceType, avTransportType) {
			ctrl = s.ControlURL
			break
		}
	}
	if ctrl == "" {
		return nil, fmt.Errorf("设备没有 AVTransport 服务")
	}

	// controlURL 通常是相对路径，要按 LOCATION 的 base 解析成绝对地址
	base, err := url.Parse(location)
	if err != nil {
		return nil, err
	}
	ref, err := url.Parse(ctrl)
	if err != nil {
		return nil, err
	}
	abs := base.ResolveReference(ref).String()

	name := strings.TrimSpace(d.Device.FriendlyName)
	if name == "" {
		name = "DLNA 设备"
	}
	return &Renderer{
		UDN:        strings.TrimSpace(d.Device.UDN),
		Name:       name,
		Model:      strings.TrimSpace(d.Device.ModelName),
		Location:   location,
		ControlURL: abs,
	}, nil
}

// Cast 让指定设备播放 mediaURL（先 SetAVTransportURI，再 Play）。
func Cast(ctx context.Context, controlURL, title, mediaURL string) error {
	if controlURL == "" {
		return fmt.Errorf("控制地址为空")
	}
	meta := didlLite(title, mediaURL)
	setURI := fmt.Sprintf(
		"<InstanceID>0</InstanceID><CurrentURI>%s</CurrentURI><CurrentURIMetaData>%s</CurrentURIMetaData>",
		xmlEscape(mediaURL), xmlEscape(meta))
	if err := soapCall(ctx, controlURL, "SetAVTransportURI", setURI); err != nil {
		return fmt.Errorf("设置播放地址失败: %w", err)
	}
	if err := soapCall(ctx, controlURL, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>"); err != nil {
		return fmt.Errorf("开始播放失败: %w", err)
	}
	return nil
}

// Stop 让设备停止播放。
func Stop(ctx context.Context, controlURL string) error {
	return soapCall(ctx, controlURL, "Stop", "<InstanceID>0</InstanceID>")
}

// soapCall 发一条 UPnP AVTransport 的 SOAP 请求。
func soapCall(ctx context.Context, controlURL, action, inner string) error {
	body := `<?xml version="1.0" encoding="utf-8"?>` +
		`<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" ` +
		`s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">` +
		`<s:Body><u:` + action + ` xmlns:u="` + avTransportType + `">` +
		inner + `</u:` + action + `></s:Body></s:Envelope>`

	rctx, cancel := context.WithTimeout(ctx, soapTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(rctx, http.MethodPost, controlURL, strings.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", `text/xml; charset="utf-8"`)
	req.Header.Set("SOAPACTION", `"`+avTransportType+`#`+action+`"`)

	// 出站也接 safedial 的默认策略：投屏目标一定是 LAN 设备（RFC1918 放行），
	// 但绝不该是本机/链路本地/元数据端点。白名单（api.rendererTrusted）
	// 是第一道闸，这里是第二道——两道都不能少。复用包级客户端连接池。
	resp, err := dlnaHTTPClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		// 只回状态码，**不回显对端响应体**。
		//
		// 以前这里把响应体前 512 字节拼进错误串，而错误串会一路
		// 经 handlers → API 响应回给客户端。投屏目标是局域网里的第三方设备，
		// 它的响应内容不受我们控制，不该被搬进我们的 API 输出里。
		// 排查需要细节就看设备自己；我们这边的日志记状态码已经够定位。
		return fmt.Errorf("设备返回 %s", resp.Status)
	}
	return nil
}

// didlLite 生成投屏用的元数据。
//
// 很多电视不认空 metadata，会拒绝播放；给一份最小可用的 DIDL-Lite 兼容性最好。
func didlLite(title, mediaURL string) string {
	return `<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" ` +
		`xmlns:dc="http://purl.org/dc/elements/1.1/" ` +
		`xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">` +
		`<item id="0" parentID="-1" restricted="1">` +
		`<dc:title>` + xmlEscape(title) + `</dc:title>` +
		`<upnp:class>object.item.videoItem</upnp:class>` +
		`<res protocolInfo="http-get:*:video/mp2t:*">` + xmlEscape(mediaURL) + `</res>` +
		`</item></DIDL-Lite>`
}

// 注：xmlEscape 已在 handlers.go 里定义，这里直接复用。

// LanIPv4 对外暴露本机局域网地址（投屏地址要用它拼）。
func LanIPv4() string { return localIPv4() }
