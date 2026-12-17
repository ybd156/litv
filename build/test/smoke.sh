#!/usr/bin/env bash
# LITV 服务端冒烟测试：一条命令跑完全链路，每一步都对响应做断言。
#
# 用法：
#   LITV_BIN=/path/to/litvd LITV_FFMPEG=/path/to/ffmpeg bash build/test/smoke.sh
#
# 不写任何本机路径：二进制与 ffmpeg 必须由环境变量给出。
# 临时端口/工作目录可用 LITV_TEST_PORT / LITV_TEST_SRC_PORT / LITV_TEST_WORK 覆盖。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
BIN="${LITV_BIN:?请设置 LITV_BIN 指向 litvd 可执行文件}"
FF="${LITV_FFMPEG:?请设置 LITV_FFMPEG 指向 ffmpeg 可执行文件}"
[ -x "$BIN" ] || { echo "LITV_BIN 不可执行: $BIN" >&2; exit 1; }
[ -x "$FF" ]  || { echo "LITV_FFMPEG 不可执行: $FF" >&2; exit 1; }
command -v python3 >/dev/null 2>&1 || { echo "需要 python3 解析 JSON 断言" >&2; exit 1; }

WORK="${LITV_TEST_WORK:-/tmp/litv-test}"
PORT="${LITV_TEST_PORT:-19527}"
SRC_PORT="${LITV_TEST_SRC_PORT:-18080}"
GW_BASE="http://localhost/app/litv"
TCP_BASE="http://127.0.0.1:${PORT}"

PIDS=()
cleanup() {
    for p in "${PIDS[@]:-}"; do
        [ -n "$p" ] && kill "$p" 2>/dev/null || true
    done
}
trap cleanup EXIT

rm -rf "$WORK"; mkdir -p "$WORK/cache"
# 测试配置模板里的端口/路径按当前环境替换
sed -e "s#127.0.0.1:19527#127.0.0.1:${PORT}#" \
    -e "s#port: 19527#port: ${PORT}#" \
    -e "s#/tmp/litv-test#${WORK}#g" \
    "$ROOT/build/test/config.yaml" > "$WORK/config.yaml"
cp "$ROOT/build/test/sample.m3u" "$ROOT/build/test/sample.txt" "$WORK/"

# 起一个本地静态服务，模拟"远端源站"
( cd "$WORK" && exec python3 -m http.server "$SRC_PORT" >/dev/null 2>&1 ) &
PIDS+=($!)
# 起 LITV
"$BIN" -config "$WORK/config.yaml" >"$WORK/run.log" 2>&1 &
PIDS+=($!)

# 等健康检查就绪（最多 10 秒）
ready=0
for _ in $(seq 1 50); do
    if curl -fsS "$TCP_BASE/api/v1/health" >/dev/null 2>&1; then ready=1; break; fi
    sleep 0.2
done
if [ "$ready" != "1" ]; then
    echo "[FAIL] 服务未在 10 秒内就绪；日志尾部：" >&2
    tail -20 "$WORK/run.log" >&2 || true
    exit 1
fi
# 记录失败时打印上下文
fail() { echo "[FAIL] $*" >&2; [ -s "$WORK/resp.json" ] && head -c 500 "$WORK/resp.json" >&2; echo >&2; exit 1; }
ok() { echo "  [ ok ] $*"; }

# 请求并落盘：REQ_METHOD/REQ_URL/REQ_DATA/REQ_EXTRA
req() {
    local method="$1" url="$2" data="${3:-}"
    shift 3 || true
    local args=(-sS -o "$WORK/resp.json" -w '%{http_code}' -X "$method")
    if [ -n "$data" ]; then args+=(-H "Content-Type: application/json" -d "$data"); fi
    if [ "${#}" -gt 0 ]; then args+=("$@"); fi
    HTTP_CODE="$(curl "${args[@]}" "$url" || true)"
    [ "$HTTP_CODE" = "200" ] || fail "HTTP $HTTP_CODE ($method $url)"
}

# 断言 JSON 信封 {code,msg,data}：code == 0 且可选 python 表达式为真
assert_envelope() {
    local expr="${1:-True}"
    python3 - "$WORK/resp.json" "$expr" <<'PY' || fail "响应断言失败: ${expr}"
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
assert isinstance(d, dict) and d.get("code") == 0, d
assert set(("code", "msg", "data")).issubset(d.keys()), d
assert eval(sys.argv[2], {"__builtins__": {}}, {"d": d, "data": d.get("data")}), d
PY
}
assert_code() {
    local want="$1"
    python3 - "$WORK/resp.json" "$want" <<'PY' || fail "期望错误码 ${want}"
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
assert d.get("code") == int(sys.argv[2]), d
PY
}

