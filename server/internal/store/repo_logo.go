package store

import (
	"context"
	"regexp"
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
	SourceID  int64    `json:"source_id"`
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
		`SELECT id,source_id,name,group_name,logo,enabled FROM channels`+clause+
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
		if err := rows.Scan(&it.ChannelID, &it.SourceID, &it.Name, &it.Group, &logo, &it.Enabled); err != nil {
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

// ---------- 台标按名回填 ----------

// logoQualityTags 是源里常见的画质/编码后缀。
//
// 同一个台常被写成 "CCTV1" / "CCTV1高清" / "CCTV1-高清"，这些差异
// 不该妨碍台标复用——它们指向的是同一个台。
var logoQualityTags = []string{
	"高清", "超清", "标清", "蓝光", "原画",
	"4k", "8k", "uhd", "fhd", "hd", "h265", "hevc", "hdr",
}

// logoCCTVRe 只认 "cctv<数字>" 与 "cctv<数字>+"。
//
// 为什么单独处理 CCTV：它的写法最乱（CCTV1 / CCTV-1 / CCTV1综合 / CCTV1新闻），
// 而且 CCTV5 和 CCTV5+ 是两个不同的台——`+` 必须保留在键里，否则会互相顶替。
var logoCCTVRe = regexp.MustCompile(`^cctv(\d+)(\+)?`)

// NormalizeChannelKey 把频道名收敛成一个用于跨源匹配的键。
//
// 只做「能确定等价」的归一：画质后缀、空白与标点、CCTV 编号写法。
// 不做模糊匹配——`湖南卫视` 和 `湖南经视` 是两台，靠编辑距离猜只会张冠李戴。
func NormalizeChannelKey(name string) string {
	s := strings.ToLower(strings.TrimSpace(name))
	if s == "" {
		return ""
	}
	for _, tag := range logoQualityTags {
		s = strings.ReplaceAll(s, tag, "")
	}
	s = strings.Map(func(r rune) rune {
		switch r {
		case ' ', '\t', '-', '_', '·', '.', '（', '）', '(', ')', '【', '】', '[', ']', '：', ':':
			return -1
		}
		return r
	}, s)
	if m := logoCCTVRe.FindStringSubmatch(s); m != nil {
		if m[2] == "+" {
			return "cctv" + m[1] + "+"
		}
		return "cctv" + m[1]
	}
	return s
}

// LogoBackfillStats 是一次「按名补全台标」的结果。
type LogoBackfillStats struct {
	// Scanned 是参与检查的「空台标」频道数（已按 sourceID 过滤）。
	Scanned int `json:"scanned"`
	// Filled 是本次真正补上台标的条数。
	Filled int `json:"filled"`
	// Unmatched 是空台标、且任何源都没有同名台标的条数。
	Unmatched int `json:"unmatched"`
}

// BackfillLogos 用已有台标按规范化频道名补齐空台标。
//
// sourceID > 0 时只补该源的频道（导入后自动调用）；0 表示全库（管理台手动触发）。
// 只填 logo 为空的频道，**绝不覆盖已有值**——用户手动上传或缓存过的台标
// 优先级最高，被一次自动补全冲掉是不可接受的。
func (s *Store) BackfillLogos(ctx context.Context, sourceID int64) (LogoBackfillStats, error) {
	var st LogoBackfillStats

	type row struct {
		id       int64
		name     string
		logo     string
		sourceID int64
	}

	rows, err := s.db.QueryContext(ctx, `SELECT id,name,logo,source_id FROM channels`)
	if err != nil {
		return st, err
	}
	all := make([]row, 0, 512)
	best := make(map[string]string, 512)
	for rows.Next() {
		var r row
		if err := rows.Scan(&r.id, &r.name, &r.logo, &r.sourceID); err != nil {
			rows.Close()
			return st, err
		}
		all = append(all, r)
		if LogoKindOf(r.logo) == LogoKindNone {
			continue
		}
		k := NormalizeChannelKey(r.name)
		if k == "" {
			continue
		}
		// 本地化过的优先：它已经落在 NAS 上，比外链稳，也不受源站防盗链影响。
		if cur, ok := best[k]; !ok || (LogoKindOf(cur) != LogoKindLocal && LogoKindOf(r.logo) == LogoKindLocal) {
			best[k] = r.logo
		}
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return st, err
	}
	if len(best) == 0 {
		return st, nil
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return st, err
	}
	defer func() { _ = tx.Rollback() }()

	stmt, err := tx.PrepareContext(ctx, `UPDATE channels SET logo=? WHERE id=? AND TRIM(logo)=''`)
	if err != nil {
		return st, err
	}
	defer stmt.Close()

	for _, r := range all {
		if sourceID > 0 && r.sourceID != sourceID {
			continue
		}
		if LogoKindOf(r.logo) != LogoKindNone {
			continue
		}
		st.Scanned++
		v, ok := best[NormalizeChannelKey(r.name)]
		if !ok {
			st.Unmatched++
			continue
		}
		res, err := stmt.ExecContext(ctx, v, r.id)
		if err != nil {
			return st, err
		}
		if n, aerr := res.RowsAffected(); aerr == nil && n > 0 {
			st.Filled++
		}
	}
	if err := tx.Commit(); err != nil {
		return st, err
	}
	return st, nil
}

// SetChannelLogoIfEmpty 只在 logo 为空时写入，返回是否真的写了。
//
// 供「按名补全」的库探测使用：并发探测时同一行可能被两个协程同时命中，
// 用 SQL 里的 `TRIM(logo)=”` 做最终裁决，而不是相信调用方手里的旧快照。
func (s *Store) SetChannelLogoIfEmpty(ctx context.Context, id int64, logo string) (bool, error) {
	if strings.TrimSpace(logo) == "" {
		return false, nil
	}
	res, err := s.db.ExecContext(ctx,
		`UPDATE channels SET logo=? WHERE id=? AND TRIM(logo)=''`, logo, id)
	if err != nil {
		return false, err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return false, err
	}
	return n > 0, nil
}
