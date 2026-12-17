// Package headerfilter 清洗来自不可信源配置（导入的 m3u 等）的请求头。
//
// 这些头会被转发给第三方上游。逐跳头会破坏请求语义；身份头
// （Authorization / Cookie / X-Trim-* / X-Litv-*）属于本服务或其网关，
// 绝不能随上游请求泄露出去；值里的 CR/LF/NUL 可造成头注入。
package headerfilter

import "strings"

var blocked = map[string]bool{
	"connection":          true,
	"host":                true,
	"content-length":      true,
	"transfer-encoding":   true,
	"upgrade":             true,
	"proxy-connection":    true,
	"proxy-authorization": true,
	"te":                  true,
	"trailer":             true,
	"keep-alive":          true,
	"authorization":       true,
	"cookie":              true,
	"set-cookie":          true,
}

// Sanitize 返回清洗后的头副本；没有可用头时返回 nil。
func Sanitize(raw map[string]string) map[string]string {
	if len(raw) == 0 {
		return nil
	}
	out := make(map[string]string, len(raw))
	for k, v := range raw {
		lk := strings.ToLower(strings.TrimSpace(k))
		if lk == "" || blocked[lk] || strings.HasPrefix(lk, "x-trim-") || strings.HasPrefix(lk, "x-litv-") {
			continue
		}
		// 值里不允许换行/空字节：防止把用户可控内容注入成额外的头（CRLF 注入）。
		if strings.ContainsAny(v, "\r\n\x00") {
			continue
		}
		out[k] = strings.TrimSpace(v)
	}
	if len(out) == 0 {
		return nil
	}
	return out
}
