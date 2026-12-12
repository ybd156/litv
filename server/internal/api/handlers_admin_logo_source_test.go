package api

import (
	"context"
	"encoding/base64"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"github.com/go-chi/chi/v5"
	"github.com/litv/litv/server/internal/logo"
	"github.com/litv/litv/server/internal/store"
)

func TestNormalizeLogoSource(t *testing.T) {
	cases := []struct {
		name string
		in   store.LogoSource
		want string // 空 = 通过
	}{
		{"正常", store.LogoSource{Name: "CCSH", URLTemplate: "https://cdn/%s.png", Priority: 5}, ""},
		{"名字为空", store.LogoSource{Name: "  ", URLTemplate: "https://cdn/%s.png"}, "名称不能为空"},
		{"模板为空", store.LogoSource{Name: "x", URLTemplate: ""}, "地址模板不能为空"},
		{"没有占位符", store.LogoSource{Name: "x", URLTemplate: "https://cdn/a.png"}, "地址模板里必须有 %s（频道名的位置）"},
		{"协议不对", store.LogoSource{Name: "x", URLTemplate: "ftp://cdn/%s.png"}, "地址模板必须以 http:// 或 https:// 开头"},
		{"优先级越界", store.LogoSource{Name: "x", URLTemplate: "https://cdn/%s.png", Priority: 101}, "优先级必须在 0~100 之间"},
	}
	for _, c := range cases {
		_, msg := normalizeLogoSource(c.in)
		if msg != c.want {
			t.Errorf("%s: 得到 %q，期望 %q", c.name, msg, c.want)
		}
	}
}

// 内置种子的名字必须能看出来是哪一家。
//
// 曾经写成 url.Parse(tpl) 直接解析：%s 不是合法转义，Parse 直接报错，
// 于是三个种子全叫「内置 1/2/3」，界面上根本分不清该停用哪个。
func TestLogoSourceNameFor(t *testing.T) {
	cases := map[string]string{
		"https://cdn.jsdelivr.net/gh/CCSH/IPTV@main/logo/%s.png":  "CCSH 通用",
		"https://cdn.jsdelivr.net/gh/CCSH/IPTV@main/logo/-%s.png": "CCSH 央视（带横线）",
		"https://cdn.jsdelivr.net/gh/mursor1985/epg/logo/%s.png":  "mursor1985",
		"https://my.example/lg/%s.png":                            "my.example",
	}
	for tpl, want := range cases {
		if got := logoSourceNameFor(tpl, 0); got != want {
			t.Errorf("logoSourceNameFor(%q)=%q，期望 %q", tpl, got, want)
		}
	}
}

