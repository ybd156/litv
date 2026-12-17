// Package auth 处理两类身份：
//
//  1. 管理台用户 —— 来自飞牛统一网关注入的 X-Trim-Userid / X-Trim-Username / X-Trim-Isadmin。
//     官方明确说明这些头可作为可信身份上下文，但业务鉴权仍由应用自己做。
//     ⚠️ 安全边界：只有经网关（Unix Socket）进来的请求才可信；TCP 端口进来的请求一律不认这些头。
//
//  2. 终端设备 —— 自建 device token（绑定码换取），存 sha256 哈希，不存明文。
package auth

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// 网关注入的身份头（官方字段名）。
const (
	HeaderUserID   = "X-Trim-Userid"
	HeaderUsername = "X-Trim-Username"
	HeaderIsAdmin  = "X-Trim-Isadmin"
)

// Identity 是当前请求的身份。
type Identity struct {
	UserID     string
	Username   string
	IsAdmin    bool
	ViaGateway bool // 是否来自网关（可信）
}

// FromGateway 从网关头提取身份。只有 viaGateway=true 时才可信。
func FromGateway(h http.Header, viaGateway bool) (Identity, bool) {
	if !viaGateway {
		return Identity{}, false
	}
	uid := strings.TrimSpace(h.Get(HeaderUserID))
	if uid == "" {
		return Identity{}, false
	}
	return Identity{
		UserID:     uid,
		Username:   strings.TrimSpace(h.Get(HeaderUsername)),
		IsAdmin:    strings.EqualFold(strings.TrimSpace(h.Get(HeaderIsAdmin)), "true"),
		ViaGateway: true,
	}, true
}

// NewToken 生成终端 token（返回明文与哈希，明文只返回一次）。
func NewToken() (plain, hash string, err error) {
	b := make([]byte, 32)
	if _, err = rand.Read(b); err != nil {
		return "", "", err
	}
	plain = base64.RawURLEncoding.EncodeToString(b)
	return plain, HashToken(plain), nil
}

// HashToken 计算 token 的 sha256 十六进制串。
func HashToken(plain string) string {
	sum := sha256.Sum256([]byte(plain))
	return hex.EncodeToString(sum[:])
}

// MaxPasswordBytes bounds emergency-login passwords in bytes, not characters.
const MaxPasswordBytes = 256

// PasswordMatches hashes both operands before comparing fixed-size digests.
// Empty/overlong configured passwords disable login; no secret is returned.
func PasswordMatches(candidate, configured string) bool {
	if len(candidate) > MaxPasswordBytes || len(configured) > MaxPasswordBytes {
		return false
	}
	got := sha256.Sum256([]byte(candidate))
	want := sha256.Sum256([]byte(configured))
	matches := subtle.ConstantTimeCompare(got[:], want[:])
	return matches == 1 && configured != "" && candidate != ""
}

// BearerToken 从 Authorization 头取 token。
func BearerToken(r *http.Request) string {
	h := r.Header.Get("Authorization")
	if h == "" {
		return ""
	}
	if strings.HasPrefix(strings.ToLower(h), "bearer ") {
		return strings.TrimSpace(h[7:])
	}
	return strings.TrimSpace(h)
}

// Signer 负责流地址的签名，防止被直接盗链。
type Signer struct {
	secret []byte
}

// NewSigner 创建签名器。
func NewSigner(secret string) *Signer { return &Signer{secret: []byte(secret)} }

