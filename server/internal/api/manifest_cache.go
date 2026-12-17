package api

import (
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

// manifestTTL 是上游 HLS 清单原文的缓存时间。
//
// HLS 的刷新间隔通常 2–6 秒；同一个频道多台设备同时看时，每秒都会各自
// 去抓一次上游清单。缓存 2 秒既省上游带宽，也把 UpdateStreamHealth
// 从「每客户端一次」降成「每 2 秒最多一次」。
//
// 为什么只缓存**上游原文**：改写后的清单里每个分片地址都带着请求者的
// 设备标识签名。缓存改写结果等于把 A 的签名地址发给 B。
const manifestTTL = 2 * time.Second

// manifestStreamBindTTL 是「清单选中的线路」与分片之间的绑定有效期。
//
// 分片地址签名有效期 12 小时，但清单缓存只有 2 秒。新生成的分片地址本身
// 带着线路 id（sid，受签名保护）；这里只给旧格式（不带 sid）的地址兜底：
// 2 秒后仍按最近一次成功清单的线路取请求头，而不是立刻退回 BestStream。
const manifestStreamBindTTL = time.Hour

// manifestCall 是一次正在进行的上游清单抓取。
//
// 抓取在独立 goroutine 里用独立的超时 ctx 完成：单个客户端断开不会取消
// 共享抓取，同频道其它等待者仍能拿到结果；槽锁也绝不在网络 I/O 期间持有。
type manifestCall struct {
	done     chan struct{}
	body     []byte
	base     *url.URL
	streamID int64
	err      error
}

// manifestSlot 是某个频道的清单缓存槽。
//
// mu 只保护字段与 inflight 登记，不跨任何网络请求持有。
type manifestSlot struct {
	mu sync.Mutex

	body     []byte
	base     *url.URL
	streamID int64
	at       time.Time

	boundStreamID int64
	boundAt       time.Time

	// inflight 按「请求指定的线路 id」分键：sid=0 的自动请求共享一次抓取，
	// 明确切了线路的请求不被自动请求的结果顶掉。
	inflight map[int64]*manifestCall
}

// fresh 调用方必须持有 mu。
func (s *manifestSlot) fresh(now time.Time) bool {
	return len(s.body) > 0 && now.Sub(s.at) <= manifestTTL
}

// manifestSnapshot 是写响应时用的快照（不持锁）。
type manifestSnapshot struct {
	body     []byte
	base     *url.URL
	streamID int64
}

// manifestSlotFor 取频道对应的缓存槽。
//
// 频道很多时旧槽不会自己消失，所以偶尔清一次，避免长期运行后
// map 无限增长（每个槽最多留一份清单原文）。
func (a *API) manifestSlotFor(channelID int64) *manifestSlot {
	a.manMu.Lock()
	defer a.manMu.Unlock()
	if a.manSlots == nil {
		a.manSlots = make(map[int64]*manifestSlot)
	}
	if len(a.manSlots) > 512 {
		cutoff := time.Now().Add(-10 * time.Minute)
		for id, s := range a.manSlots {
			s.mu.Lock()
			stale := s.at.Before(cutoff) && len(s.inflight) == 0
			s.mu.Unlock()
			if stale {
				delete(a.manSlots, id)
			}
		}
	}
	if s, ok := a.manSlots[channelID]; ok {
		return s
	}
	s := &manifestSlot{}
	a.manSlots[channelID] = s
	return s
}

// cachedManifestStream 返回最近一次成功拉取清单时选中的线路。
func (a *API) cachedManifestStream(channelID int64) (int64, bool) {
	a.manMu.Lock()
	slot, ok := a.manSlots[channelID]
	a.manMu.Unlock()
	if !ok {
		return 0, false
	}
	now := time.Now()
	slot.mu.Lock()
	defer slot.mu.Unlock()
	if slot.fresh(now) {
		return slot.streamID, true
	}
	if slot.boundStreamID > 0 && now.Sub(slot.boundAt) <= manifestStreamBindTTL {
		return slot.boundStreamID, true
	}
	return 0, false
}

// writeManifest 把缓存的清单原文改写成经过本服务代理的地址。
func (a *API) writeManifest(w http.ResponseWriter, m manifestSnapshot, channelID int64, dk string) {
	base := m.base
	if base == nil {
		base = &url.URL{}
	}
	lines := strings.Split(string(m.body), "\n")
	out := make([]string, 0, len(lines))
	for _, line := range lines {
		trimmed := strings.TrimSpace(line)
		if trimmed == "" {
			out = append(out, line)
			continue
		}
		if strings.HasPrefix(trimmed, "#") {
			// 处理 #EXT-X-KEY / #EXT-X-MAP 里的 URI
			out = append(out, rewriteURIAttrForStream(trimmed, base, a, channelID, dk, m.streamID, 0))
			continue
		}
		// 分片或子清单
		u, err := base.Parse(trimmed)
		if err != nil {
			out = append(out, line)
			continue
		}
		out = append(out, a.segmentURLForStream(u.String(), channelID, dk, m.streamID, 0, maxManifestDepth))
	}
	w.Header().Set("Content-Type", "application/vnd.apple.mpegurl")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("Access-Control-Allow-Origin", "*")
	_, _ = io.WriteString(w, strings.Join(out, "\n"))
}
