package api

import (
	"context"
	"log/slog"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/litv/litv/server/internal/store"
)

// defaultLogoLibraryURLs 内置的公共台标库，配置里 `logo.library_urls` 为空时用它。
//
// 两个来源，顺序有讲究：
//   - CCSH/IPTV 的 logo 目录有 1000+ 张，文件名就是频道名，覆盖央视、卫视、
//     地方台；其中央视那批历史命名带 `-` 前缀（`-CCTV1.png`），所以两个模板都试。
//   - mursor1985/epg 是项目自带 m3u 源一直在用的那个，放后面兜底。
//
// 用 var 而不是 const：测试要把它指向 httptest，否则单测会去打公网。
var defaultLogoLibraryURLs = []string{
	"https://cdn.jsdelivr.net/gh/CCSH/IPTV@main/logo/%s.png",
	"https://cdn.jsdelivr.net/gh/CCSH/IPTV@main/logo/-%s.png",
	"https://cdn.jsdelivr.net/gh/mursor1985/epg/logo/%s.png",
}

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

// probeLibraryLogo 按优先级顺序探测各台标源，返回第一个命中的完整地址。
//
// srcs 由调用方在循环外取一次：一个源里几百个台，每个台都查一次表
// 没必要，而且补全期间改了台标源也不该中途换顺序。
func (a *API) probeLibraryLogo(ctx context.Context, srcs []store.LogoSource, name string) string {
	name = strings.TrimSpace(name)
	if name == "" {
		return ""
	}
	esc := url.PathEscape(name)
	for _, src := range srcs {
		u := strings.ReplaceAll(src.URLTemplate, "%s", esc)
		if a.probeLogoURL(ctx, u) != "" {
			a.st.BumpLogoSourceHit(ctx, src.ID)
			return u
		}
	}
	return ""
}

// probeLogoURL 探测单个地址是不是一张图。
//
// 只认 200 + `image/*`：jsdelivr 找不到文件时会返回 200 的纯文本
// （"Couldn't find ..."）而不是 404，只判状态码就会把文本地址写进库，
// 电视上表现为裂图——比没有台标更难看，也更难查。
func (a *API) probeLogoURL(ctx context.Context, u string) string {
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

	srcs, err := a.st.LogoSourcesEnabled(ctx)
	if err != nil {
		slog.Warn("台标库补全：取台标源失败", "err", err)
		return 0
	}
	if len(srcs) == 0 {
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

			u := a.probeLibraryLogo(ctx, srcs, it.Name)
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
