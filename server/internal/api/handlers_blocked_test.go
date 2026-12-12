package api

import (
	"encoding/json"
	"net/http"
	"net/url"
	"testing"
)

// blockedResp 保留 data 的原始 JSON，用来断言「空清单是 [] 还是 null」——
// 解成 []string 之后两者都是长度 0，看不出区别，而这正是 bug 所在。
type blockedResp struct {
	Code int                        `json:"code"`
	Msg  string                     `json:"msg"`
	Data map[string]json.RawMessage `json:"data"`
}

func blockedData(t *testing.T, a *API) blockedResp {
	t.Helper()
	rec := adminRequest(t, a, http.MethodGet, "/api/v1/blocked", nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("GET /api/v1/blocked status=%d body=%s", rec.Code, rec.Body.String())
	}
	var out blockedResp
	if err := json.Unmarshal(rec.Body.Bytes(), &out); err != nil {
		t.Fatalf("解析响应失败: %v body=%s", err, rec.Body.String())
	}
	if out.Code != 0 {
		t.Fatalf("code=%d msg=%s body=%s", out.Code, out.Msg, rec.Body.String())
	}
	return out
}

// TestBlockedInfoEmptyListsAreArrays 回归：清单为空时 groups / channels 必须是 []。
//
// 修复前这里编出的是 null（blocklist.List 的零值字段是 nil slice）。前端
// BlockedView 的 `data.groups.length` 于是抛 TypeError，而异常发生在渲染阶段：
// loading 已被 useAsyncData 的 finally 置回 false，但整块渲染失败、DOM 不更新，
// 用户看到的是「屏蔽页一直转圈」。
func TestBlockedInfoEmptyListsAreArrays(t *testing.T) {
	a, _ := newTestAPI(t)

	out := blockedData(t, a)
	for _, key := range []string{"groups", "channels"} {
		raw, ok := out.Data[key]
		if !ok {
			t.Fatalf("响应里缺 %s 字段：%s", key, out.Data)
		}
		if string(raw) != "[]" {
			t.Errorf("%s 应该是 []（前端要 .length），实际 %s", key, raw)
		}
	}
}

// TestBlockedRemoveAcceptsQueryParams 回归：DELETE 的 {kind,value} 走查询参数。
//
// 管理台 removeBlocked 用的是 http.del('blocked', {kind,value})，参数拼在
// query string 上（edge Worker 的 adminDelBlocked 也是从 URL 取的）。服务端只读
// JSON 请求体时，界面上点「解除屏蔽」永远返回 400/1001。
func TestBlockedRemoveAcceptsQueryParams(t *testing.T) {
	a, _ := newTestAPI(t)

	// 加：管理台的 addBlocked 走 JSON 请求体。
	if rec := adminRequest(t, a, http.MethodPost, "/api/v1/blocked",
		map[string]any{"kind": "group", "value": "购物"}); rec.Code != http.StatusOK {
		t.Fatalf("加屏蔽失败：status=%d body=%s", rec.Code, rec.Body.String())
	}
	if got := string(blockedData(t, a).Data["groups"]); got != `["购物"]` {
		t.Fatalf("加屏蔽后 groups 期望 [\"购物\"]，实际 %s", got)
	}

	// 解：前端真实形态 —— 参数在 query 上，没有请求体。
	path := "/api/v1/blocked?" + url.Values{"kind": {"group"}, "value": {"购物"}}.Encode()
	rec := adminRequest(t, a, http.MethodDelete, path, nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("解除屏蔽失败：status=%d body=%s", rec.Code, rec.Body.String())
	}
	if got := string(blockedData(t, a).Data["groups"]); got != "[]" {
		t.Errorf("解除后 groups 期望 []，实际 %s", got)
	}
}

// TestBlockedRemoveRejectsUnknownKind 确认查询参数路径同样校验 kind，
// 不是「只要带了 query 就放行」。
func TestBlockedRemoveRejectsUnknownKind(t *testing.T) {
	a, _ := newTestAPI(t)

	path := "/api/v1/blocked?" + url.Values{"kind": {"channel2"}, "value": {"x"}}.Encode()
	rec := adminRequest(t, a, http.MethodDelete, path, nil)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("非法 kind 期望 400，实际 status=%d body=%s", rec.Code, rec.Body.String())
	}
}