// TestLogoSourceEndpoints 走一遍增删改查的 HTTP 边界。
func TestLogoSourceEndpoints(t *testing.T) {
	a, _ := newTestAPI(t)

	post := func(body string) *httptest.ResponseRecorder {
		rr := httptest.NewRecorder()
		a.createLogoSource(rr, httptest.NewRequest(http.MethodPost, "/api/v1/logo-sources", strings.NewReader(body)))
		return rr
	}

	// 没有 %s 的模板必须被拒：否则所有频道会探到同一张图
	if rr := post(`{"name":"坏","url_template":"https://cdn/a.png"}`); rr.Code != http.StatusBadRequest {
		t.Fatalf("无占位符应 400，实际 %d：%s", rr.Code, rr.Body.String())
	}

	rr := post(`{"name":"好","url_template":"https://cdn/%s.png","priority":3}`)
	if rr.Code != http.StatusOK {
		t.Fatalf("新增应 200，实际 %d：%s", rr.Code, rr.Body.String())
	}

	list := httptest.NewRecorder()
	a.listLogoSources(list, httptest.NewRequest(http.MethodGet, "/api/v1/logo-sources", nil))
	if list.Code != http.StatusOK {
		t.Fatalf("列表应 200，实际 %d", list.Code)
	}
	if !strings.Contains(list.Body.String(), `"total":1`) {
		t.Fatalf("列表应含 1 条：%s", list.Body.String())
	}

	items, err := a.st.ListLogoSources(context.Background())
	if err != nil || len(items) != 1 {
		t.Fatalf("库里应有 1 条，实际 %d（err=%v）", len(items), err)
	}
	id := items[0].ID

	// pathID 读的是 chi 的路由参数，裸 httptest 请求没有，得手动塞进去
	withID := func(method, target, body string, id int64) *http.Request {
		req := httptest.NewRequest(method, target, strings.NewReader(body))
		rctx := chi.NewRouteContext()
		rctx.URLParams.Add("id", strconv.FormatInt(id, 10))
		return req.WithContext(context.WithValue(req.Context(), chi.RouteCtxKey, rctx))
	}

	upd := httptest.NewRecorder()
	a.updateLogoSource(upd, withID(http.MethodPut, "/api/v1/logo-sources/1",
		`{"name":"好","url_template":"https://cdn/%s.png","enabled":false,"priority":3}`, id))
	if upd.Code != http.StatusOK {
		t.Fatalf("更新应 200，实际 %d：%s", upd.Code, upd.Body.String())
	}
	got, _ := a.st.GetLogoSource(context.Background(), id)
	if got.Enabled {
		t.Fatal("更新后应是停用状态")
	}

	del := httptest.NewRecorder()
	a.deleteLogoSource(del, withID(http.MethodDelete, "/api/v1/logo-sources/1", "", id))
	if del.Code != http.StatusOK {
		t.Fatalf("删除应 200，实际 %d：%s", del.Code, del.Body.String())
	}
}

// TestBackfillUsesLogoSourcesByPriority 是「台标源」接进补全逻辑的核心回归。
//
// 高优先级的库命中后必须**停下**，不能再打低优先级的地址；
// 否则一个源几百个台，每次都要把没用上的库也探一遍。
func TestBackfillUsesLogoSourcesByPriority(t *testing.T) {
	a, _ := newTestAPI(t)
	png, err := base64.StdEncoding.DecodeString(tinyPNGBase64)
	if err != nil {
		t.Fatal(err)
	}

	var missHits int
	imgSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.URL.Path, "/miss/") {
			missHits++
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "image/png")
		_, _ = w.Write(png)
	}))
	defer imgSrv.Close()

	a.SetLogoStore(logo.New(filepath.Join(t.TempDir(), "logos")))
	logo.SetAllowLoopback(true)
	t.Cleanup(func() { logo.SetAllowLoopback(false) })

	ctx := context.Background()
	// 低优先 = 必然 404；高优先 = 命中
	lowID, err := a.st.CreateLogoSource(ctx, store.LogoSource{
		Name: "低", URLTemplate: imgSrv.URL + "/miss/%s.png", Enabled: true, Priority: 1,
	})
	if err != nil {
		t.Fatal(err)
	}
	highID, err := a.st.CreateLogoSource(ctx, store.LogoSource{
		Name: "高", URLTemplate: imgSrv.URL + "/ok/%s.png", Enabled: true, Priority: 9,
	})
	if err != nil {
		t.Fatal(err)
	}

	if _, err := a.st.CreateChannel(ctx, store.Channel{Name: "CCTV1", Group: "测试", Enabled: true}); err != nil {
		t.Fatal(err)
	}

	if filled := a.backfillFromLibrary(ctx, 0); filled != 1 {
		t.Fatalf("filled=%d，期望 1", filled)
	}
	if missHits != 0 {
		t.Fatalf("高优先命中后不该再探低优先库，实际打了 %d 次", missHits)
	}
	high, _ := a.st.GetLogoSource(ctx, highID)
	if high.HitCount != 1 {
		t.Fatalf("高优先源 hit_count=%d，期望 1", high.HitCount)
	}
	low, _ := a.st.GetLogoSource(ctx, lowID)
	if low.HitCount != 0 {
		t.Fatalf("低优先源 hit_count=%d，期望 0", low.HitCount)
	}
}