// DeriveDeviceKey 把设备标识派生成可以安全放进 URL 的不透明串。
//
// 为什么需要：播放/分片地址里一直带着 dk=<device_key>。device_key 不是
// 普通标识——服务端对「已 bound 且平台一致」的重复注册会**直接换发可用
// token**，所以它等价于设备凭据。地址一旦进浏览器历史、反代日志或
// Referer，知道它的人就能把设备顶掉。
//
// 派生值只由服务端密钥决定：不可反推、长度固定，且签名/校验都只用它做
// HMAC，不需要回查设备。旧地址里的明文 device_key 仍然能校验通过
// （签名内容一致），所以升级不会让已发出的 12 小时地址立刻失效。
func (s *Signer) DeriveDeviceKey(deviceKey string) string {
	if deviceKey == "" {
		return ""
	}
	mac := hmac.New(sha256.New, s.secret)
	mac.Write([]byte("dk|"))
	mac.Write([]byte(deviceKey))
	sum := base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
	// 22 个 base64 字符 = 132 bit，足够抗碰撞，也不会把 URL 拉长太多
	return sum[:22]
}

// Sign 生成签名：HMAC-SHA256(channelID|exp|deviceKey)。
func (s *Signer) Sign(channelID int64, exp int64, deviceKey string) string {
	mac := hmac.New(sha256.New, s.secret)
	fmt.Fprintf(mac, "%d|%d|%s", channelID, exp, deviceKey)
	return base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

// SignStream 把选中的线路也绑进播放签名。
//
// R13：手动切换线路时，客户端选中的 stream_id 必须一路带到真正拉流的入口。
// 旧实现里 tvPlay 尊重了 stream_id，但 relay 地址里没有它，
// liveTS/liveManifest/remux 又各自 BestStream —— 结果"已切线路"只改变了
// 响应字段，实际请求的还是默认线路。用户看到的是"切了没用"。
//
// streamID 为 0 时退化成普通播放签名，保证既有地址与客户端继续可用。
func (s *Signer) SignStream(channelID, streamID int64, exp int64, deviceKey string) string {
	if streamID <= 0 {
		return s.Sign(channelID, exp, deviceKey)
	}
	mac := hmac.New(sha256.New, s.secret)
	fmt.Fprintf(mac, "%d|%d|%d|%s", channelID, streamID, exp, deviceKey)
	return base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

// VerifyStreamSig 校验播放签名，同时返回签名里绑定的线路 id（未绑定时为 0）。
//
// 先按带线路的形式校验，失败再按不带线路的旧形式校验——
// 这样升级后已发出的老地址不会立刻 403，同时新地址能表达线路选择。
func (s *Signer) VerifyStreamSig(channelID, streamID int64, exp int64, deviceKey, sig string) (int64, error) {
	if exp < time.Now().Unix() {
		return 0, fmt.Errorf("播放地址已过期")
	}
	if streamID > 0 {
		want := s.SignStream(channelID, streamID, exp, deviceKey)
		if subtle.ConstantTimeCompare([]byte(want), []byte(sig)) == 1 {
			return streamID, nil
		}
	}
	// 兼容：不带线路的旧签名
	if subtle.ConstantTimeCompare([]byte(s.Sign(channelID, exp, deviceKey)), []byte(sig)) == 1 {
		return 0, nil
	}
	return 0, fmt.Errorf("播放地址签名无效")
}

// Verify 校验签名与过期时间。
func (s *Signer) Verify(channelID int64, exp int64, deviceKey, sig string) error {
	if exp < time.Now().Unix() {
		return fmt.Errorf("播放地址已过期")
	}
	want := s.Sign(channelID, exp, deviceKey)
	if subtle.ConstantTimeCompare([]byte(want), []byte(sig)) != 1 {
		return fmt.Errorf("播放地址签名无效")
	}
	return nil
}

// ---------- 分片代理签名 ----------

// segmentSignature 把「用途 + 频道 + 目标地址 + 到期时间 + 设备」全部绑进签名。
//
// 为什么单独一套：原来的 /seg 只校验频道级播放签名，而签名内容里没有目标地址。
// 于是任何持有有效播放签名的设备，只要改查询参数 u，就能让 NAS 去请求
// 任意 http/https 地址——把播放权限放大成"任意 HTTP 代理"，
// 可以拿它探内网服务。签名必须绑定实际目标，改 u 就必须失效。
//
// 用途前缀 "seg" 让分片签名不能被当作播放签名复用，反之亦然。
func segmentSignature(secret []byte, channelID int64, target string, exp int64, deviceKey string) string {
	norm := normalizeSegmentTarget(target)
	payload := fmt.Sprintf("seg|%d|%s|%d|%s", channelID, norm, exp, deviceKey)
	mac := hmac.New(sha256.New, secret)
	mac.Write([]byte(payload))
	return base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

// normalizeSegmentTarget 归一化目标地址，保证签名与校验用同一形态。
//
// 只做无歧义的处理：大小写统一 scheme/host、去掉 fragment、去掉默认端口。
// 不做路径清洗——路径必须原样参与签名，否则两个不同的地址可能归一到同一串，
// 那是把签名强度换成"差不多能用"。
func normalizeSegmentTarget(raw string) string {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || u == nil {
		return raw
	}
	u.Scheme = strings.ToLower(u.Scheme)
	u.Host = strings.ToLower(u.Host)
	u.Fragment = ""
	// 默认端口省略，避免 http://x:80 与 http://x 被判成不同目标
	if (u.Scheme == "http" && strings.HasSuffix(u.Host, ":80")) ||
		(u.Scheme == "https" && strings.HasSuffix(u.Host, ":443")) {
		if i := strings.LastIndex(u.Host, ":"); i > 0 {
			u.Host = u.Host[:i]
		}
	}
	return u.String()
}

// SignSegment 生成分片签名。
func (s *Signer) SignSegment(channelID int64, target string, exp int64, deviceKey string) string {
	return segmentSignature(s.secret, channelID, target, exp, deviceKey)
}

// VerifySegment 校验分片签名：目标地址、频道、用途、到期时间全部必须一致。
func (s *Signer) VerifySegment(channelID int64, target string, exp int64, deviceKey, sig string) error {
	if exp < time.Now().Unix() {
		return fmt.Errorf("分片地址已过期")
	}
	want := s.SignSegment(channelID, target, exp, deviceKey)
	if subtle.ConstantTimeCompare([]byte(want), []byte(sig)) != 1 {
		return fmt.Errorf("分片地址签名无效")
	}
	return nil
}

// segmentStreamSignature 在分片签名里额外绑定线路 id。
//
// 清单缓存只有 2 秒，而分片地址的签名有效期是 12 小时。不把线路绑进签名，
// 2 秒后的分片请求只能回退 BestStream 取请求头；源站要求 Referer 时，
// 一旦 BestStream 选到另一条线路，清单能取到、分片却 403。
func segmentStreamSignature(secret []byte, channelID, streamID int64, target string, exp int64, deviceKey string) string {
	norm := normalizeSegmentTarget(target)
	payload := fmt.Sprintf("seg|%d|%d|%s|%d|%s", channelID, streamID, norm, exp, deviceKey)
	mac := hmac.New(sha256.New, secret)
	mac.Write([]byte(payload))
	return base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

// SignSegmentStream 生成绑定线路 id 的分片签名。
func (s *Signer) SignSegmentStream(channelID, streamID int64, target string, exp int64, deviceKey string) string {
	if streamID <= 0 {
		return s.SignSegment(channelID, target, exp, deviceKey)
	}
	return segmentStreamSignature(s.secret, channelID, streamID, target, exp, deviceKey)
}

// VerifySegmentStream 校验分片签名。streamID>0 时必须匹配带线路的签名格式；
// streamID=0 时兼容旧的不带线路分片签名（已发出的老地址继续可用）。
func (s *Signer) VerifySegmentStream(channelID, streamID int64, target string, exp int64, deviceKey, sig string) error {
	if exp < time.Now().Unix() {
		return fmt.Errorf("分片地址已过期")
	}
	want := s.SignSegmentStream(channelID, streamID, target, exp, deviceKey)
	if subtle.ConstantTimeCompare([]byte(want), []byte(sig)) != 1 {
		return fmt.Errorf("分片地址签名无效")
	}
	return nil
}
