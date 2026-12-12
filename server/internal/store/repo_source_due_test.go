package store

import (
	"context"
	"testing"
)

// TestSourcesDueForRefresh 锁住「谁该被自动刷新」的边界。
//
// 三条必须成立：
//   - interval=0 的源永远不参与（用户只想要手动刷新时，后台不许自己抓）；
//   - 间隔内刚抓过的不算到期（否则每分钟都在刷，源站会封）；
//   - 超期的、以及从没抓过的（last_fetch_at=0）必须到期。
func TestSourcesDueForRefresh(t *testing.T) {
	st := openTestStore(t)
	ctx := context.Background()
	now := int64(1_700_000_000)

	create := func(name string, enabled bool, interval int) int64 {
		t.Helper()
		id, err := st.CreateSource(ctx, Source{
			Name: name, Type: "m3u", URL: "http://example/" + name + ".m3u",
			Enabled: enabled, RefreshIntervalMin: interval,
		})
		if err != nil {
			t.Fatalf("建源 %s 失败: %v", name, err)
		}
		return id
	}

	manual := create("manual", true, 0)
	fresh := create("fresh", true, 60)
	stale := create("stale", true, 60)
	never := create("never", true, 1440)
	disabled := create("disabled", false, 60)

	// 直接用 SQL 造 last_fetch_at：MarkSourceFetched 只会写「现在」
	for id, at := range map[int64]int64{fresh: now - 60, stale: now - 3600} {
		if _, err := st.db.ExecContext(ctx,
			`UPDATE sources SET last_fetch_at=? WHERE id=?`, at, id); err != nil {
			t.Fatalf("改 last_fetch_at 失败: %v", err)
		}
	}

	due, err := st.SourcesDueForRefresh(ctx, now)
	if err != nil {
		t.Fatal(err)
	}
	got := map[int64]bool{}
	for _, s := range due {
		got[s.ID] = true
	}

	if got[manual] {
		t.Error("interval=0 的源不该被自动刷新")
	}
	if got[fresh] {
		t.Error("60 秒前抓过、间隔 60 分钟的源不该到期")
	}
	if got[disabled] {
		t.Error("停用的源不该被自动刷新")
	}
	if !got[stale] {
		t.Error("一小时前抓过、间隔 60 分钟的源必须到期")
	}
	if !got[never] {
		t.Error("last_fetch_at=0 的源必须立刻到期")
	}
}
