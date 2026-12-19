# Direction approved

用户选择：**方向 1 · 安静工作台**（`design-demos/dir-1.html` / `shot-dir-1.png`）。

- 浅灰绿底 `#f3f5f2`，白色面板，墨绿 `#176b55` 唯一强调色，大圆角 20/16/12px。
- 无左侧栏：顶部横向导航（LITV 私人电视 + 胶囊导航 + 时段问候 + 头像）。
- 一屏一主角：概览页以「正在播放」深绿大卡为核心，4 个浅色指标卡，下方最近活动 + 服务状态。
- 文字用系统无衬线（PingFang SC / MiSans / HarmonyOS Sans / Noto Sans SC），正文 13–14px，标题 650–750 字重，不用全大写 mono 标签、不用 01/02 编号装饰。

## 必须保留的现有逻辑

- 权限：`canWrite` 控制写操作、只读横幅、`visibleNav` 过滤 edge 模式不支持的页面（epg/logos/live/blocked）。
- 登录/初始化：`AppShell` 的 loading / login / setup / notAuthorized / admin 分支与 `session` 状态。
- 所有页面现有功能、API 调用、分页、mock 模式与表单校验。
- 401 vs 403、错误信封、防 mock 泄漏、响应式与 `prefers-reduced-motion`。
