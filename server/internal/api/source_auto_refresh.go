package api

import (
	"context"
	"log/slog"
	"time"
)

const (
	// maxRefreshIntervalMin 是源自动刷新间隔的上限：一周。
	// 下限是 0（= 只手动），由入参校验负责。
	maxRefreshIntervalMin = 10080

	// sourceAutoRefreshTick 是扫描「到期源」的粒度。
	// 间隔本身以分钟计，再细没有意义；而一次源刷新要几十秒到几分钟，
	// 更快的节奏也追不上。
	sourceAutoRefreshTick = time.Minute

	// logoBackfillEvery 两次台标自动补全的最小间隔。
	// 比 24 小时短一点，避免 tick 相位漂移把它拖成「每两天一次」。
	logoBackfillEvery = 23 * time.Hour
)

// StartSourceAutoRefresh 启动源自动刷新循环。
//
// 规则：
//   - 每分钟查一次「enabled=1 且 refresh_interval_min>0 且到期」的源；
//   - **每次 tick 最多起一个**：refreshSem 容量为 1，同时起多个只会互相抢槽；
//     抢不到的那些下一分钟还会被查到（它们的 last_fetch_at 没变），不会漏。
//   - 走 startSourceRefresh 而不是直接起 worker：单飞与全局写槽都在那里，
//     手动刷新撞上自动刷新时会正常返回 busy，而不是两个写事务打架。
//
// 只在 cmd/litvd 启动时调一次；ctx 取消即退出。
func (a *API) StartSourceAutoRefresh(ctx context.Context) {
	go func() {
		t := time.NewTicker(sourceAutoRefreshTick)
		defer t.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-t.C:
				due, err := a.st.SourcesDueForRefresh(ctx, a.now().Unix())
				if err != nil {
					slog.Warn("源自动刷新：查到期源失败", "err", err)
					continue
				}
				for _, src := range due {
					if ctx.Err() != nil {
						return
					}
					started, busy := a.startSourceRefresh(ctx, src)
					if started {
						slog.Info("源自动刷新开始",
							"source", src.Name, "id", src.ID, "interval_min", src.RefreshIntervalMin)
					} else if busy {
						slog.Debug("源自动刷新：写槽被占用，下一分钟再试", "id", src.ID)
					}
					// 一轮只起一个：写槽只有一个，其余下一分钟再说
					break
				}
				// 台标补全挂在同一个循环上，不另起 goroutine：
				// 两者都吃网络和写槽，分开跑会在同一分钟一起开抢。
				a.maybeBackfillLogos(ctx)
			}
		}
	}()
}

// maybeBackfillLogos 由上面的循环每分钟调一次，到期才真正跑。
//
// 只给空台标去公共库按名探测（SetChannelLogoIfEmpty），
// 手动上传或缓存过的不会被覆盖；一轮最多探 logoLibraryMaxPerRun 个。
func (a *API) maybeBackfillLogos(ctx context.Context) {
	if !a.conf().Logo.AutoRefresh {
		return
	}
	now := time.Now()
	if !a.logoBackfillAt.IsZero() && now.Sub(a.logoBackfillAt) < logoBackfillEvery {
		return
	}
	a.logoBackfillAt = now
	if filled := a.backfillFromLibrary(ctx, 0); filled > 0 {
		slog.Info("台标自动补全完成", "filled", filled)
	}
}
