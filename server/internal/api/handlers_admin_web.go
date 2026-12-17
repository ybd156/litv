package api

// 管理台网页播放：网页端起播用的固定设备标识与绑定码生成。

import (
	"crypto/rand"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"time"
)

// webPlay 给管理台发一个短期签名播放地址（浏览器里直接看直播）。
//
// 为什么不让管理台直接用设备 token 那套：管理台走的是飞牛网关，
// 身份是 fnOS 用户，不是设备。这里复用同一套 HMAC 签名，
// 但把有效期压到 2 小时、并且绑定一个固定的 "web" 标识。
func (a *API) webPlay(w http.ResponseWriter, r *http.Request) {
	id := pathInt64(r, "id")
	ch, err := a.st.GetChannel(r.Context(), id)
	if err != nil {
		fail(w, http.StatusNotFound, 3001, "频道不存在")
		return
	}
	st, err := a.st.BestStream(r.Context(), id)
	if err != nil {
		fail(w, http.StatusNotFound, 3002, "该频道没有可用线路")
		return
	}

	// 浏览器只能播 HLS：上游是 m3u8 就直接用，是裸 TS 就走转封装
	kind := "hls"
	if !isHLSSource(st.URL) {
		if a.rx == nil || !a.rx.Available() {
			fail(w, http.StatusServiceUnavailable, 5001,
				"该频道是裸 TS 源，浏览器播不了。请服务端配置 ffmpeg 开启转封装。")
			return
		}
		kind = "remux"
	}

	exp := time.Now().Add(2 * time.Hour).Unix()
	sig := a.signer.Sign(id, exp, webDeviceKey)
	q := url.Values{}
	q.Set("sig", sig)
	q.Set("exp", strconv.FormatInt(exp, 10))
	q.Set("dk", webDeviceKey)

	path := fmt.Sprintf("%s/live/%d/index.m3u8", a.conf().Server.Prefix, id)
	if kind == "remux" {
		path = fmt.Sprintf("%s/live/%d/remux.m3u8", a.conf().Server.Prefix, id)
	}

	ok(w, map[string]any{
		"channel": map[string]any{"id": ch.ID, "name": ch.Name, "logo": ch.Logo},
		"kind":    kind,
		"url":     path + "?" + q.Encode(),
		"expires": exp,
	})
}

// webDeviceKey 是管理台播放用的固定标识（签名里带上，便于日志区分）。
const webDeviceKey = "web-admin"

// randomCode 生成 n 位数字绑定码。
//
// 安全要求：绑定码直接决定设备能否被批准，必须来自系统 CSPRNG。
// 熵源失败时明确返回错误由调用方 500，绝不退化为时间戳等可预测序列；
// 同时用拒绝采样消除 `% 10` 的模偏差（256 不是 10 的倍数）。
func randomCode(n int) (string, error) {
	if n <= 0 {
		return "", nil
	}
	const digits = "0123456789"
	out := make([]byte, 0, n)
	var buf [1]byte
	for len(out) < n {
		if _, err := rand.Read(buf[:]); err != nil {
			return "", fmt.Errorf("绑定码随机源不可用: %w", err)
		}
		// 250 = 25*10：只接受 [0,250)，其余重抽，0-9 概率完全均等。
		if int(buf[0]) >= 250 {
			continue
		}
		out = append(out, digits[int(buf[0])%10])
	}
	return string(out), nil
}
