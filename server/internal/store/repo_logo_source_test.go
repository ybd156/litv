package store

import (
	"context"
	"database/sql"
	"errors"
	"testing"
)

// TestLogoSourcesCRUDAndOrder 覆盖台标源的增删改查与排序。
//
// 排序即探测顺序，是这段代码唯一有业务含义的约束：
// priority 高的先试，命中就停。排序错了会让「好用的库」排在
// 「什么都没有的库」后面，每个台都白跑一遍探测。
func TestLogoSourcesCRUDAndOrder(t *testing.T) {
	st := openTestStore(t)
	ctx := context.Background()

	lowID, err := st.CreateLogoSource(ctx, LogoSource{
		Name: "低优先", URLTemplate: "https://a.example/%s.png", Enabled: true, Priority: 1,
	})
	if err != nil {
		t.Fatalf("建低优先源失败: %v", err)
	}
	highID, err := st.CreateLogoSource(ctx, LogoSource{
		Name: "高优先", URLTemplate: "https://b.example/%s.png", Enabled: true, Priority: 9,
	})
	if err != nil {
		t.Fatalf("建高优先源失败: %v", err)
	}

	all, err := st.ListLogoSources(ctx)
	if err != nil {
		t.Fatalf("列表失败: %v", err)
	}
	if len(all) != 2 {
		t.Fatalf("列表 %d 条，期望 2", len(all))
	}
	if all[0].ID != highID {
		t.Fatalf("首条应是高优先源 %d，实际 %d", highID, all[0].ID)
	}

	// 停用低优先那个：列表仍然有它，启用列表里没有
	if err := st.UpdateLogoSource(ctx, LogoSource{
		ID: lowID, Name: "低优先", URLTemplate: "https://a.example/%s.png",
		Enabled: false, Priority: 1,
	}); err != nil {
		t.Fatalf("停用失败: %v", err)
	}
	all, _ = st.ListLogoSources(ctx)
	if len(all) != 2 {
		t.Fatalf("停用后列表应仍是 2 条，实际 %d", len(all))
	}
	enabled, err := st.LogoSourcesEnabled(ctx)
	if err != nil {
		t.Fatalf("取启用列表失败: %v", err)
	}
	if len(enabled) != 1 || enabled[0].ID != highID {
		t.Fatalf("启用列表应是 [%d]，实际 %+v", highID, enabled)
	}

	// 命中计数
	st.BumpLogoSourceHit(ctx, highID)
	got, err := st.GetLogoSource(ctx, highID)
	if err != nil {
		t.Fatalf("读取失败: %v", err)
	}
	if got.HitCount != 1 {
		t.Fatalf("hit_count=%d，期望 1", got.HitCount)
	}
	if got.LastUsedAt == 0 {
		t.Fatal("命中后 last_used_at 不该是 0")
	}

	// 删除
	if err := st.DeleteLogoSource(ctx, highID); err != nil {
		t.Fatalf("删除失败: %v", err)
	}
	if _, err := st.GetLogoSource(ctx, highID); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("删掉后应 ErrNoRows，实际 %v", err)
	}
	if err := st.DeleteLogoSource(ctx, highID); !errors.Is(err, sql.ErrNoRows) {
		t.Fatalf("重复删除应 ErrNoRows，实际 %v", err)
	}
}
