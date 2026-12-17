package timeshift

import (
	"log/slog"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"sync"
	"sync/atomic"
	"time"
)

// Manager 管理所有频道的时移缓冲。
//
// 生命周期：频道第一次被观看时创建 Ring，之后一直保留（环形覆盖最旧的段）。
//
// 空闲回收是必须的：Ring 会一直持有打开的文件句柄（当前段），
// 频道越多占用的 fd 越多；用户把几百个台点一遍就可能在 NAS 上耗尽 fd。
// 所以「超过 idleReapAfter 没有任何读写」的 Ring 会被关掉并删除文件。
// 重新观看时按需重建即可，用户最多失去这个台的旧回看。
type Manager struct {
	dir     string
	opt     Options
	enabled bool

	mu    sync.Mutex
	rings map[int64]*ringEntry

	stopOnce sync.Once
	stop     chan struct{}
}

// NewManager 创建。dir 为空或 enabled=false 时整个功能降级为 no-op。
func NewManager(dir string, enabled bool, opt Options) *Manager {
	m := &Manager{
		dir:     dir,
		opt:     opt,
		enabled: enabled,
		rings:   make(map[int64]*ringEntry),
		stop:    make(chan struct{}),
	}
	if m.Enabled() {
		// Ring 的段索引只在内存里，重启后旧文件永远不会再被引用。
		// 不在这里清掉的话，每次重启都会给 NAS 多留一整份"幽灵"录制。
		cleanStaleSegments(dir)
		go m.reapLoop()
	}
	return m
}

// ringEntry 是带引用计数的 Ring 登记项。
//
// 为什么需要引用计数：reap 从表里摘掉空闲 Ring 后会 Cleanup（关闭句柄、
// 删除切片）。若此时正好有 Write / Open / Span 已经拿到 *Ring 还没用完，
// 旧实现会把正在使用的 Ring 直接关掉/删文件（新 Ring 随后在同名目录重建，
// 形成「刚创建就被清」或「写入报已关闭」的竞态）。
// 现在 reap 只标记 dead 并移出表，最后一个使用者 release 时才真正 Cleanup。
type ringEntry struct {
	r       *Ring
	refs    int
	dead    bool
	cleaned bool
}

// idleReapAfter 是时移缓冲的空闲回收阈值。
//
// 30 分钟：足够覆盖「换台看了一会儿再回来」，又不会让几百个频道
// 的打开文件句柄一直挂着。
const idleReapAfter = 30 * time.Minute

func (m *Manager) reapLoop() {
	t := time.NewTicker(time.Minute)
	defer t.Stop()
	for {
		select {
		case <-m.stop:
			return
		case <-t.C:
			m.reap(time.Now())
		}
	}
}

// reap 关掉并删除空闲超过 idleReapAfter 的 Ring。
func (m *Manager) reap(now time.Time) {
	m.mu.Lock()
	var dead []*Ring
	for id, e := range m.rings {
		if now.Sub(e.r.LastUsed()) > idleReapAfter {
			delete(m.rings, id)
			e.dead = true
			if e.refs == 0 && !e.cleaned {
				e.cleaned = true
				dead = append(dead, e.r)
			}
		}
	}
	m.mu.Unlock()

	for _, r := range dead {
		slog.Info("时移缓冲空闲回收", "channel", r.channelID)
		r.Cleanup()
	}
}

// Enabled 是否开启。
func (m *Manager) Enabled() bool { return m != nil && m.enabled && m.dir != "" }

// Write 把扇出层读到的字节写进时移缓冲。
//
// 调用方是 stream 包里的**每频道 tee 写协程**（见 stream/tee.go），
// 不在上游读取循环里，所以这里的同步磁盘写不会拖慢播放。
//
// 仍然遵守原来的三条：
//   - 不加全局锁，只在需要创建 Ring 时短暂加锁
//   - 单频道内部由 Ring 自己的锁保证并发安全
//   - 写失败只记一次日志，不影响播放（时移是锦上添花，不能拖累主链路）
func (m *Manager) Write(channelID int64, p []byte) {
	if !m.Enabled() {
		return
	}
	e, release := m.acquire(channelID)
	if e == nil {
		return
	}
	defer release()
	r := e.r
	start := time.Now()
	n, err := r.Write(p)
	// 单次写盘明显变慢：说明磁盘（或 NAS 的共享目录）在拖后腿。
	// 这条日志是「回看有缺口 / tee 丢块」的根因证据，限频 30 秒一条。
	if d := time.Since(start); d > slowWriteThreshold {
		now := time.Now().Unix()
		if last := slowWriteWarnAt.Load(); now-last >= 30 && slowWriteWarnAt.CompareAndSwap(last, now) {
			slog.Warn("时移写盘变慢（不影响直播，但回看会有缺口）",
				"channel", channelID, "ms", d.Milliseconds(), "bytes", n)
		}
	}
	if err != nil {
		slog.Debug("时移写入失败", "channel", channelID, "err", err)
	}
}

