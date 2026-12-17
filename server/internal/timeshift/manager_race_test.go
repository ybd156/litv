package timeshift

import (
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

func countSegFiles(t *testing.T, dir string) int {
	t.Helper()
	ents, err := os.ReadDir(dir)
	if err != nil {
		return 0
	}
	n := 0
	for _, e := range ents {
		if !e.IsDir() && filepath.Ext(e.Name()) == ".ts" {
			n++
		}
	}
	return n
}

// TestReapDefersCleanupWhileRingInUse 证明：被 Write/Open/Span 持有引用的
// 旧 Ring 即使被 reap 摘掉登记，也不会在最后一个使用者 release 前删除文件。
//
// 旧实现 reap 摘表后立刻 Cleanup，正在使用该 Ring 的写入/读取会撞上
// 「录制已关闭」或文件突然消失；并在同目录重建时形成清理竞态。
func TestReapDefersCleanupWhileRingInUse(t *testing.T) {
	dir := t.TempDir()
	m := NewManager(dir, true, Options{SegmentBytes: 1024, MaxSegments: 2})
	t.Cleanup(m.Close)

	m.Write(4, []byte("hello"))
	chDir := filepath.Join(dir, channelDirName(4))
	if countSegFiles(t, chDir) == 0 {
		t.Fatal("写入后应有时移切片")
	}

	// 模拟一个正在进行的 Write/Open 持有引用
	e, release := m.acquire(4)
	if e == nil {
		t.Fatal("acquire 失败")
	}
	e.r.mu.Lock()
	e.r.lastUsed = time.Now().Add(-idleReapAfter - time.Minute)
	e.r.mu.Unlock()

	m.reap(time.Now())
	if _, ok := m.rings[4]; ok {
		t.Fatal("空闲 Ring 应从登记表移除")
	}
	if n := countSegFiles(t, chDir); n == 0 {
		t.Fatal("仍有使用者的 Ring 不应提前 Cleanup（文件被删）")
	}

	release()
	if n := countSegFiles(t, chDir); n != 0 {
		t.Fatalf("最后一个使用者释放后应清理切片，仍有 %d 个文件", n)
	}
}

// TestWriteOpenReapRace 在 -race 下验证 reap 与 Write/Open/Span 并发不竞态、
// 不出现「新 Ring 文件被旧 Cleanup 删光」。
func TestWriteOpenReapRace(t *testing.T) {
	dir := t.TempDir()
	m := NewManager(dir, true, Options{SegmentBytes: 512, MaxSegments: 2})
	t.Cleanup(m.Close)

	payload := make([]byte, 188*4)
	for i := range payload {
		payload[i] = 0x47
	}
	var wg sync.WaitGroup
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 200; j++ {
				m.Write(9, payload)
			}
		}()
	}
	wg.Add(1)
	go func() {
		defer wg.Done()
		for j := 0; j < 200; j++ {
			_, _ = m.Open(9, 5)
			_ = m.SpanSeconds(9)
			if e, ok := m.rings[9]; ok {
				e.r.mu.Lock()
				e.r.lastUsed = time.Now().Add(-idleReapAfter - time.Minute)
				e.r.mu.Unlock()
			}
			m.reap(time.Now())
		}
	}()
	wg.Wait()

	// 循环结束后还能正常写入并落到新 Ring
	m.Write(9, payload)
	chDir := filepath.Join(dir, channelDirName(9))
	if countSegFiles(t, chDir) == 0 {
		t.Fatal("并发回收后无法继续写入时移切片")
	}
}
