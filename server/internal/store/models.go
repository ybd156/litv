package store

import (
	"encoding/json"
	"strings"
)

// 本文件只放数据模型，不放查询逻辑（查询见 repo_*.go）。

// User 对应飞牛账号（来自网关注入的 X-Trim-* 头）。
type User struct {
	ID        int64  `json:"id"`
	FnosUID   string `json:"fnos_uid"`
	Username  string `json:"username"`
	IsAdmin   bool   `json:"is_admin"`
	CreatedAt int64  `json:"created_at"`
	LastSeen  int64  `json:"last_seen"`
}

// Source 是一个订阅源。
type Source struct {
	ID          int64  `json:"id"`
	Name        string `json:"name"`
	Type        string `json:"type"`
	URL         string `json:"url"`
	Enabled     bool   `json:"enabled"`
	LastFetchAt int64  `json:"last_fetch_at"`
	LastError   string `json:"last_error"`
	// ChannelCount 是**库里**属于这个源的频道数（含已缺失的）。
	//
	// 它会等于"删源时会一并删掉的频道数"——破坏性操作的确认文案必须用这个数，
	// 不能用"本次解析条数"（那是 ParsedCount，两者在对齐语义下必然分叉）。
	ChannelCount int   `json:"channel_count"`
	CreatedAt    int64 `json:"created_at"`

	// RefreshIntervalMin 是自动刷新间隔（分钟），0 = 只手动刷新。
	// 定时器在 cmd/litvd 里，每分钟查一次「到期的源」。
	RefreshIntervalMin int `json:"refresh_interval_min"`

	// ParsedCount 是上一次解析拿到的条目数（上游说有多个台）。
	ParsedCount int `json:"parsed_count"`

	// LastResultJSON 是上一次刷新的结果（ImportStats 的 JSON 快照）。
	//
	// 放库里而不是只放内存：管理台刷新页面、甚至服务重启之后，
	// 用户问的"上游到底更新了吗"仍然要有答案。
	LastResultJSON string `json:"last_result_json"`

	// UserAgent 这个源专属的 UA。
	//
	// 很多源站会校验 UA：不带就返回 403 或者给个空列表。
	// 全局 UA 只能覆盖一种情况，所以按源配，导入时写进每条线路的 headers_json，
	// 之后不管是服务端代理还是客户端直连，都带这个 UA。
	UserAgent string `json:"user_agent"`

	// ProxyMode 决定这个源的播放链路要不要经服务端。三种取值：
	//
	//	""         不处理。play 把上游地址原样给客户端，客户端直连源站。
	//	"handshake" 只反代首地址。play 把播放列表地址换成 /px/{enc}，
	//	           服务端带正确 UA 去取清单；清单里的分片地址由客户端
	//	           解析后**直连 CDN**（/px/ 只代理被签名的那一个 URL）。
	//	           适合"清单那一跳被运营商按 SNI 阻断、分片 CDN 没问题"的源，
	//	           NAS 只承担清单流量。
	//	"full"     整个链路都经服务端。play 直接返回 /live/{id}/index.m3u8，
	//	           清单与分片全部由服务端取回转发，源站流量与带宽全落在 NAS 上。
	//	           适合"清单和分片都被阻断"或"客户端拿不到分片 CDN"的源。
	//
	// 早先只有 ProxyEnabled 一个布尔位，把 handshake 与 full 混成一件事，
	// 界面上写"流量全走服务端"而实际只反代了首地址——描述不准，已纠正。
	ProxyMode string `json:"proxy_mode"`

	// ProxyEnabled 是 ProxyMode 的兼容视图，等价于 ProxyMode == "handshake"。
	// 保留它是为了让老管理台/老客户端仍能读到一个布尔值；
	// 新代码只认 ProxyMode。
	ProxyEnabled bool `json:"proxy_enabled"`
}

// 源级播放链路模式。见 Source.ProxyMode 的说明。
const (
	// ProxyModeOff 不处理，客户端直连上游。
	ProxyModeOff = ""
	// ProxyModeHandshake 只反代播放列表首地址，分片由客户端直连 CDN。
	ProxyModeHandshake = "handshake"
	// ProxyModeFull 清单与分片全部经服务端转发。
	ProxyModeFull = "full"
)

// normalizeProxyMode 把库里的原始值收敛成三种合法取值。
// 老库只有 proxy_enabled 布尔位，它对应 handshake，不是 full。
func normalizeProxyMode(mode string, legacyEnabled bool) string {
	switch mode {
	case ProxyModeHandshake, ProxyModeFull:
		return mode
	}
	if legacyEnabled {
		return ProxyModeHandshake
	}
	return ProxyModeOff
}

// effectiveProxyMode 用于写入：ProxyMode 优先，其次回落到旧的布尔位。
// 这样老管理台只发 proxy_enabled 时行为不变。
func effectiveProxyMode(v Source) string {
	return normalizeProxyMode(v.ProxyMode, v.ProxyEnabled)
}

