package api

import (
	"context"
	"log/slog"
	"time"
)

const (
	// logoAutoRefreshFirstDelay 启动后多久跑第一次。
	// 不在启动瞬间跑：那时源刷新、探测、EPG 都在抢带宽，错开两分钟。
	logoAutoRefreshFirstDelay = 2 * time.Minute

	// logoAutoRefreshTick 循环检查间隔。
	logoAutoRefreshTick = 30 * time.Minute

	// logoAutoRefreshEvery 两次自动补全的最小间隔。
	// 比 24 小时短一点，避免因为 tick 相位漂移变成「每两天一次」。
	logoAutoRefreshEvery = 23 * time.Hour
)

// StartLogoAutoRefresh 起一个后台循环，每天给空台标补一次公共库。
//
// 为什么不用 cron：这里只需要「每天一次」，ticker + 时间差足够，
// 也不必引入 cron 解析（EPG 那个表达式已经因为写错报过 WARN）。
//
// 只填空台标（SetChannelLogoIfEmpty），手动上传或缓存过的不会被覆盖；
// 一轮最多探 logoLibraryMaxPerRun 个，超出的下一轮继续。
func (a *API) StartLogoAutoRefresh(ctx context.Context) {
	if !a.conf().Logo.AutoRefresh {
		return
	}
	go func() {
		select {
		case <-ctx.Done():
			return
		case <-time.After(logoAutoRefreshFirstDelay):
		}
		a.runLogoAutoRefresh(ctx)

		t := time.NewTicker(logoAutoRefreshTick)
		defer t.Stop()
		last := time.Now()
		for {
			select {
			case <-ctx.Done():
				return
			case <-t.C:
				// 配置可以在运行期被改（应用设置），每次都重新读
				if !a.conf().Logo.AutoRefresh {
					continue
				}
				if time.Since(last) < logoAutoRefreshEvery {
					continue
				}
				last = time.Now()
				a.runLogoAutoRefresh(ctx)
			}
		}
	}()
}

// runLogoAutoRefresh 跑一轮库补全并记日志。
func (a *API) runLogoAutoRefresh(ctx context.Context) {
	filled := a.backfillFromLibrary(ctx, 0)
	if filled > 0 {
		slog.Info("台标自动补全完成", "filled", filled)
	} else {
		slog.Debug("台标自动补全：这一轮没有新命中")
	}
}
