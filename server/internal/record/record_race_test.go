package record

import (
	"context"
	"path/filepath"
	"testing"
	"time"

	"github.com/litv/litv/server/internal/store"
)

func openRecordTestStore(t *testing.T) *store.Store {
	t.Helper()
	st, err := store.Open(filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatalf("打开测试库失败: %v", err)
	}
	t.Cleanup(func() { _ = st.Close() })
	return st
}

// TestDueRecordingsOnlyReturnsStarted 证明调度查询只取到点的任务：
// 大量未来预约不会占满 limit 把到点任务饿死，也不扫无关行。
func TestDueRecordingsOnlyReturnsStarted(t *testing.T) {
	st := openRecordTestStore(t)
	ctx := context.Background()
	now := time.Now().Unix()
	// 先塞满 60 条未来预约
	for i := 0; i < 60; i++ {
		if _, err := st.CreateRecording(ctx, store.Recording{
			ChannelID: int64(i + 100), Name: "future", StartAt: now + 3600, EndAt: now + 7200,
		}); err != nil {
			t.Fatal(err)
		}
	}
	dueID, err := st.CreateRecording(ctx, store.Recording{
		ChannelID: 1, Name: "due", StartAt: now - 5, EndAt: now + 60,
	})
	if err != nil {
		t.Fatal(err)
	}
	list, err := st.DueRecordings(ctx, now, 50)
	if err != nil {
		t.Fatal(err)
	}
	if len(list) != 1 || list[0].ID != dueID {
		t.Fatalf("应只返回到点的 %d，得到 %+v", dueID, list)
	}
}

// TestStopCancelsScheduledRecording：手工停止未来预约录制要改成 canceled，
// 否则下一轮 tick 会照常把它拉起来。
func TestStopCancelsScheduledRecording(t *testing.T) {
	st := openRecordTestStore(t)
	ctx := context.Background()
	now := time.Now().Unix()
	id, err := st.CreateRecording(ctx, store.Recording{
		ChannelID: 1, Name: "future", StartAt: now + 3600, EndAt: now + 7200,
	})
	if err != nil {
		t.Fatal(err)
	}
	m := NewManager(st, Options{FFmpeg: "ffmpeg", Dir: t.TempDir()})
	m.Stop(id)
	rec, err := st.GetRecording(ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	if rec.Status != "canceled" {
		t.Fatalf("已停止的预约录制状态应为 canceled，得到 %q", rec.Status)
	}
}

// TestFinishRunDoesNotOverwriteCanceled：Stop 已把状态改成 canceled 后，
// Wait 收尾不得把它改回 finished/failed（审计的 Stop 与 Wait 回写竞态）。
func TestFinishRunDoesNotOverwriteCanceled(t *testing.T) {
	st := openRecordTestStore(t)
	ctx := context.Background()
	now := time.Now().Unix()
	id, err := st.CreateRecording(ctx, store.Recording{
		ChannelID: 1, Name: "rec", StartAt: now, EndAt: now + 60,
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := st.UpdateRecording(ctx, id, "recording", "/tmp/rec.ts", 0); err != nil {
		t.Fatal(err)
	}
	m := NewManager(st, Options{FFmpeg: "ffmpeg", Dir: t.TempDir()})
	run := &recordRun{done: make(chan struct{})}
	m.runs[id] = run

	m.Stop(id)
	// 模拟进程随后退出触发 Wait 收尾
	m.finishRun(id, run, nil, filepath.Join(t.TempDir(), "rec.ts"))

	rec, err := st.GetRecording(ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	if rec.Status != "canceled" {
		t.Fatalf("Wait 收尾把 canceled 覆盖成了 %q", rec.Status)
	}
	m.mu.Lock()
	_, still := m.runs[id]
	m.mu.Unlock()
	if still {
		t.Fatal("收尾后应删除 runs 登记")
	}
}

// TestFinishRunOnlyRemovesOwnRegistration：旧进程的 Wait 不能删除同 id 新进程的登记。
func TestFinishRunOnlyRemovesOwnRegistration(t *testing.T) {
	st := openRecordTestStore(t)
	ctx := context.Background()
	now := time.Now().Unix()
	id, err := st.CreateRecording(ctx, store.Recording{
		ChannelID: 1, Name: "rec", StartAt: now, EndAt: now + 60,
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := st.UpdateRecording(ctx, id, "recording", "", 0); err != nil {
		t.Fatal(err)
	}
	m := NewManager(st, Options{FFmpeg: "ffmpeg", Dir: t.TempDir()})
	oldRun := &recordRun{done: make(chan struct{})}
	newRun := &recordRun{done: make(chan struct{})}
	m.runs[id] = newRun

	m.finishRun(id, oldRun, nil, filepath.Join(t.TempDir(), "rec.ts"))

	m.mu.Lock()
	cur := m.runs[id]
	m.mu.Unlock()
	if cur != newRun {
		t.Fatal("旧 Wait 删除了新进程的登记")
	}
}
