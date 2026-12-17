/**
 * Mock 开关（轻量模块，**不** import 任何假数据）。
 *
 * 单独拆出来的原因：`http.ts` 与导航栏都要判断是否 mock，但假数据层（mock/index.ts、
 * mock/data.ts）体积不小且只应在开发 / 显式 mock 构建里出现。生产构建里
 * `import.meta.env.DEV` 与 `__MOCK_MODE__` 都被编译期替换为 `false`，
 * 动态 import 的 mock 分块会被整块摇掉，产物里不含假数据。
 *
 * 规则：
 *   - 显式 mock 构建（`npm run dev:mock` / `npm run build:mock` → `--mode mock`）始终启用；
 *   - 开发服务器可用 `?mock=1` / `?mock=unauth` / `?mock=0` 临时切换；
 *   - 生产构建忽略地址栏参数与存储，避免现场被切进假数据模式。
 */
export function mockEnabled(): boolean {
  const mockBuild = typeof __MOCK_MODE__ !== 'undefined' && __MOCK_MODE__
  if (mockBuild) return true
  if (!import.meta.env.DEV) return false
  try {
    const q = new URLSearchParams(location.search.replace(/^\?/, '')).get('mock')
    if (q === '1' || q === 'true' || q === 'unauth') return true
    if (q === '0' || q === 'false') return false
  } catch {
    /* 非浏览器环境（测试）没有 location：按非 mock 处理 */
  }
  return false
}
