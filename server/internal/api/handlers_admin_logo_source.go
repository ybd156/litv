package api

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"strings"

	"github.com/litv/litv/server/internal/store"
)

const (
	// maxLogoSources 最多配几个台标源。探测是按优先级串行试模板的，
	// 配太多会让「哪个库都没有」的台等很久。
	maxLogoSources = 20

	// maxLogoSourceURLLen 单个模板长度上限，防手滑粘进一大段。
	maxLogoSourceURLLen = 512
)

// normalizeLogoSource 校验并归一化一条台标源。
// 返回的第二个值非空表示校验失败的原因。
func normalizeLogoSource(v store.LogoSource) (store.LogoSource, string) {
	v.Name = strings.TrimSpace(v.Name)
	v.URLTemplate = strings.TrimSpace(v.URLTemplate)
	if v.Name == "" {
		return v, "名称不能为空"
	}
	if len([]rune(v.Name)) > 40 {
		return v, "名称最多 40 个字"
	}
	if v.URLTemplate == "" {
		return v, "地址模板不能为空"
	}
	if len(v.URLTemplate) > maxLogoSourceURLLen {
		return v, "地址模板太长"
	}
	lower := strings.ToLower(v.URLTemplate)
	if !strings.HasPrefix(lower, "http://") && !strings.HasPrefix(lower, "https://") {
		return v, "地址模板必须以 http:// 或 https:// 开头"
	}
	// %s 是频道名的占位符。没有它，所有频道都会探测到同一个地址，
	// 结果是全库台标变成同一张图——比没有更糟，所以直接拒。
	if !strings.Contains(v.URLTemplate, "%s") {
		return v, "地址模板里必须有 %s（频道名的位置）"
	}
	if v.Priority < 0 || v.Priority > 100 {
		return v, "优先级必须在 0~100 之间"
	}
	return v, ""
}

// listLogoSources 列出全部台标源（含停用的），按优先级排序。
func (a *API) listLogoSources(w http.ResponseWriter, r *http.Request) {
	items, err := a.st.ListLogoSources(r.Context())
	if err != nil {
		fail(w, http.StatusInternalServerError, 5001, err.Error())
		return
	}
	okStatus(w, http.StatusOK, map[string]any{"items": items, "total": len(items)})
}

func (a *API) createLogoSource(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Name        string `json:"name"`
		URLTemplate string `json:"url_template"`
		Enabled     *bool  `json:"enabled"`
		Priority    int    `json:"priority"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		fail(w, http.StatusBadRequest, 1001, "参数错误: "+err.Error())
		return
	}

	n, err := a.st.CountLogoSources(r.Context())
	if err != nil {
		fail(w, http.StatusInternalServerError, 5001, err.Error())
		return
	}
	if n >= maxLogoSources {
		fail(w, http.StatusBadRequest, 1001, fmt.Sprintf("最多 %d 个台标源", maxLogoSources))
		return
	}

	v := store.LogoSource{
		Name:        body.Name,
		URLTemplate: body.URLTemplate,
		Enabled:     body.Enabled == nil || *body.Enabled,
		Priority:    body.Priority,
	}
	v, msg := normalizeLogoSource(v)
	if msg != "" {
		fail(w, http.StatusBadRequest, 1001, msg)
		return
	}

	id, err := a.st.CreateLogoSource(r.Context(), v)
	if err != nil {
		fail(w, http.StatusInternalServerError, 5001, err.Error())
		return
	}
	okStatus(w, http.StatusOK, map[string]any{"id": id})
}

func (a *API) updateLogoSource(w http.ResponseWriter, r *http.Request) {
	id, ok := pathID(r, "id")
	if !ok {
		fail(w, http.StatusBadRequest, 1001, "台标源 id 非法")
		return
	}
	var body struct {
		Name        string `json:"name"`
		URLTemplate string `json:"url_template"`
		Enabled     *bool  `json:"enabled"`
		Priority    int    `json:"priority"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		fail(w, http.StatusBadRequest, 1001, "参数错误: "+err.Error())
		return
	}

	cur, err := a.st.GetLogoSource(r.Context(), id)
	if err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			fail(w, http.StatusNotFound, 3001, "台标源不存在")
			return
		}
		fail(w, http.StatusInternalServerError, 5001, err.Error())
		return
	}

	cur.Name = body.Name
	cur.URLTemplate = body.URLTemplate
	if body.Enabled != nil {
		cur.Enabled = *body.Enabled
	}
	cur.Priority = body.Priority

	cur, msg := normalizeLogoSource(cur)
	if msg != "" {
		fail(w, http.StatusBadRequest, 1001, msg)
		return
	}

	if err := a.st.UpdateLogoSource(r.Context(), cur); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			fail(w, http.StatusNotFound, 3001, "台标源不存在")
			return
		}
		fail(w, http.StatusInternalServerError, 5001, err.Error())
		return
	}
	okStatus(w, http.StatusOK, map[string]any{"id": cur.ID})
}

func (a *API) deleteLogoSource(w http.ResponseWriter, r *http.Request) {
	id, ok := pathID(r, "id")
	if !ok {
		fail(w, http.StatusBadRequest, 1001, "台标源 id 非法")
		return
	}
	if err := a.st.DeleteLogoSource(r.Context(), id); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			fail(w, http.StatusNotFound, 3001, "台标源不存在")
			return
		}
		fail(w, http.StatusInternalServerError, 5001, err.Error())
		return
	}
	okStatus(w, http.StatusOK, map[string]any{"id": id})
}

// SeedLogoSources 首次启动时把内置库写成台标源记录。
//
// 只在表为空时做一次。用户把内置源删光了也不该被"复活"——
// 那是他的选择，不是缺数据。
func (a *API) SeedLogoSources(ctx context.Context) {
	n, err := a.st.CountLogoSources(ctx)
	if err != nil || n > 0 {
		return
	}
	seeds := a.conf().Logo.LibraryURLs
	if len(seeds) == 0 {
		seeds = defaultLogoLibraryURLs
	}
	for i, tpl := range seeds {
		_, err := a.st.CreateLogoSource(ctx, store.LogoSource{
			Name:        logoSourceNameFor(tpl, i),
			URLTemplate: tpl,
			Enabled:     true,
			Priority:    len(seeds) - i,
		})
		if err != nil {
			slog.Warn("台标源种子写入失败", "url", tpl, "err", err)
		}
	}
	slog.Info("台标源已初始化", "count", len(seeds))
}

// logoSourceNameFor 给内置模板起个能看懂的名字。
func logoSourceNameFor(tpl string, i int) string {
	// %s 不是合法的百分号转义，直接 Parse 会报 invalid URL escape，
	// 于是每条种子都会退化成「内置 N」——先换成普通占位再解析。
	u, err := url.Parse(strings.ReplaceAll(tpl, "%s", "NAME"))
	if err == nil {
		switch {
		case strings.Contains(u.Path, "CCSH/IPTV") && strings.Contains(u.Path, "/-NAME"):
			return "CCSH 央视（带横线）"
		case strings.Contains(u.Path, "CCSH/IPTV"):
			return "CCSH 通用"
		case strings.Contains(u.Path, "mursor1985"):
			return "mursor1985"
		case u.Host != "":
			return u.Host
		}
	}
	return fmt.Sprintf("内置 %d", i+1)
}
