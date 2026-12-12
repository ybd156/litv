// Package logring 把 slog 的输出同时留一份在内存里，给管理台的「日志」页读取。
//
// 为什么不用读容器 stdout：litvd 跑在容器里，进程自己看不到 docker 的日志文件
// （那是 dockerd 写的，路径和权限都不归应用管）。所以只能在自己写日志的地方留一份。
//
// 容量固定、超出丢最旧的：这是排障用的近期视图，不是审计存储。
// 真正的审计有 audit_logs 表，两者不要混。
package logring

import (
	"context"
	"fmt"
	"log/slog"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Entry 是一条日志。属性拼成 "k=v k=v" 的字符串而不是 map：
// 前端只拿来显示和搜索，不需要结构化字段，map 会让快照体积翻几倍。
type Entry struct {
	Time  int64  `json:"time"`
	Level string `json:"level"`
	Msg   string `json:"msg"`
	Attrs string `json:"attrs"`
}

// Ring 是定长的环形缓冲。
type Ring struct {
	mu      sync.RWMutex
	buf     []Entry
	next    int
	filled  int
	dropped atomic.Int64
}

// New 建一个容量为 size 的环。size <= 0 时用 2000。
func New(size int) *Ring {
	if size <= 0 {
		size = 2000
	}
	return &Ring{buf: make([]Entry, size)}
}

// Len 是当前存了多少条。
func (r *Ring) Len() int {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.filled
}

// Dropped 是被覆盖掉的旧条数（前端提示"更早的已经滚掉了"）。
func (r *Ring) Dropped() int64 { return r.dropped.Load() }

// Add 直接写入一条，跳过 slog 管线。
//
// 给测试用，也给将来"应用自己往日志页推一条提示"留的口子。
// 走 slog 的话要先构造 Record，那套 API 在测试里很难写对时间戳。
func (r *Ring) Add(level slog.Level, msg, attrs string) {
	r.add(Entry{Time: time.Now().Unix(), Level: levelName(level), Msg: msg, Attrs: attrs})
}

func (r *Ring) add(e Entry) {
	r.mu.Lock()
	if r.filled == len(r.buf) {
		r.dropped.Add(1)
	}
	r.buf[r.next] = e
	r.next = (r.next + 1) % len(r.buf)
	if r.filled < len(r.buf) {
		r.filled++
	}
	r.mu.Unlock()
}

// Query 是快照过滤条件。
type Query struct {
	// Level 是下限：只返回比它更严重的（"INFO" 返回全部，"WARN" 只返回 WARN/ERROR）。
	Level string
	// Q 是子串搜索，大小写不敏感，同时匹配消息和属性。
	Q string
	// Limit 是返回条数上限，最新的在最后。
	Limit int
}

// Snapshot 返回满足条件的最近 limit 条，按时间从旧到新。
func (r *Ring) Snapshot(q Query) []Entry {
	minLevel := levelValue(q.Level)
	needle := strings.ToLower(strings.TrimSpace(q.Q))

	r.mu.RLock()
	n := r.filled
	out := make([]Entry, 0, n)
	// 从最旧的一条开始读：filled < cap 时起点是 0，满了就是 next。
	start := 0
	if r.filled == len(r.buf) {
		start = r.next
	}
	for i := 0; i < n; i++ {
		e := r.buf[(start+i)%len(r.buf)]
		if levelValue(e.Level) < minLevel {
			continue
		}
		if needle != "" && !strings.Contains(strings.ToLower(e.Msg+" "+e.Attrs), needle) {
			continue
		}
		out = append(out, e)
	}
	r.mu.RUnlock()

	if q.Limit > 0 && len(out) > q.Limit {
		out = out[len(out)-q.Limit:]
	}
	return out
}

func levelValue(s string) int {
	switch strings.ToUpper(strings.TrimSpace(s)) {
	case "DEBUG":
		return -4
	case "WARN", "WARNING":
		return 4
	case "ERROR":
		return 8
	}
	return 0
}

func levelName(l slog.Level) string {
	switch {
	case l >= slog.LevelError:
		return "ERROR"
	case l >= slog.LevelWarn:
		return "WARN"
	case l <= slog.LevelDebug:
		return "DEBUG"
	}
	return "INFO"
}

// toEntry 把 slog.Record 拍平。
func toEntry(rec slog.Record) Entry {
	var b strings.Builder
	rec.Attrs(func(a slog.Attr) bool {
		if a.Key == "" {
			return true
		}
		if b.Len() > 0 {
			b.WriteByte(' ')
		}
		b.WriteString(a.Key)
		b.WriteByte('=')
		b.WriteString(fmt.Sprint(a.Value.Any()))
		return true
	})
	t := rec.Time
	if t.IsZero() {
		t = time.Now()
	}
	return Entry{
		Time:  t.Unix(),
		Level: levelName(rec.Level),
		Msg:   rec.Message,
		Attrs: b.String(),
	}
}

// Tee 把每条记录既交给原来的 handler（写 stdout），也塞进环里。
type Tee struct {
	base slog.Handler
	ring *Ring
}

// NewTee 组合两个 handler。base 为 nil 时只写环。
func NewTee(base slog.Handler, ring *Ring) *Tee { return &Tee{base: base, ring: ring} }

func (t *Tee) Enabled(ctx context.Context, l slog.Level) bool {
	if t.base != nil {
		return t.base.Enabled(ctx, l)
	}
	return true
}

func (t *Tee) Handle(ctx context.Context, rec slog.Record) error {
	t.ring.add(toEntry(rec))
	if t.base != nil {
		return t.base.Handle(ctx, rec)
	}
	return nil
}

// WithAttrs / WithGroup 保持 base 的语义；环里存的是拍平后的记录，
// 所以这里不需要把 attrs 也挂到环上（Handle 收到的 record 已经带上了）。
func (t *Tee) WithAttrs(attrs []slog.Attr) slog.Handler {
	if t.base == nil {
		return t
	}
	return &Tee{base: t.base.WithAttrs(attrs), ring: t.ring}
}

func (t *Tee) WithGroup(name string) slog.Handler {
	if t.base == nil {
		return t
	}
	return &Tee{base: t.base.WithGroup(name), ring: t.ring}
}
