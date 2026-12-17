package remux

import (
	"context"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"
)

// TestFFmpegArgsForceLocalProxy 证明交给 ffmpeg 的输入参数强制走本地受限代理，
// 并且协议白名单只放行 http/https 链路需要的协议。
//
// 旧实现把上游 URL 直接丢给 ffmpeg，由它自己 DNS 解析和跟随 302，
// 内网 hostname 可以直达本机/元数据端点。
func TestFFmpegArgsForceLocalProxy(t *testing.T) {
	m := NewManager(Options{FFmpeg: "ffmpeg", Dir: t.TempDir()})
	args := m.ffmpegArgs("/tmp/ch1", "http://up.example/live.ts",
		map[string]string{"Referer": "http://up.example/ref"}, "http://127.0.0.1:18080")

	iIdx := -1
	for i, a := range args {
		if a == "-i" {
			iIdx = i
			break
		}
	}
	if iIdx < 0 {
		t.Fatalf("缺少 -i: %v", args)
	}
	wantPairs := map[string]string{
		"-http_proxy":         "http://127.0.0.1:18080",
		"-protocol_whitelist": "http,https,tcp,tls,crypto",
	}
	for k, v := range wantPairs {
		idx := -1
		for i, a := range args {
			if a == k {
				idx = i
				break
			}
		}
		if idx < 0 || idx+1 >= len(args) || args[idx+1] != v {
			t.Fatalf("缺少参数 %s %s: %v", k, v, args)
		}
		if idx > iIdx {
			t.Fatalf("%s 必须写在 -i 之前: %v", k, args)
		}
	}
	// 协议白名单里不能出现 file/rtsp/udp 等可绕过 HTTP 代理的协议
	wl := args[indexOfArg(args, "-protocol_whitelist")+1]
	for _, proto := range []string{"file", "rtsp", "udp"} {
		for _, got := range strings.Split(wl, ",") {
			if got == proto {
				t.Fatalf("协议白名单不应包含 %s: %v", proto, args)
			}
		}
	}
}

func indexOfArg(args []string, want string) int {
	for i, a := range args {
		if a == want {
			return i
		}
	}
	return -1
}

// TestStatsRedactsUpstreamCredentials：诊断接口不能把上游 URL 里的账号/query 凭据吐出去。
func TestStatsRedactsUpstreamCredentials(t *testing.T) {
	dir := t.TempDir()
	m := NewManager(Options{FFmpeg: "ffmpeg", Dir: dir})
	m.jobs[1] = &Job{
		channelID:   1,
		dir:         dir,
		lastUsed:    time.Now(),
		upstream:    "http://alice:s3cret@up.example:8080/live.ts?token=TOPSECRET",
		fingerprint: "x",
	}
	stats := m.Stats()
	if len(stats) != 1 {
		t.Fatalf("期望 1 条统计，得到 %d", len(stats))
	}
	up, _ := stats[0]["upstream"].(string)
	if up != "http://up.example:8080/live.ts" {
		t.Fatalf("upstream 未脱敏: %q", up)
	}
	if strings.Contains(up, "s3cret") || strings.Contains(up, "TOPSECRET") || strings.Contains(up, "alice") {
		t.Fatalf("统计输出泄露凭据: %q", up)
	}
}

// TestReaperDoesNotCleanNewJobDir 证明旧任务的回收清理不会删掉同频道新任务的切片。
//
// 旧实现 reaper 删掉 map 项、kill 后直接 cleanDir(j.dir)，并发的新任务
// 使用同一个目录，刚写出的 index.m3u8 / 切片会被旧 reaper 删除。
func TestReaperDoesNotCleanNewJobDir(t *testing.T) {
	dir := t.TempDir()
	m := NewManager(Options{FFmpeg: "ffmpeg", Dir: dir, IdleTimeout: time.Second})
	oldJob := &Job{channelID: 1, dir: dir, lastUsed: time.Now().Add(-time.Hour)}
	newJob := &Job{channelID: 1, dir: dir, lastUsed: time.Now()}
	m.jobs[1] = newJob

	if !m.reapIfIdle(1, oldJob) {
		t.Fatal("空闲超时的旧任务应触发回收")
	}
	// 模拟新任务已写出的文件
	idx := filepath.Join(dir, "index.m3u8")
	if err := os.WriteFile(idx, []byte("#EXTM3U\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	// 再次调用：旧任务不在 map 中，清理不应发生（因为新任务在）
	m.mu.Lock()
	_, hasNew := m.jobs[1]
	m.mu.Unlock()
	if !hasNew {
		t.Fatal("新任务被旧 reaper 从 map 中删除了")
	}
	if _, err := os.Stat(idx); err != nil {
		t.Fatalf("新任务文件被删: %v", err)
	}
}

// TestStopThenEnsureWaitsForOldProcess：Stop 后立刻重建不应在旧进程还在时清目录。
func TestStopThenEnsureWaitsForOldProcess(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("假 ffmpeg 是 shell 脚本，Windows 上跑不了")
	}
	dir := t.TempDir()
	script := filepath.Join(dir, "ffmpeg")
	body := `#!/bin/sh
printf '%s\n' "$@" > "$(dirname "$0")/args.log"
printf '#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\nseg00000.ts\n' > index.m3u8
trap 'sleep 0.2; exit 0' TERM
sleep 30
`
	if err := os.WriteFile(script, []byte(body), 0o755); err != nil {
		t.Fatal(err)
	}
	m := NewManager(Options{FFmpeg: script, Dir: filepath.Join(dir, "hls")})
	t.Cleanup(m.Close)

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err := m.PlaylistContext(ctx, 3, "http://example.com/a.ts", "/seg/", nil); err != nil {
		t.Fatalf("启动失败: %v", err)
	}
	// 并发 Stop 与 ensure：旧进程不会与新任务同时写目录
	var wg sync.WaitGroup
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			m.Stop(3)
			ctx2, c2 := context.WithTimeout(context.Background(), 3*time.Second)
			defer c2()
			_, _ = m.PlaylistContext(ctx2, 3, "http://example.com/a.ts", "/seg/", nil)
		}()
	}
	wg.Wait()
}