// slowWriteThreshold 单次写盘超过这个时长就认为磁盘在拖后腿。
const slowWriteThreshold = 200 * time.Millisecond

// slowWriteWarnAt 上一次打印「写盘变慢」的 Unix 秒（全局限频，不用 map 计数）。
var slowWriteWarnAt atomic.Int64

// acquire 取一个带引用的 Ring；调用方用完必须调用 release。
func (m *Manager) acquire(channelID int64) (*ringEntry, func()) {
	m.mu.Lock()
	if e, ok := m.rings[channelID]; ok {
		e.refs++
		m.mu.Unlock()
		return e, func() { m.release(channelID, e) }
	}
	m.mu.Unlock()

	// 创建是慢操作，放锁外做，避免阻塞其它频道的热路径
	dir := filepath.Join(m.dir, channelDirName(channelID))
	r, err := NewRing(channelID, dir, m.opt)
	if err != nil {
		slog.Warn("创建时移缓冲失败", "channel", channelID, "err", err)
		return nil, func() {}
	}

	m.mu.Lock()
	if exist, ok := m.rings[channelID]; ok {
		exist.refs++
		m.mu.Unlock()
		r.Close()
		return exist, func() { m.release(channelID, exist) }
	}
	e := &ringEntry{r: r, refs: 1}
	m.rings[channelID] = e
	m.mu.Unlock()
	return e, func() { m.release(channelID, e) }
}

func (m *Manager) release(channelID int64, e *ringEntry) {
	var clean *Ring
	m.mu.Lock()
	e.refs--
	if e.dead && e.refs == 0 && !e.cleaned {
		e.cleaned = true
		clean = e.r
	}
	m.mu.Unlock()
	if clean != nil {
		clean.Cleanup()
	}
}

// ring 保留给包内测试/诊断使用：返回当前 Ring（不加长期引用）。
func (m *Manager) ring(channelID int64) *Ring {
	e, release := m.acquire(channelID)
	if e == nil {
		return nil
	}
	release()
	return e.r
}

// Open 打开某频道「距今 back 秒」的回看流。
func (m *Manager) Open(channelID int64, backSeconds int) (*Reader, error) {
	e, release := m.acquire(channelID)
	if e == nil {
		return nil, errNotAvailable
	}
	defer release()
	return e.r.Open(backSeconds)
}

// SpanSeconds 返回某频道当前可回看多久。
func (m *Manager) SpanSeconds(channelID int64) int {
	if !m.Enabled() {
		return 0
	}
	e, release := m.acquire(channelID)
	if e == nil {
		return 0
	}
	defer release()
	return e.r.SpanSeconds()
}

// Close 关闭全部缓冲（服务退出时）。
func (m *Manager) Close() {
	if m == nil {
		return
	}
	m.stopOnce.Do(func() { close(m.stop) })
	m.mu.Lock()
	rings := make([]*Ring, 0, len(m.rings))
	for _, e := range m.rings {
		e.dead = true
		if e.refs == 0 && !e.cleaned {
			e.cleaned = true
			rings = append(rings, e.r)
		}
	}
	m.rings = map[int64]*ringEntry{}
	m.mu.Unlock()
	for _, r := range rings {
		r.Close()
	}
}

// cleanStaleSegments 删除上次运行留下的时移文件。
//
// 只删我们自己命名的 <chN>/chN-<nano>.ts，其它文件一律不碰：
// timeshift.dir 是可配置的，用户可能把它指到已有目录里。
func cleanStaleSegments(root string) {
	entries, err := os.ReadDir(root)
	if err != nil {
		return // 首次启动还没有目录，正常
	}
	dirRe := regexp.MustCompile(`^ch\d+$`)
	fileRe := regexp.MustCompile(`^ch\d+-\d+\.ts$`)
	removed := 0
	for _, e := range entries {
		if !e.IsDir() || !dirRe.MatchString(e.Name()) {
			continue
		}
		dir := filepath.Join(root, e.Name())
		files, err := os.ReadDir(dir)
		if err != nil {
			continue
		}
		for _, f := range files {
			if f.IsDir() || !fileRe.MatchString(f.Name()) {
				continue
			}
			if err := os.Remove(filepath.Join(dir, f.Name())); err == nil {
				removed++
			}
		}
	}
	if removed > 0 {
		slog.Info("清理上次运行遗留的时移文件", "count", removed)
	}
}

// errNotAvailable 表示该频道还没有时移缓冲。
var errNotAvailable = errString("该频道暂无可回看内容（需要先观看一会儿）")

type errString string

func (e errString) Error() string { return string(e) }

// channelDirName 把频道 ID 变成目录名。
func channelDirName(id int64) string {
	// 直接用十进制 ID 就够，避免引入哈希依赖
	return "ch" + strconv.FormatInt(id, 10)
}