gw() {
    local method="$1" url="$2" data="${3:-}"
    shift 3 || true
    local args=(-sS -o "$WORK/resp.json" -w '%{http_code}' -X "$method"
        --unix-socket "$WORK/app.sock"
        -H "X-Trim-Userid: 1000" -H "X-Trim-Username: admin" -H "X-Trim-Isadmin: true")
    if [ -n "$data" ]; then args+=(-H "Content-Type: application/json" -d "$data"); fi
    if [ "${#}" -gt 0 ]; then args+=("$@"); fi
    HTTP_CODE="$(curl "${args[@]}" "$url" || true)"
    [ "$HTTP_CODE" = "200" ] || fail "HTTP $HTTP_CODE ($method $url)"
}

echo "### 1. 健康检查"
req GET "$TCP_BASE/api/v1/health" ""
python3 - "$WORK/resp.json" <<'PY' || fail "健康检查响应异常"
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
assert d.get("code") == 0, d
PY
ok "健康检查"

echo "### 2. 网关身份（管理员）"
gw GET "$GW_BASE/api/v1/system/me"
assert_envelope "isinstance(data, dict)"
ok "网关身份"

echo "### 3. 创建 M3U 源"
gw POST "$GW_BASE/api/v1/sources" "{\"name\":\"测试M3U\",\"type\":\"m3u\",\"url\":\"http://127.0.0.1:${SRC_PORT}/sample.m3u\"}"
assert_envelope
SRC_M3U="$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print((d.get("data") or {}).get("id", d.get("data") if isinstance(d.get("data"), int) else 1))' "$WORK/resp.json")"
ok "创建 M3U 源 id=${SRC_M3U}"

echo "### 4. 创建 TXT 源"
gw POST "$GW_BASE/api/v1/sources" "{\"name\":\"测试TXT\",\"type\":\"txt\",\"url\":\"http://127.0.0.1:${SRC_PORT}/sample.txt\"}"
assert_envelope
SRC_TXT="$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print((d.get("data") or {}).get("id", d.get("data") if isinstance(d.get("data"), int) else 2))' "$WORK/resp.json")"
[ "$SRC_TXT" != "$SRC_M3U" ] || fail "两个源拿到相同 id"
ok "创建 TXT 源 id=${SRC_TXT}"

echo "### 5. 预览 M3U 源（验证频道非空）"
gw GET "$GW_BASE/api/v1/sources/${SRC_M3U}/preview?limit=10"
assert_envelope "(isinstance(data, list) and len(data) > 0) or (isinstance(data, dict) and len(data.get('items') or data.get('list') or data.get('channels') or []) > 0)"
ok "预览返回频道"

echo "### 6. 刷新两个源"
gw POST "$GW_BASE/api/v1/sources/${SRC_M3U}/refresh"
assert_envelope
gw POST "$GW_BASE/api/v1/sources/${SRC_TXT}/refresh"
assert_envelope
ok "刷新源"

echo "### 7. 分组统计"
gw GET "$GW_BASE/api/v1/groups"
assert_envelope "isinstance(data, (list, dict))"
ok "分组统计"

echo "### 8. 频道列表（前 3 条）"
gw GET "$GW_BASE/api/v1/channels?limit=3"
assert_envelope "isinstance(data, (list, dict))"
CH_ID="$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1]))["data"]; items=d if isinstance(d,list) else (d.get("items") or d.get("list") or d.get("channels") or []); print(items[0]["id"]) if items else sys.exit(1)' "$WORK/resp.json")" || fail "频道列表为空"
ok "频道列表 id=${CH_ID}"

echo "### 9. 频道线路"
gw GET "$GW_BASE/api/v1/channels/${CH_ID}/streams"
assert_envelope "isinstance(data, (list, dict))"
ok "频道线路"

echo "### 10. 未批准设备注册应返回 pending"
req POST "$TCP_BASE/api/v1/device/register" '{"device_key":"tv-living-room-001","name":"客厅电视","platform":"androidtv","model":"MiBox"}'
python3 - "$WORK/resp.json" <<'PY' || fail "未批准设备注册响应异常"
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
assert d.get("code") == 0, d
data = d.get("data") or {}
assert data.get("status") == "pending", d
assert not data.get("token"), "未批准设备不应拿到 token"
PY
ok "设备注册为 pending 且无 token"

echo "### 11. 无效 token 访问应被拒绝"
req POST "$TCP_BASE/api/v1/tv/heartbeat" ""
assert_code 2003
ok "无效 token 被拒绝"

echo "### 12. 管理台批准设备 1"
gw POST "$GW_BASE/api/v1/devices/1/approve"
assert_envelope
ok "批准设备"

echo "### 13. 设备列表"
gw GET "$GW_BASE/api/v1/devices"
assert_envelope "isinstance(data, (list, dict))"
ok "设备列表"

echo "### 14. 生成绑定码"
gw POST "$GW_BASE/api/v1/devices/bindcode" '{"device_id":0}'
assert_envelope
ok "绑定码"

echo "### 15. 运行时状态"
gw GET "$GW_BASE/api/v1/system/info"
assert_envelope "isinstance(data, dict)"
ok "运行时状态"

echo "### 16. 服务端日志尾部"
tail -6 "$WORK/run.log"

echo "### DONE — 所有断言通过"
