package store

import (
	"context"
	"strings"
)

// LogoFilter 是台标管理页的筛选口径。
//
// 三种状态互斥，因为它们在存储上就是互斥的：
//   - remote：还没本地化，logo 是源站外链（http/https）
//   - local：已经缓存到 NAS，logo 是 /logo/{id}
//   - none：源里就没写台标
type LogoFilter string

const (
	LogoFilterAll    LogoFilter = "all"
	LogoFilterRemote LogoFilter = "remote"
	LogoFilterLocal  LogoFilter = "local"
	LogoFilterNone   LogoFilter = "none"
)

// LogoKind 是一行的台标状态，前端直接拿它上色。
type LogoKind string

const (
	LogoKindNone   LogoKind = "none"
	LogoKindRemote LogoKind = "remote"
	LogoKindLocal  LogoKind = "local"
)

// LogoItem 是台标管理页的一行。故意不带 stream_count 之类的字段：
// 那页只关心"这个台的图标从哪来"，多余的列会让人以为还能在这儿改频道。
type LogoItem struct {
	ChannelID int64    `json:"channel_id"`
	Name      string   `json:"name"`
	Group     string   `json:"group"`
	Logo      string   `json:"logo"`
	Kind      LogoKind `json:"kind"`
	Enabled   bool     `json:"enabled"`
}

// LogoKindOf 判断一个 logo 值属于哪一类。
//
// 判定顺序不能反：`/logo/` 开头的不是 http 外链，但历史数据里也出现过
// 有人把完整 URL 写进本地路径的情况，所以先认本地前缀再认 http。
func LogoKindOf(logo string) LogoKind {
	v := strings.TrimSpace(logo)
	switch {
	case v == "":
		return LogoKindNone
	case strings.HasPrefix(v, "/logo/"):
		return LogoKindLocal
	case strings.HasPrefix(v, "http://"), strings.HasPrefix(v, "https://"):
		return LogoKindRemote
	}
	// 既不是本地也不是外链（比如有人手填了相对路径）：当成"没台标"处理，
	// 让用户在页面上看见它、能重新缓存或清掉。
	return LogoKindNone
}

// ListLogoChannels 按台标状态列频道，供「台标」页使用。
func (s *Store) ListLogoChannels(ctx context.Context, filter LogoFilter, keyword string, limit, offset int) ([]LogoItem, int, error) {
	var where []string
	var args []any

	switch filter {
	case LogoFilterRemote:
		where = append(where, "(logo LIKE 'http://%' OR logo LIKE 'https://%')")
	case LogoFilterLocal:
		where = append(where, "logo LIKE '/logo/%'")
	case LogoFilterNone:
		// TRIM 而不是 = ''：源里常见 logo=" " 这种空白，它同样等于没有台标。
		where = append(where, "TRIM(logo) = ''")
	}
	if kw := strings.TrimSpace(keyword); kw != "" {
		where = append(where, "(name LIKE ? OR group_name LIKE ?)")
		like := "%" + kw + "%"
		args = append(args, like, like)
	}

	clause := ""
	if len(where) > 0 {
		clause = " WHERE " + strings.Join(where, " AND ")
	}

	var total int
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM channels`+clause, args...).Scan(&total); err != nil {
		return nil, 0, err
	}

	if limit <= 0 {
		limit = 100
	}
	if limit > 500 {
		limit = 500
	}
	if offset < 0 {
		offset = 0
	}

	rows, err := s.db.QueryContext(ctx,
		`SELECT id,name,group_name,logo,enabled FROM channels`+clause+
			` ORDER BY group_name, number, id LIMIT ? OFFSET ?`,
		append(args, limit, offset)...)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()

	items := make([]LogoItem, 0, limit)
	for rows.Next() {
		var it LogoItem
		var logo string
		if err := rows.Scan(&it.ChannelID, &it.Name, &it.Group, &logo, &it.Enabled); err != nil {
			return nil, 0, err
		}
		it.Logo = logo
		it.Kind = LogoKindOf(logo)
		items = append(items, it)
	}
	if err := rows.Err(); err != nil {
		return nil, 0, err
	}
	return items, total, nil
}

// ChannelsByIDs 按 id 取频道，供「只缓存选中的台标」使用。
//
// 分批而不是一次拼几百个占位符：SQLite 的变量上限是 999，
// 用户全选时很容易越界，报出来的还是含糊的 "too many SQL variables"。
func (s *Store) ChannelsByIDs(ctx context.Context, ids []int64) ([]Channel, error) {
	if len(ids) == 0 {
		return nil, nil
	}
	out := make([]Channel, 0, len(ids))
	const batch = 400
	for start := 0; start < len(ids); start += batch {
		end := start + batch
		if end > len(ids) {
			end = len(ids)
		}
		chunk := ids[start:end]
		ph := make([]string, len(chunk))
		args := make([]any, 0, len(chunk))
		for i, id := range chunk {
			ph[i] = "?"
			args = append(args, id)
		}
		rows, err := s.db.QueryContext(ctx,
			`SELECT id,number,name,group_name,logo,tvg_id,epg_id,enabled,sort,source_id,created_at,missing_since
			 FROM channels WHERE id IN (`+strings.Join(ph, ",")+`)`, args...)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var c Channel
			if err := rows.Scan(&c.ID, &c.Number, &c.Name, &c.Group, &c.Logo, &c.TvgID,
				&c.EpgID, &c.Enabled, &c.Sort, &c.SourceID, &c.CreatedAt, &c.MissingSince); err != nil {
				rows.Close()
				return nil, err
			}
			out = append(out, c)
		}
		if err := rows.Err(); err != nil {
			rows.Close()
			return nil, err
		}
		rows.Close()
	}
	return out, nil
}
