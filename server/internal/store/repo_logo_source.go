package store

import (
	"context"
	"database/sql"
	"fmt"
)

// LogoSource 是一个台标源：把频道名套进 URL 模板就能取到台标图。
//
// 和 Source 的区别：Source 拉的是频道清单（要增量对齐、要维护线路），
// 台标源只提供「名字 → 图片地址」的映射，没有清单、没有线路，
// 所以字段少得多——但**管理方式一样**：界面里增删改、开关、排序。
//
// URLTemplate 里的 %s 会被 percent-encode 后的频道名替换。
type LogoSource struct {
	ID          int64  `json:"id"`
	Name        string `json:"name"`
	URLTemplate string `json:"url_template"`
	Enabled     bool   `json:"enabled"`
	Priority    int    `json:"priority"`
	LastUsedAt  int64  `json:"last_used_at"`
	HitCount    int    `json:"hit_count"`
	CreatedAt   int64  `json:"created_at"`
}

const logoSourceCols = `id, name, url_template, enabled, priority, last_used_at, hit_count, created_at`

func scanLogoSource(sc interface{ Scan(...any) error }) (LogoSource, error) {
	var (
		v  LogoSource
		en int
	)
	if err := sc.Scan(&v.ID, &v.Name, &v.URLTemplate, &en,
		&v.Priority, &v.LastUsedAt, &v.HitCount, &v.CreatedAt); err != nil {
		return LogoSource{}, err
	}
	v.Enabled = en != 0
	return v, nil
}

// ListLogoSources 返回全部台标源，按 priority 从高到低、同级按 id。
// 顺序即探测顺序：优先级高的先试，命中就停。
func (s *Store) ListLogoSources(ctx context.Context) ([]LogoSource, error) {
	rows, err := s.db.QueryContext(ctx,
		`SELECT `+logoSourceCols+` FROM logo_sources ORDER BY priority DESC, id ASC`)
	if err != nil {
		return nil, fmt.Errorf("查询台标源失败: %w", err)
	}
	defer func() { _ = rows.Close() }()

	out := make([]LogoSource, 0, 8)
	for rows.Next() {
		v, err := scanLogoSource(rows)
		if err != nil {
			return nil, fmt.Errorf("读取台标源失败: %w", err)
		}
		out = append(out, v)
	}
	return out, rows.Err()
}

// LogoSourcesEnabled 只返回启用的，供探测用。
func (s *Store) LogoSourcesEnabled(ctx context.Context) ([]LogoSource, error) {
	rows, err := s.db.QueryContext(ctx,
		`SELECT `+logoSourceCols+` FROM logo_sources WHERE enabled=1 ORDER BY priority DESC, id ASC`)
	if err != nil {
		return nil, fmt.Errorf("查询启用的台标源失败: %w", err)
	}
	defer func() { _ = rows.Close() }()

	out := make([]LogoSource, 0, 8)
	for rows.Next() {
		v, err := scanLogoSource(rows)
		if err != nil {
			return nil, fmt.Errorf("读取台标源失败: %w", err)
		}
		out = append(out, v)
	}
	return out, rows.Err()
}

func (s *Store) GetLogoSource(ctx context.Context, id int64) (LogoSource, error) {
	row := s.db.QueryRowContext(ctx,
		`SELECT `+logoSourceCols+` FROM logo_sources WHERE id = ?`, id)
	v, err := scanLogoSource(row)
	if err != nil {
		if err == sql.ErrNoRows {
			return LogoSource{}, sql.ErrNoRows
		}
		return LogoSource{}, fmt.Errorf("查询台标源失败: %w", err)
	}
	return v, nil
}

func (s *Store) CountLogoSources(ctx context.Context) (int, error) {
	var n int
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM logo_sources`).Scan(&n); err != nil {
		return 0, fmt.Errorf("统计台标源失败: %w", err)
	}
	return n, nil
}

func (s *Store) CreateLogoSource(ctx context.Context, v LogoSource) (int64, error) {
	res, err := s.db.ExecContext(ctx,
		`INSERT INTO logo_sources(name, url_template, enabled, priority, created_at)
		 VALUES(?, ?, ?, ?, ?)`,
		v.Name, v.URLTemplate, boolInt(v.Enabled), v.Priority, Now())
	if err != nil {
		return 0, fmt.Errorf("新增台标源失败: %w", err)
	}
	return res.LastInsertId()
}

func (s *Store) UpdateLogoSource(ctx context.Context, v LogoSource) error {
	res, err := s.db.ExecContext(ctx,
		`UPDATE logo_sources SET name=?, url_template=?, enabled=?, priority=? WHERE id=?`,
		v.Name, v.URLTemplate, boolInt(v.Enabled), v.Priority, v.ID)
	if err != nil {
		return fmt.Errorf("更新台标源失败: %w", err)
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return sql.ErrNoRows
	}
	return nil
}

func (s *Store) DeleteLogoSource(ctx context.Context, id int64) error {
	res, err := s.db.ExecContext(ctx, `DELETE FROM logo_sources WHERE id = ?`, id)
	if err != nil {
		return fmt.Errorf("删除台标源失败: %w", err)
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return sql.ErrNoRows
	}
	return nil
}

// BumpLogoSourceHit 记一次命中：hit_count +1、last_used_at 置为现在。
// 只在探测成功时调用，界面据此判断「这个库到底有没有用」。
func (s *Store) BumpLogoSourceHit(ctx context.Context, id int64) {
	if _, err := s.db.ExecContext(ctx,
		`UPDATE logo_sources SET hit_count = hit_count + 1, last_used_at = ? WHERE id = ?`,
		Now(), id); err != nil {
		// 统计失败不影响补全本身，不往上抛
		_ = err
	}
}
