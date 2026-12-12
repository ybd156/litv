package api

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/litv/litv/server/internal/store"
)

// logoCacheState 是「批量缓存台标」的进度快照。
//
// 放内存而不是放库：进度只对本次进程有意义，重启后"没跑完"等于"没跑过"，
// 让用户再点一次就行；写库还会在 SQLite 上多一堆小写事务。
type logoCacheState struct {
	mu       sync.Mutex
	running  bool
	total    int
	done     int
	cached   int
	failed   int
	skipped  int
	started  int64
	finished int64
	lastErr  string
}

const (
	// logoCachePageSize 是扫频道表的分页粒度。
	// 500 足够大（一次扫完几百个台），又不至于把一整张表读进内存。
	logoCachePageSize = 500

	// logoCacheTimeout 是整批任务的总时长上限。
	// 单张图 SaveFromURL 自己有 15s 超时，这里的上限只防"卡住不结束"。
	logoCacheTimeout = 60 * time.Minute
)

// isRemoteLogo 判断 logo 是否还是外链。
//
// 只有 http(s):// 开头的才需要下载；`/logo/{id}` 已经本地化，空串是源里没写。
func isRemoteLogo(v string) bool {
	v = strings.TrimSpace(v)
	return strings.HasPrefix(v, "http://") || strings.HasPrefix(v, "https://")
}

// startLogoCache 触发一次批量缓存（异步 + 单飞）。
//
// 契约：立刻 202 + {"status":"running"}；进度去 GET /api/v1/logos/cache 读。
// 为什么必须异步：几百张图，每张最多 15 秒，同步 handler 必然超时；
// 用户连点几次还会叠加几个任务互相抢台标目录。
func (a *API) startLogoCache(w http.ResponseWriter, r *http.Request) {
	if a.logos == nil {
		fail(w, http.StatusServiceUnavailable, 5001, "台标存储未初始化")
		return
	}
	st := &a.logoCache
	st.mu.Lock()
	if st.running {
		st.mu.Unlock()
		fail(w, http.StatusTooManyRequests, 2005, "台标缓存正在进行")
		return
	}
	st.running = true
	st.total, st.done, st.cached, st.failed, st.skipped = 0, 0, 0, 0, 0
	st.started = a.now().Unix()
	st.finished = 0
	st.lastErr = ""
	st.mu.Unlock()

	// 请求体可选：{"ids":[1,2,3]} 只缓存这些台，省略或空数组 = 全量。
	// 为什么要这个：台标页上用户通常只想补几个台的图，
	// 跑一次全量要重新扫几百张外链、还会把已有本地台标再下载一遍。
	ids := decodeLogoCacheIDs(r)

	go a.runLogoCache(r.Context(), ids)

	okStatus(w, http.StatusAccepted, map[string]any{"status": "running"})
}

// logoCacheProgress 返回进度。前端每 2 秒轮询到 running=false 为止。
func (a *API) logoCacheProgress(w http.ResponseWriter, r *http.Request) {
	st := &a.logoCache
	st.mu.Lock()
	defer st.mu.Unlock()
	ok(w, map[string]any{
		"running":  st.running,
		"total":    st.total,
		"done":     st.done,
		"cached":   st.cached,
		"failed":   st.failed,
		"skipped":  st.skipped,
		"started":  st.started,
		"finished": st.finished,
		"last_err": st.lastErr,
	})
}

