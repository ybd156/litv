package store

import (
	"context"
	"testing"
)

// TestMergeDuplicateChannelsSameSource 覆盖真机反馈：
//
// 「同一个源、同一个台，多线路不合并」——管理台上 CCTV1 出现十几行，
// 每行只有 1 条线路。根因是历史上每次导入都为同台新建一条频道行，
// 而缺失判定只标记不删除。
//
// 期望：合并后一个台一行，所有线路都挂在保留行下面。
func TestMergeDuplicateChannelsSameSource(t *testing.T) {
	st := openTestStore(t)
	ctx := context.Background()
	srcID := seedSource(t, st, "src-merge")

	var ids []int64
	for i, u := range []string{
		"http://a.example/live/1.flv",
		"http://b.example/live/2.flv",
		"http://c.example/live/3.flv",
	} {
		id, err := st.CreateChannel(ctx, Channel{
			Name: "CCTV1", Group: "央视频道", Enabled: true, SourceID: srcID,
		})
		if err != nil {
			t.Fatalf("建第 %d 个频道失败: %v", i+1, err)
		}
		ids = append(ids, id)
		if _, err := st.AddStream(ctx, id, u, "hd", 0); err != nil {
			t.Fatalf("加线路失败: %v", err)
		}
	}

	n, err := st.mergeDuplicateChannels(ctx, srcID)
	if err != nil {
		t.Fatalf("合并失败: %v", err)
	}
	if n != 2 {
		t.Fatalf("应该合并掉 2 行，实际 %d", n)
	}

	var cnt int
	if err := st.DB().QueryRowContext(ctx,
		`SELECT count(*) FROM channels WHERE source_id=? AND name='CCTV1'`, srcID).Scan(&cnt); err != nil {
		t.Fatalf("统计频道失败: %v", err)
	}
	if cnt != 1 {
		t.Fatalf("合并后应剩 1 行，实际 %d 行", cnt)
	}

	// 保留的是 id 最小的那一行，三条线路都要在
	var stCnt int
	if err := st.DB().QueryRowContext(ctx,
		`SELECT count(*) FROM streams WHERE channel_id=?`, ids[0]).Scan(&stCnt); err != nil {
		t.Fatalf("统计线路失败: %v", err)
	}
	if stCnt != 3 {
		t.Fatalf("保留行应有 3 条线路，实际 %d", stCnt)
	}

	// 被合并掉的行不能留下孤儿线路
	var orphan int
	if err := st.DB().QueryRowContext(ctx,
		`SELECT count(*) FROM streams WHERE channel_id IN (?,?)`, ids[1], ids[2]).Scan(&orphan); err != nil {
		t.Fatalf("统计孤儿线路失败: %v", err)
	}
	if orphan != 0 {
		t.Fatalf("被合并行的线路没清干净，剩 %d 条", orphan)
	}
}

// TestMergeDuplicateChannelsKeepsDistinctGroups 反向保护：
//
// 同名但不同分组是两个台（例如「CCTV1 央视」和「CCTV1 地方转播」），
// 不能因为名字相同就合并。合并键必须是 name+group。
func TestMergeDuplicateChannelsKeepsDistinctGroups(t *testing.T) {
	st := openTestStore(t)
	ctx := context.Background()
	srcID := seedSource(t, st, "src-group")

	for _, g := range []string{"央视频道", "地方"} {
		id, err := st.CreateChannel(ctx, Channel{
			Name: "CCTV1", Group: g, Enabled: true, SourceID: srcID,
		})
		if err != nil {
			t.Fatalf("建频道失败: %v", err)
		}
		if _, err := st.AddStream(ctx, id, "http://x.example/"+g+".flv", "hd", 0); err != nil {
			t.Fatalf("加线路失败: %v", err)
		}
	}

	n, err := st.mergeDuplicateChannels(ctx, srcID)
	if err != nil {
		t.Fatalf("合并失败: %v", err)
	}
	if n != 0 {
		t.Fatalf("不同分组不该被合并，却合并了 %d 行", n)
	}

	var cnt int
	if err := st.DB().QueryRowContext(ctx,
		`SELECT count(*) FROM channels WHERE source_id=?`, srcID).Scan(&cnt); err != nil {
		t.Fatalf("统计失败: %v", err)
	}
	if cnt != 2 {
		t.Fatalf("两条不同分组的频道都应保留，实际 %d", cnt)
	}
}

// TestMergeDuplicateChannelsMigratesFavorites 引用迁移：
//
// 收藏挂在被合并掉的那一行上时，合并后必须指向保留行，
// 而不是变成一条指向已删除频道的死记录。
func TestMergeDuplicateChannelsMigratesFavorites(t *testing.T) {
	st := openTestStore(t)
	ctx := context.Background()
	srcID := seedSource(t, st, "src-fav")

	keepID, err := st.CreateChannel(ctx, Channel{Name: "CCTV2", Group: "央视频道", Enabled: true, SourceID: srcID})
	if err != nil {
		t.Fatalf("建保留频道失败: %v", err)
	}
	dupID, err := st.CreateChannel(ctx, Channel{Name: "CCTV2", Group: "央视频道", Enabled: true, SourceID: srcID})
	if err != nil {
		t.Fatalf("建重复频道失败: %v", err)
	}
	if _, err := st.AddStream(ctx, keepID, "http://keep.example/1.flv", "hd", 0); err != nil {
		t.Fatalf("加线路失败: %v", err)
	}
	if _, err := st.AddStream(ctx, dupID, "http://dup.example/2.flv", "hd", 0); err != nil {
		t.Fatalf("加线路失败: %v", err)
	}

	const devID = 7
	if _, err := st.DB().ExecContext(ctx,
		`INSERT INTO favorites(device_id,channel_id,created_at) VALUES(?,?,?)`, devID, dupID, Now()); err != nil {
		t.Fatalf("写收藏失败: %v", err)
	}

	if _, err := st.mergeDuplicateChannels(ctx, srcID); err != nil {
		t.Fatalf("合并失败: %v", err)
	}

	var favCh int64
	if err := st.DB().QueryRowContext(ctx,
		`SELECT channel_id FROM favorites WHERE device_id=?`, devID).Scan(&favCh); err != nil {
		t.Fatalf("收藏记录丢了: %v", err)
	}
	if favCh != keepID {
		t.Fatalf("收藏应改指保留行 %d，实际 %d", keepID, favCh)
	}
}
