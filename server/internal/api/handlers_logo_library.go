package api

import (
	"context"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/litv/litv/server/internal/store"
)

// logoLibraryBase 是公共台标库的地址模板，`%s` 处填 percent-encode 后的频道名。
//
// 为什么是这个库：项目自带 m3u 源里已有 64 个台标来自它
// （`https://cdn.jsdelivr.net/gh/mursor1985/epg/logo/<频道名>.png`），
// 所以它是**既有的事实来源**，不是本轮新引入的外部依赖。
//
// 用 var 而不是 const：测试要把它指向 httptest，否则单测会去打公网。
var logoLibraryBase = "https://cdn.jsdelivr.net/gh/mursor1985/epg/logo/%s.png"

const (
	// logoLibraryWorkers 并发探测数。jsdelivr 是 CDN，6 路足够快又不会触发限流。
	logoLibraryWorkers = 6

	// logoLibraryTimeout 单张图探测上限。探测只发 HEAD，正常几十毫秒。
	logoLibraryTimeout = 8 * time.Second

	// logoLibraryMaxPerRun 一次最多探测多少个台。
	// 兜住"源里几千个台全没台标"的情况：全探一遍要几分钟，
	// 同步接口会超时；剩下的下次再点一次就行。
	logoLibraryMaxPerRun = 600
)

// probeLibraryLogo 探测公共库里有没有这个台的图，有就返回完整地址。
//
// 只认 200 + `image/*`：jsdelivr 找不到文件时返回 404 且 Content-Type 是
// text/plain，把那个地址写进库会让电视显示裂图，比没有台标更难看。
func (a *API) probeLibraryLogo(ctx context.Context, name string) string {
	name = strings.TrimSpace(name)
	if name == "" {
		return ""
	}
	u := fmt.Sprintf(logoLibraryBase, url.PathEscape(name))

	reqCtx, cancel := context.WithTimeout(ctx, logoLibraryTimeout)
	defer cancel()

	req, err := http.NewRequestWithContext(reqCtx, http.MethodHead, u, nil)
	if err != nil {
		return ""
	}
	res, err := a.proxyClientHTTP.Do(req)
	if err != nil {
		return ""
	}
	defer func() { _ = res.Body.Close() }()

	if res.StatusCode != http.StatusOK {
		return ""
	}
	if ct := strings.ToLower(res.Header.Get("Content-Type")); !strings.HasPrefix(ct, "image/") {
		return ""
	}
	return u
}

// backfillFromLibrary 对仍为空台标的频道逐个探测公共台标库，命中就写回去。
//
// 返回补上的条数。sourceID > 0 时只处理该源。
// 这里的写入用 SetChannelLogoIfEmpty，和跨源继承一样**绝不覆盖**已有值。
func (a *API) backfillFromLibrary(ctx context.Context, sourceID int64) int {
	items, _, err := a.st.ListLogoChannels(ctx, store.LogoFilterNone, "", logoLibraryMaxPerRun, 0)
	if err != nil {
		slog.Warn("台标库补全：取空台标列表失败", "err", err)
		return 0
	}

	todo := make([]store.LogoItem, 0, len(items))
	for _, it := range items {
		if sourceID > 0 && it.SourceID != sourceID {
			continue
		}
		todo = append(todo, it)
	}
	if len(todo) == 0 {
		return 0
	}

	var (
		mu     sync.Mutex
		filled int
		wg     sync.WaitGroup
	)
	sem := make(chan struct{}, logoLibraryWorkers)

	for _, it := range todo {
		wg.Add(1)
		go func(it store.LogoItem) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()

			u := a.probeLibraryLogo(ctx, it.Name)
			if u == "" {
				return
			}
			ok, serr := a.st.SetChannelLogoIfEmpty(ctx, it.ChannelID, u)
			if serr != nil || !ok {
				return
			}
			mu.Lock()
			filled++
			mu.Unlock()
		}(it)
	}
	wg.Wait()

	slog.Info("台标库补全完成", "source_id", sourceID, "checked", len(todo), "filled", filled)
	return filled
}
