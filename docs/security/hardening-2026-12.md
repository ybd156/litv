# 安全加固现状与 2026-12 修复

本文描述这次加固后代码实际具备的控制，以及仍然存在的边界。历史记录见
[`hardening-2026-11.md`](hardening-2026-11.md)，不改写。

## 防护范围

### 服务端与流代理

- **出站与 SSRF**：`server/internal/fetch`、`server/internal/safedial` 统一做
  解析后 IP 校验（默认拒绝回环、链路本地、元数据地址；LAN 源通过产品策略单独放行）。
  FFmpeg 不再直连源站：本地 `server/internal/ffproxy` 仅监听 `127.0.0.1`，
  HTTP/CONNECT 与每一跳重定向都重新校验解析后 IP；子进程环境去掉外部
  `http_proxy`/`https_proxy`/`all_proxy` **以及 `no_proxy`/`NO_PROXY`**，
  输入参数限制为 `http,https,tcp,tls,crypto`。
- **设备与绑定码**：绑定码使用无偏 CSPRNG，生成失败返回错误；已绑定设备的
  重新注册只在 `bound` 且平台一致时换发 token；同 key 跨平台返回冲突；
  绑定 Code 解码错误返回 400；带 `device_id` 时校验设备存在与归属。
- **请求头与签名**：直连、HLS 与流扇出共用 `headerfilter.Sanitize`，剥离
  hop-by-hop、`Authorization`、`Cookie`、`Set-Cookie`、`X-Trim-*`、`X-Litv-*`
  以及 CR/LF/NUL。分片签名绑定流 ID 与过期时间；旧地址匹配缓存清单流时仍需
  重新验证签名。
- **HLS / 清单 / 生命周期**：HLS 入口限制递归深度；直播清单拉取不持锁做网络
  I/O，并合并并发刷新；remux、record、timeshift、stream tee 的停止/清理竞态
  已用并发测试覆盖；DLNA 发现与描述请求有数量、字节数和超时上限。
- **日志脱敏**：统计与错误日志对 URL 做脱敏，不输出签名查询串或凭据。

### 管理台

- 生产构建强制走真实 API，mock 只能在开发测试中显式启用。
- `useAsyncData` 的静默轮询同一错误只提示一次，成功后恢复；401/403 区分。
- 设备绑定码明文仅在拥有写权限时显示（UI 与 Edge 路由均在 `authAdmin` 之后）。

### Android / iOS 客户端

- **Android**：本地 HLS 代理使用每进程随机 secret 路径前缀
  `/p/<secret>/`；严格解析 URL、host 白名单、逐跳重定向校验，禁止任意
  `Access-Control-Allow-Origin: *`；去掉全局 `reqUa/reqReferer`，按目标使用
  不可变请求上下文；缓存/播放地址加 LRU 与 TTL；执行器与监听线程在 `stop()`
  中关闭清理；YSP 配置固定到不可变提交；频道/EPG 缓存加大小上限、
  原子写入与协议白名单；M3U 缓存使用 Android Keystore AES-GCM 加密。
  `BootReceiver` 不再对外导出；HTTP 明文绑定地址在界面明确提示。
- **iOS**：ATS 收紧为 `NSAllowsLocalNetworking` +
  `NSAllowsArbitraryLoadsForMedia`，不再全局放开明文；设备 token 继续保存在
  Keychain；日志脱敏；网络错误与状态恢复路径加上限与取消。

### 部署、IC 与安装包

- GitHub Actions 设置最小权限、超时、并发与版本闸门；发布前校验版本号与
  构建号基线 `tools/checks/build-numbers.json`，拒绝复用已发布 tag。
- 安装/升级/卸载脚本校验下载哈希（`scripts/SHA256SUMS`）、规范化路径并
  拒绝越界删除；fnOS 安装向导对 YAML 值做转义；生命周期脚本使用 LF。
- Edge 出站经由带 DNS 校验的 `safe-fetch`；构建与自测在 `edge` 内运行。

## 仍然存在的边界

- **通用邀请绑定码**：`device_id == 0` 的通用绑定码保留（管理台与既有回归
  测试依赖），没有绑定设备归属校验；这是设计上的能力，不是漏洞，但需要
  管理员保管绑定码。
- **遥控未加配对授权**：已绑定设备仍可遥控同一服务端上其他在线已绑定设备，
  本次为兼容未改变该行为。
- **DNS rebinding**：服务端在拨号前做了解析后 IP 校验，但底层 DNS 解析与
  随后建连之间的极短窗口未做 pin；Android 本地代理的二次解析依赖系统
  resolver。高安全场景仍应在网络层限制源站出站。
- **FFmpeg 真机链路**：`ffproxy` 仅通过单测；未在本机执行真实 FFmpeg
  拉流验证。
- **客户端动态验证**：本次改动所在环境没有 Java/Gradle/Swift 工具链，
  Android 编译、单测、lint、Release/R8 与 iOS 编译必须在 CI 或开发机验证；
  Android 的纯 JVM 单测 `LocalProxySecurityTest` 也需在 CI 运行。
- **所有平台上的明文 HTTP**：为兼容用户自有 LAN IPTV 源，客户端与服务端仍
  允许 HTTP；Android/iOS 界面已给出明文提示，但网络链路上的窃听风险由用户
  自己的部署环境决定。
- **`go test -race`**：本机缺少 C 编译器，`-race` 需在 CI 运行。
- **Android XMLTV 压缩包**：外层大小有限制，但单个 `.gz` 解压后的解压炸弹
  未按字节限流；频道源与 EPG 源仍应只信任自己的地址。
- **发布杂项**：Dockerfile 基础镜像 digest 与 `FNPCK_SHA256` 需与上游核对；
  Actions 目前固定 major 版本，尚未按 commit SHA 固定。
