package api

import (
	"net/http"
	"strings"

	"github.com/litv/litv/server/internal/store"
)

// listLogoChannels 是「台标」页的清单接口：按台标状态筛频道。
//
// 为什么单独一个接口而不是复用 /api/v1/channels：
// 那个接口的语义是"管理频道"（启停、排序、改名），这里只需要台标四件事
// （有没有、在本地还是外链、缩略图地址、批量操作的目标 id）。
// 复用会让频道页的过滤参数和台标页的过滤参数互相污染，
// 也会让一次改动的回归面横跨两个页面。
func (a *API) listLogoChannels(w http.ResponseWriter, r *http.Request) {
	qv := r.URL.Query()

	filter := store.LogoFilter(strings.TrimSpace(qv.Get("filter")))
	switch filter {
	case store.LogoFilterRemote, store.LogoFilterLocal, store.LogoFilterNone:
	default:
		// 未指定或无法识别 → 全部。这里不报 400：
		// 前端默认请求就是不带 filter 的，报错会让"打开页面就失败"。
		filter = store.LogoFilterAll
	}

	limit := queryInt(r, "limit", 100)
	if limit <= 0 {
		limit = 100
	}
	if limit > 500 {
		limit = 500
	}
	offset := queryInt(r, "offset", 0)
	if offset < 0 {
		offset = 0
	}

	items, total, err := a.st.ListLogoChannels(r.Context(), filter, qv.Get("q"), limit, offset)
	if err != nil {
		fail(w, http.StatusInternalServerError, 5001, "读取台标清单失败")
		return
	}
	ok(w, map[string]any{
		"items":  items,
		"total":  total,
		"limit":  limit,
		"offset": offset,
		"filter": string(filter),
	})
}
