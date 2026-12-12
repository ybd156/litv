package store

import "context"

// SourcesDueForRefresh 返回「开了自动刷新且已到期」的源。
//
// 到期判定：
//   - last_fetch_at 为 0（从没成功抓过）→ 立刻到期；
//   - 否则 last_fetch_at + refresh_interval_min*60 <= now。
//
// 为什么只查 enabled=1：停用的源即使配了间隔也不该跑，
// 否则用户在管理台关掉源，后台还在替它花带宽。
func (s *Store) SourcesDueForRefresh(ctx context.Context, now int64) ([]Source, error) {
	rows, err := s.db.QueryContext(ctx,
		`SELECT id,name,type,url,enabled,last_fetch_at,last_error,channel_count,created_at,user_agent,
		        parsed_count,last_result_json,proxy_enabled,proxy_mode,refresh_interval_min
		 FROM sources
		 WHERE enabled=1 AND refresh_interval_min>0
		   AND (last_fetch_at=0 OR last_fetch_at+refresh_interval_min*60<=?)
		 ORDER BY last_fetch_at ASC`, now)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := []Source{}
	for rows.Next() {
		var v Source
		var en, pe int
		var pm string
		if err := rows.Scan(&v.ID, &v.Name, &v.Type, &v.URL, &en, &v.LastFetchAt, &v.LastError,
			&v.ChannelCount, &v.CreatedAt, &v.UserAgent, &v.ParsedCount, &v.LastResultJSON, &pe, &pm,
			&v.RefreshIntervalMin); err != nil {
			return nil, err
		}
		v.Enabled = en != 0
		v.ProxyMode = normalizeProxyMode(pm, pe != 0)
		v.ProxyEnabled = v.ProxyMode == ProxyModeHandshake
		out = append(out, v)
	}
	return out, rows.Err()
}