// runLogoCache 是后台 worker。
//
// 关键顺序：**先把待办的频道列表扫完**，再逐个下载。
// 边扫边下的话，抓取期间频道表被刷新（源自动刷新/手动刷新）会让 total 变动，
// 前端进度条就会倒着走甚至超过 100%。
func (a *API) runLogoCache(reqCtx context.Context, ids []int64) {
	st := &a.logoCache
	defer func() {
		st.mu.Lock()
		st.running = false
		st.finished = a.now().Unix()
		st.mu.Unlock()
	}()

	// worker 不能继承请求的取消信号（handler 返回 202 后 r.Context() 立刻被取消），
	// 只保留 context 里的值，总时长由显式 Timeout 兜住。
	ctx, cancel := context.WithTimeout(context.WithoutCancel(reqCtx), logoCacheTimeout)
	defer cancel()

	var todo []store.Channel
	all := 0
	var offset int

	if len(ids) > 0 {
		chans, err := a.st.ChannelsByIDs(ctx, ids)
		if err != nil {
			st.mu.Lock()
			st.lastErr = err.Error()
			st.mu.Unlock()
			slog.Warn("台标缓存：按 id 读频道失败", "err", err, "ids", len(ids))
			return
		}
		all = len(chans)
		for _, c := range chans {
			if isRemoteLogo(c.Logo) {
				todo = append(todo, c)
			}
		}
		st.mu.Lock()
		st.total = len(todo)
		st.skipped = all - len(todo)
		st.mu.Unlock()
	} else {
		for {
			if ctx.Err() != nil {
				return
			}
			page, total, err := a.st.ListChannels(ctx, store.ChannelQuery{
				Offset: offset, Limit: logoCachePageSize,
				// 上游已移除的频道也要算进来：它们的 logo 可能已经被抓过，
				// 排除掉会让 skipped 的数字对不上，用户会以为漏了一批。
				IncludeMissing: true,
			})
			if err != nil {
				st.mu.Lock()
				st.lastErr = err.Error()
				st.mu.Unlock()
				slog.Warn("台标缓存：读频道失败", "err", err)
				return
			}
			all = total
			if len(page) == 0 {
				break
			}
			for _, c := range page {
				if isRemoteLogo(c.Logo) {
					todo = append(todo, c)
				}
			}
			offset += len(page)
			if len(page) < logoCachePageSize {
				break
			}
		}

		st.mu.Lock()
		st.total = len(todo)
		st.skipped = all - len(todo)
		st.mu.Unlock()
	}

	ua := a.conf().Stream.UserAgent
	for i, c := range todo {
		if ctx.Err() != nil {
			return
		}
		local, err := a.logos.SaveFromURL(ctx, c.ID, c.Logo, ua)
		if err != nil {
			st.mu.Lock()
			st.failed++
			st.lastErr = err.Error()
			st.done = i + 1
			st.mu.Unlock()
			continue
		}
		logo := local
		if err := a.st.PatchChannel(ctx, c.ID, store.ChannelPatch{Logo: &logo}); err != nil {
			st.mu.Lock()
			st.failed++
			st.lastErr = err.Error()
			st.done = i + 1
			st.mu.Unlock()
			continue
		}
		st.mu.Lock()
		st.cached++
		st.done = i + 1
		st.mu.Unlock()
	}

	st.mu.Lock()
	defer st.mu.Unlock()
	slog.Info("台标缓存完成",
		"total", st.total, "cached", st.cached, "failed", st.failed, "skipped", st.skipped)
}

// decodeLogoCacheIDs 读可选的 {"ids":[...]}，任何解析问题都当成"全量"。
//
// 宽容处理是有意的：这个参数只是缩小范围，解析失败时退回全量仍然是对的，
// 而报 400 会让前端一次拼错就完全用不了这个按钮。
func decodeLogoCacheIDs(r *http.Request) []int64 {
	if r.Body == nil {
		return nil
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if err != nil || len(bytes.TrimSpace(body)) == 0 {
		return nil
	}
	var req struct {
		IDs []int64 `json:"ids"`
	}
	if err := json.Unmarshal(body, &req); err != nil {
		slog.Warn("台标缓存：请求体解析失败，按全量执行", "err", err)
		return nil
	}
	out := make([]int64, 0, len(req.IDs))
	for _, id := range req.IDs {
		if id > 0 {
			out = append(out, id)
		}
	}
	return out
}

// backfillLogos 用其它源已有的台标，按规范化频道名补齐空台标。
//
// 典型场景：TXT 源是 `名称,地址` 两列，格式里根本没有台标字段，
// 而同一个台在 m3u 源里带 tvg-logo——把后者复用过来即可。
//
// 同步执行而不是异步：全库几百条，一次事务就完事；
// 开成后台任务反而要再造一套进度轮询，收益为零。
// 请求体可选 {"source_id":N}，省略或 0 表示全库。
func (a *API) backfillLogos(w http.ResponseWriter, r *http.Request) {
	var body struct {
		SourceID int64 `json:"source_id"`
		// Library=true 时，跨源继承之后还会去公共台标库按名探测一轮。
		// 默认关闭：探测要发几百个 HEAD，用户只想要"从别的源抄一下"时不该等这个。
		Library bool `json:"library"`
	}
	if r.Body != nil {
		raw, err := io.ReadAll(io.LimitReader(r.Body, 1<<16))
		if err == nil && len(bytes.TrimSpace(raw)) > 0 {
			if jerr := json.Unmarshal(raw, &body); jerr != nil {
				slog.Warn("台标补全：请求体解析失败，按全库执行", "err", jerr)
				body.SourceID = 0
			}
		}
	}
	if body.SourceID < 0 {
		body.SourceID = 0
	}

	st, err := a.st.BackfillLogos(r.Context(), body.SourceID)
	if err != nil {
		fail(w, http.StatusInternalServerError, 5001, "补全台标失败："+err.Error())
		return
	}

	resp := map[string]any{
		"scanned":        st.Scanned,
		"filled":         st.Filled,
		"unmatched":      st.Unmatched,
		"library_filled": 0,
	}
	if body.Library {
		resp["library_filled"] = a.backfillFromLibrary(r.Context(), body.SourceID)
	}
	slog.Info("台标补全完成", "source_id", body.SourceID, "scanned", st.Scanned,
		"filled", st.Filled, "unmatched", st.Unmatched, "library", body.Library)
	ok(w, resp)
}