// Channel 是编排后的频道。
type Channel struct {
	ID        int64  `json:"id"`
	Number    int    `json:"number"`
	Name      string `json:"name"`
	Group     string `json:"group"`
	Logo      string `json:"logo"`
	TvgID     string `json:"tvg_id"`
	EpgID     string `json:"epg_id"`
	Enabled   bool   `json:"enabled"`
	Sort      int    `json:"sort"`
	SourceID  int64  `json:"source_id"`
	StreamCnt int    `json:"stream_count"`
	CreatedAt int64  `json:"created_at"`

	// MissingSince 是「上游已不再提供这个频道」的时间（Unix 秒，0 = 仍然存在）。
	//
	// 对外暴露给管理台：频道列表要能标出「上游已移除」，
	// 否则用户只会看到"台少了"，不知道为什么。
	MissingSince int64 `json:"missing_since"`

	// PendingURL 只在「解析结果 → 入库」之间传递首条线路地址，不对外暴露。
	PendingURL string `json:"-"`
}

// Stream 是频道的一条线路。
type Stream struct {
	ID          int64  `json:"id"`
	ChannelID   int64  `json:"channel_id"`
	URL         string `json:"url"`
	Quality     string `json:"quality"`
	Priority    int    `json:"priority"`
	HeadersJSON string `json:"headers_json"`
	Health      int    `json:"health"`
	LatencyMs   int    `json:"latency_ms"`
	LastCheck   int64  `json:"last_check"`
}

// Headers 把 headers_json 解成 map（解析失败返回空 map，不报错）。
//
// 目前主要用来带 User-Agent：源站校验 UA 时，导入阶段就写进 headers_json，
// 之后不管是服务端代理还是客户端直连，都从这里取。
func (v Stream) Headers() map[string]string {
	out := map[string]string{}
	if v.HeadersJSON == "" || v.HeadersJSON == "{}" {
		return out
	}
	_ = json.Unmarshal([]byte(v.HeadersJSON), &out)
	return out
}

// UserAgent 返回这条线路该用的 UA（没有则返回空，调用方回落到全局配置）。
func (v Stream) UserAgent() string {
	for k, val := range v.Headers() {
		if strings.EqualFold(k, "User-Agent") {
			return val
		}
	}
	return ""
}

// Device 是一台终端。
type Device struct {
	ID         int64  `json:"id"`
	DeviceKey  string `json:"device_key"`
	Name       string `json:"name"`
	Platform   string `json:"platform"`
	Model      string `json:"model"`
	Status     string `json:"status"`
	ConfigJSON string `json:"config_json"`
	// ConfigVersion 单调递增，每次改设备配置 +1（R17）。
	// 终端心跳里比对它，发现变大就重新拉 bootstrap 应用新配置。
	// 不能用 BoundAt 顶替：那是绑定时间，改配置时不会变。
	ConfigVersion int64 `json:"config_version"`
	BoundAt       int64 `json:"bound_at"`
	LastSeen      int64 `json:"last_seen"`
	CreatedAt     int64 `json:"created_at"`
	// IP 最近一次上报/心跳时的客户端地址（仅用于显示，不参与鉴权）。
	IP string `json:"ip"`
	// AppVersion 客户端上报的版本号（如 0.1.8），便于排查"装的是哪版"。
	AppVersion string `json:"app_version"`
}

// EPGSource 是节目单来源。
type EPGSource struct {
	ID      int64  `json:"id"`
	Name    string `json:"name"`
	URL     string `json:"url"`
	Enabled bool   `json:"enabled"`
	// Priority 越大越优先。同一 xmltv_id 出现在多个源时，高优先级源覆盖低优先级。
	Priority int `json:"priority"`
	// UserAgent / Referer 部分 EPG 站有防盗链，拉取时要带。
	UserAgent string `json:"user_agent"`
	Referer   string `json:"referer"`
	// Kind: url = 远程拉取；file = 本地上传的 XMLTV（URL 字段存文件路径）
	Kind string `json:"kind"`
	// LastSync 上次**成功**同步的时间。失败时不动它，
	// 否则界面上「上次刷新」会在失败后照样显示成刚刷新过。
	LastSync int64 `json:"last_sync"`
	// LastAttempt 上次**尝试**同步的时间（不论成败）。
	LastAttempt int64  `json:"last_attempt"`
	LastError   string `json:"last_error"`
	// FailStreak 连续失败次数（成功后清零）。用于"连续失败 N 次告警"。
	FailStreak int `json:"fail_streak"`
}

// EPGChannel 是 XMLTV 里的频道。
type EPGChannel struct {
	ID          int64  `json:"id"`
	SourceID    int64  `json:"source_id"`
	XmltvID     string `json:"xmltv_id"`
	DisplayName string `json:"display_name"`
	Icon        string `json:"icon"`
}

// EPGProgram 是一个节目。
type EPGProgram struct {
	ID           int64  `json:"id"`
	EpgChannelID int64  `json:"epg_channel_id"`
	StartAt      int64  `json:"start_at"`
	EndAt        int64  `json:"end_at"`
	Title        string `json:"title"`
	Description  string `json:"description"`
	Category     string `json:"category"`
}
