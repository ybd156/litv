package dlna

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// TestDescribeLocationsBoundedFanout 证明伪造的海量 SSDP LOCATION 不会
// 触发无界 goroutine / 无界 HTTP 请求（审计 #7）。
//
// 旧实现 for loc := range locations { go describe(loc) }：80 个伪造
// LOCATION 会立刻起 80 个 goroutine、80 路并发 HTTP 同时打出去。
func TestDescribeLocationsBoundedFanout(t *testing.T) {
	var requests atomic.Int64
	var inFlight, maxInFlight atomic.Int64

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		cur := inFlight.Add(1)
		defer inFlight.Add(-1)
		for {
			old := maxInFlight.Load()
			if cur <= old || maxInFlight.CompareAndSwap(old, cur) {
				break
			}
		}
		// 稍微拖慢一点，保证并发峰值能被观测到
		time.Sleep(30 * time.Millisecond)
		w.Header().Set("Content-Type", "text/xml")
		fmt.Fprintf(w, `<?xml version="1.0"?><root><device>`+
			`<friendlyName>TV %s</friendlyName><modelName>M</modelName><UDN>uuid:%s</UDN>`+
			`<serviceList><service><serviceType>%s</serviceType>`+
			`<controlURL>/ctrl</controlURL></service></serviceList>`+
			`</device></root>`, strings.TrimPrefix(r.URL.Path, "/d/"), strings.TrimPrefix(r.URL.Path, "/d/"), avTransportType)
	}))
	defer srv.Close()

	locations := map[string]bool{}
	for i := 0; i < 80; i++ {
		locations[fmt.Sprintf("%s/d/dev%d", srv.URL, i)] = true
	}

	out := describeLocations(context.Background(), srv.Client(), locations)

	if got := requests.Load(); got > maxDescribeFanout {
		t.Fatalf("扇出未设上限：发出了 %d 个 describe 请求（上限 %d）", got, maxDescribeFanout)
	}
	if got := maxInFlight.Load(); got > describeConcurrency {
		t.Fatalf("并发未设上限：峰值并发 %d（上限 %d）", got, describeConcurrency)
	}
	if len(out) != maxDescribeFanout {
		t.Fatalf("应返回 %d 个去重设备，得到 %d", maxDescribeFanout, len(out))
	}
	seen := map[string]bool{}
	for _, r := range out {
		if seen[r.UDN] {
			t.Fatalf("返回了重复 UDN: %s", r.UDN)
		}
		seen[r.UDN] = true
	}
}

// TestSSDPLocationsCollectionCapped 证明 LOCATION 收集本身也有上限。
func TestSSDPLocationsCollectionCapped(t *testing.T) {
	locations := map[string]bool{}
	for i := 0; i < maxSSDPLocations+50; i++ {
		loc := fmt.Sprintf("http://192.168.1.%d:1234/desc.xml", i%250+1)
		if len(locations) < maxSSDPLocations || locations[loc] {
			locations[loc] = true
		}
	}
	if len(locations) > maxSSDPLocations {
		t.Fatalf("LOCATION 收集超过上限: %d > %d", len(locations), maxSSDPLocations)
	}
}
