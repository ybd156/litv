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
			}
		}
	}()
}
