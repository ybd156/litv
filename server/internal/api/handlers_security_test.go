package api

import (
	"net/http"
	"strings"
	"testing"
)

// TestRegisterRejectsOversizedDeviceKey 回归审计 #9：device_key 长度上限，
// 超长/带控制字符的 key 在 HTTP 边界直接 400，不进哈希/写库。
func TestRegisterRejectsOversizedDeviceKey(t *testing.T) {
	a, _ := newTestAPI(t)

	key := strings.Repeat("a", 257)
	rec := rawRequest(t, a, http.MethodPost, "/api/v1/device/register", map[string]any{
		"device_key": key,
		"name":       "测试终端",
		"platform":   "android",
	}, false)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("超长 device_key 应返回 400，得到 %d %s", rec.Code, rec.Body.String())
	}

	rec = rawRequest(t, a, http.MethodPost, "/api/v1/device/register", map[string]any{
		"device_key": "abc\ndef",
		"name":       "测试终端",
		"platform":   "android",
	}, false)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("含换行的 device_key 应返回 400，得到 %d %s", rec.Code, rec.Body.String())
	}
}

// TestRandomCodeUsesFullDigitRange 确认绑定码是 n 位数字，且不是常量/时间退化。
func TestRandomCodeUsesFullDigitRange(t *testing.T) {
	seen := map[string]bool{}
	for i := 0; i < 200; i++ {
		code, err := randomCode(6)
		if err != nil {
			t.Fatalf("randomCode 失败: %v", err)
		}
		if len(code) != 6 {
			t.Fatalf("长度不对: %q", code)
		}
		for _, c := range code {
			if c < '0' || c > '9' {
				t.Fatalf("非数字字符: %q", code)
			}
		}
		seen[code] = true
	}
	// 6 位数字空间 1e6，200 次抽样几乎不可能只出现极少数值
	if len(seen) < 150 {
		t.Fatalf("绑定码重复率异常，疑似熵源退化: 200 次只得到 %d 个不同值", len(seen))
	}
}
