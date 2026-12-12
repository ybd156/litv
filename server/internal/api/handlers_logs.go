package api

import (
	"net/http"
	"strconv"
	"strings"

	"github.com/litv/litv/server/internal/logring"
)

// logsSnapshot 返回内存日志环里最近的记录。
//
// 为什么不给 SSE：日志页的典型用法是"打开看一眼、翻一下"，2 秒轮询足够，
// 而且轮询能让用户在断线后自动恢复，不用自己处理 EventSource 的重连与
// 代理缓冲（飞牛网关会缓冲流式响应，SSE 在那后面经常攒着不出来）。
func (a *API) logsSnapshot(w http.ResponseWriter, r *http.Request) {
	qv := r.URL.Query()
	limit := 500
	if s := qv.Get("limit"); s != "" {
		if n, err := strconv.Atoi(s); err == nil {
			limit = n
		}
	}
	// 上限 2000 而不是跟随环容量：一次把 3000 条塞给浏览器，
	// 序列化和渲染都拖，用户也看不完。
	if limit <= 0 {
		limit = 200
	}
	if limit > 2000 {
		limit = 2000
	}

	if a.logRing == nil {
		ok(w, map[string]any{"items": []logring.Entry{}, "dropped": 0, "total": 0})
		return
	}

	items := a.logRing.Snapshot(logring.Query{
		Level: strings.TrimSpace(qv.Get("level")),
		Q:     strings.TrimSpace(qv.Get("q")),
		Limit: limit,
	})
	ok(w, map[string]any{
		"items":   items,
		"dropped": a.logRing.Dropped(),
		"total":   a.logRing.Len(),
	})
}
