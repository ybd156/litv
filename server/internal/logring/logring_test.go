package logring

import (
	"context"
	"log/slog"
	"testing"
)

func TestRingKeepsNewestAndCountsDrops(t *testing.T) {
	r := New(2)
	for _, m := range []string{"a", "b", "c"} {
		r.Add(slog.LevelInfo, m, "")
	}
	if got := r.Len(); got != 2 {
		t.Fatalf("Len = %d, want 2", got)
	}
	if got := r.Dropped(); got != 1 {
		t.Fatalf("Dropped = %d, want 1", got)
	}
	items := r.Snapshot(Query{Limit: 10})
	if len(items) != 2 {
		t.Fatalf("Snapshot 长度 = %d, want 2", len(items))
	}
	// 环满了以后必须丢最旧的：留着的是 b、c。
	if items[0].Msg != "b" || items[1].Msg != "c" {
		t.Fatalf("保留的记录 = %q,%q, want b,c", items[0].Msg, items[1].Msg)
	}
}

func TestSnapshotFiltersByLevelAndKeyword(t *testing.T) {
	r := New(10)
	r.Add(slog.LevelInfo, "开始播放", "ch=1")
	r.Add(slog.LevelWarn, "切线路超时", "ch=2")
	r.Add(slog.LevelError, "取源失败", "ch=3")

	if got := r.Snapshot(Query{Level: "warn"}); len(got) != 2 {
		t.Fatalf("level=warn 条数 = %d, want 2（warn+error）", len(got))
	}
	if got := r.Snapshot(Query{Level: "error"}); len(got) != 1 || got[0].Msg != "取源失败" {
		t.Fatalf("level=error = %+v", got)
	}
	if got := r.Snapshot(Query{Q: "超时"}); len(got) != 1 || got[0].Msg != "切线路超时" {
		t.Fatalf("q=超时 = %+v", got)
	}
	// attrs 也要参与搜索：否则「按频道号查」就失效了。
	if got := r.Snapshot(Query{Q: "ch=3"}); len(got) != 1 || got[0].Msg != "取源失败" {
		t.Fatalf("q=ch=3 = %+v", got)
	}
}

func TestSnapshotLimitTakesMostRecent(t *testing.T) {
	r := New(10)
	for i := 0; i < 5; i++ {
		r.Add(slog.LevelInfo, "line", "")
	}
	got := r.Snapshot(Query{Limit: 2})
	if len(got) != 2 {
		t.Fatalf("Limit=2 返回 %d 条", len(got))
	}
	// 限制条数时给最近的，不是最早的。
	if got[0].Msg != "line" {
		t.Fatalf("意外的内容: %+v", got[0])
	}
}

func TestTeeWritesToBothHandlers(t *testing.T) {
	r := New(10)
	base := &captureHandler{}
	tee := NewTee(base, r)

	lg := slog.New(tee)
	lg.Info("hello", "k", "v")

	if len(base.records) != 1 {
		t.Fatalf("底层 handler 收到 %d 条, want 1", len(base.records))
	}
	items := r.Snapshot(Query{Limit: 10})
	if len(items) != 1 {
		t.Fatalf("环里 %d 条, want 1", len(items))
	}
	if items[0].Msg != "hello" || items[0].Attrs != "k=v" {
		t.Fatalf("环里内容 = %+v", items[0])
	}
}

// captureHandler 是最小的 slog.Handler，只数记录。
type captureHandler struct{ records []slog.Record }

func (c *captureHandler) Enabled(_ context.Context, _ slog.Level) bool { return true }
func (c *captureHandler) Handle(_ context.Context, r slog.Record) error {
	c.records = append(c.records, r)
	return nil
}
func (c *captureHandler) WithAttrs(_ []slog.Attr) slog.Handler { return c }
func (c *captureHandler) WithGroup(_ string) slog.Handler      { return c }
