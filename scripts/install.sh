#!/usr/bin/env bash
# =============================================================================
# LITV 服务端 · 一键部署（1Panel / 任意有 Docker 的 Linux）
#
# 用法（在服务器 SSH 里执行，一条命令）：
#   curl -fsSL https://raw.githubusercontent.com/ybd156/litv/main/scripts/install.sh | bash
#
# 装的过程中会让你挑版本（直接回车 = 最新版）；也可以一次性指定：
#   curl -fsSL .../install.sh | bash -s -- --version 0.1.24
#   curl -fsSL .../install.sh | bash -s -- --port 8080 --dir /opt/litv --auto-upgrade daily
#
# 可选参数：
#   --version <tag>        指定版本；不填就是**最新正式版**（有终端时会列出来问你，回车=最新）
#   --list                 只列出 GHCR 上可用的版本，不安装
#   --dir <路径>           安装目录（默认 /opt/litv）
#   --port <端口>          宿主机端口（默认 28027）
#   --localhost            只绑 127.0.0.1（交给 1Panel 反代）
#   --auto-upgrade <when>  装完顺手开自动升级：daily | off | HH:MM（24 小时制，每天一次）
#   --yes                  全用默认值，不问问题
#
# 做的事：
#   1. 检查 docker 与 compose 插件
#   2. 建数据目录并把属主改成 10001（容器内运行用户）
#   3. 若没有 config.yaml，就生成一份，密码随机，并打印出来
#   4. 拉镜像、启动容器、等健康检查
#   5. 装一个 `litv` 管理命令（status/list/upgrade/auto/logs）
#
# 幂等：重复执行不会覆盖已有 config.yaml，也不会重新生成密码。
# =============================================================================
set -eEuo pipefail
# 任何一步失败都打印行号，避免「只输出一行就退回提示符」这种没头没尾的失败
trap 'printf "\033[31m✗ 第 %s 行失败（退出码 %s）。把上面最后几行贴回来即可定位。\033[0m\n" "$LINENO" "$?" >&2' ERR

DIR="/opt/litv"
PORT="28027"
VERSION=""
IMAGE="ghcr.io/ybd156/litv"
# 默认只绑本机：1Panel 用反代对外，端口不暴露到公网。
# 要直接对外访问就加 --public（绑 0.0.0.0）。
BIND="127.0.0.1"
AUTO_UPGRADE=""
YES=0
LIST_ONLY=0
# litv 管理命令从固定 release tag 下载，并用同 tag 的 scripts/SHA256SUMS 校验；
# 可用 LITV_CLI_URL / LITV_CLI_SHA256 覆盖（自测或私有镜像）。
CLI_TAG="${LITV_CLI_TAG:-}"
CLI_URL="${LITV_CLI_URL:-}"
CLI_SHA256="${LITV_CLI_SHA256:-}"

while [ $# -gt 0 ]; do
  case "$1" in
    --dir) [ $# -ge 2 ] || { echo "--dir 需要一个路径参数" >&2; exit 2; }; DIR="$2"; shift 2 ;;
    --port) [ $# -ge 2 ] || { echo "--port 需要一个端口参数" >&2; exit 2; }; PORT="$2"; shift 2 ;;
    --version) [ $# -ge 2 ] || { echo "--version 需要一个版本号" >&2; exit 2; }; VERSION="$2"; shift 2 ;;
    --list) LIST_ONLY=1; shift ;;
    --public) BIND="0.0.0.0"; shift ;;
    --localhost|--bind-local) BIND="127.0.0.1"; shift ;;
    --auto-upgrade) [ $# -ge 2 ] || { echo "--auto-upgrade 需要一个值（daily|off|HH:MM）" >&2; exit 2; }; AUTO_UPGRADE="$2"; shift 2 ;;
    --yes|-y) YES=1; shift ;;
    -h|--help)
      sed -n '2,30p' "$0" 2>/dev/null || echo "见 https://github.com/ybd156/litv/blob/main/docs/deploy/1panel.md"
      exit 0 ;;
    *) echo "未知参数：$1（支持 --dir/--port/--version/--list/--public/--auto-upgrade/--yes）" >&2; exit 2 ;;
  esac
done

say() { printf '\033[36m%s\033[0m\n' "$*"; }
warn() { printf '\033[33m%s\033[0m\n' "$*"; }
die() { printf '\033[31m%s\033[0m\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------- 参数校验
case "$PORT" in *[!0-9]*|'') die "端口必须是 1-65535 的数字：$PORT" ;; esac
if [ "$PORT" -lt 1 ] || [ "$PORT" -gt 65535 ]; then die "端口超出范围 1-65535：$PORT"; fi
case "$BIND" in 127.0.0.1|0.0.0.0) ;; *) die "绑定地址非法：$BIND" ;; esac
case "$DIR" in /*) ;; *) die "安装目录必须是绝对路径：$DIR" ;; esac
case "$DIR" in *$'\n'*|*$'\r'*) die "安装目录含非法控制字符" ;; esac
if command -v realpath >/dev/null 2>&1; then
  CANON_DIR="$(realpath -m -- "$DIR" 2>/dev/null || true)"
  [ -n "$CANON_DIR" ] || die "无法解析安装目录：$DIR"
  [ "$CANON_DIR" != "/" ] || die "安装目录不能是 /"
  [ "$CANON_DIR" = "$DIR" ] || die "安装目录请使用规范路径（$DIR -> $CANON_DIR，不要含 /../ 或 .）"
  DIR="$CANON_DIR"
fi
[ -L "$DIR" ] && die "安装目录不能是符号链接：$DIR"
if [ -e "$DIR" ] && [ ! -d "$DIR" ]; then die "安装目录已存在但不是目录：$DIR"; fi
case "$AUTO_UPGRADE" in
  "") ;;
  daily|on|1|off|0|no) ;;
  weekly) die "--auto-upgrade weekly 不受支持：自动升级目前是每天一次，请用 daily 或 HH:MM（例如 04:30），或先装完再手动配置" ;;
  *) printf '%s' "$AUTO_UPGRADE" | grep -Eq '^([01][0-9]|2[0-3]):[0-5][0-9]$' || die "--auto-upgrade 只支持 daily | off | HH:MM（当前：$AUTO_UPGRADE）" ;;
esac
case "$VERSION" in
  ""|latest) ;;
  *[!0-9.]*|.*|*.|*..*) die "版本号格式非法：$VERSION（应为 x.y.z 或留空）" ;;
  *) printf '%s' "$VERSION" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+$' || die "版本号格式非法：$VERSION（应为 x.y.z）" ;;
esac
case "$IMAGE" in *$'\n'*|*$'\r'*|'') die "镜像名非法" ;; esac

# ---------------------------------------------------------------- 版本列表
# 匿名拉 GHCR 的 tag（包是 public，不需要 docker login）
fetch_tags() {
  local repo="${IMAGE#ghcr.io/}" token
  token="$(curl -fsSL "https://ghcr.io/token?scope=repository:${repo}:pull&service=ghcr.io" 2>/dev/null \
    | sed -n 's/.*"token":"\([^"]*\)".*/\1/p')"
  [ -n "$token" ] || return 1
  curl -fsSL -H "Authorization: Bearer $token" \
    "https://ghcr.io/v2/${repo}/tags/list" 2>/dev/null \
    | grep -o '"tags":\[[^]]*\]' | tr -d '"' \
    | sed 's/tags:\[//; s/\]//' | tr ',' '\n' \
    | grep -E '^[0-9]+\.[0-9]+\.[0-9]+$' || true
}

# 版本号从新到旧
list_versions() { fetch_tags | sort -u -Vr; }

if [ "$LIST_ONLY" = "1" ]; then
  say "==> ${IMAGE} 可用版本（新的在前）"
  V="$(list_versions)"
  if [ -z "$V" ]; then
    die "取不到版本列表（检查到 ghcr.io 的网络）"
  fi
  i=0
  for t in $V; do
    i=$((i + 1))
    if [ "$i" -le 20 ]; then printf '  %s\n' "$t"; fi
  done
  exit 0
fi

# 没指定版本就交互挑一个（从 /dev/tty 读，兼容 curl | bash）
if [ -z "$VERSION" ] && [ "$YES" = "0" ] && [ -r /dev/tty ]; then
  VERS="$(list_versions || true)"
  if [ -n "$VERS" ]; then
    echo
    say "==> 可选版本（新的在前）"
    i=0
    for t in $VERS; do
      i=$((i + 1))
      [ "$i" -le 12 ] || break
      printf '  %2d) %s\n' "$i" "$t"
    done
    DEFAULT_VER="$(printf '%s\n' "$VERS" | head -n1)"
    printf '请选择版本 [1-%s，直接回车 = 最新 %s]: ' "$i" "$DEFAULT_VER" < /dev/tty > /dev/tty
    read -r CHOICE < /dev/tty || CHOICE=""
    case "$CHOICE" in
      "") VERSION="$DEFAULT_VER" ;;
      *[!0-9]*) VERSION="$CHOICE" ;;            # 直接敲了版本号
      *) VERSION="$(printf '%s\n' "$VERS" | sed -n "${CHOICE}p")" ;;
    esac
    [ -n "$VERSION" ] || VERSION="$DEFAULT_VER"
    say "==> 选择 $VERSION"
  else
    warn "取不到版本列表，按最新版安装"
  fi
fi

# 还没定（--yes 直接装 / 没有 tty / 网络取不到列表）→ 默认装「最新正式版」。
# 优先解析成具体版本号（0.1.25 这种），这样编排文件里是确定版本、litv list/upgrade 也对得上；
# 只有 ghcr 的 tag 列表取不到时才退回 latest 标签。
if [ -z "$VERSION" ]; then
  NEWEST="$(list_versions 2>/dev/null | head -n1 || true)"
  VERSION="${NEWEST:-latest}"
  say "==> 默认安装最新版本 ${VERSION}"
fi

if [ "$VERSION" = "latest" ]; then
  die "只拿到 latest 标签，无法确定固定版本。请显式指定 --version x.y.z，或检查到 ghcr.io 的网络后重试"
fi

command -v docker >/dev/null 2>&1 || die "没有 docker。1Panel 里先在「应用商店」装 Docker，或 apt install docker.io"
docker compose version >/dev/null 2>&1 || die "docker 有，但缺 compose 插件（docker compose version 失败）。1Panel 的 Docker 一般自带。"

say "==> 数据目录 $DIR/data"
mkdir -p "$DIR/data"
chown -R 10001:10001 "$DIR/data" 2>/dev/null || warn "改属主失败（非 root？）容器可能报「数据库打不开」"

CFG="$DIR/data/config.yaml"
GENERATED=0
if [ -f "$CFG" ]; then
  say "==> 已有 $CFG，保留不动"
else
  # 管理密码故意不在这里生成：首次打开管理台时由用户自己设（/api/v1/auth/setup）。
  # 随机口令打在终端里会进 shell 历史、还会被当成「反正有密码了」而忘记改。
  say "==> 生成 $CFG（管理密码留空，首次打开管理台时自己设）"
  cat > "$CFG" <<YAML
server:
  host: 0.0.0.0
  port: 28027
  # 1Panel 上没有飞牛网关，必须留空，否则会去 bind 一个不存在的 socket
  gateway_socket: ""
  # 留空 = 管理台直接挂根路径
  prefix: ""
  read_timeout: 30
  write_timeout: 0
  timezone: Asia/Shanghai
  trust_proxy: true
  trusted_proxies:
    - 127.0.0.1/32
    - ::1/128
    - 172.16.0.0/12
    - 10.0.0.0/8
    - 192.168.0.0/16

database:
  path: /app/data/litv.db

auth:
  # 留空则首次启动自动生成并写回；生成后不要再改，否则已下发的播放地址全部失效
  secret: ""
  # 留空 = 首次打开管理台时由你设置（推荐）。
  # 填了明文就固定用它（老部署习惯，改了要 litv restart 才生效）。
  admin_password: ""
  admin_token_hours: 8
  admin_max_sessions: 16
  dev_mode: false

stream:
  cache_dir: /app/data/cache
  max_concurrent: 100
  buffer_size: 32768
  ring_size: 6291456
  user_agent: "LITV/1.0 (docker)"
  upstream_timeout: 15
  direct_enabled: true

transcode:
  enabled: false
  ffmpeg: /usr/bin/ffmpeg
  hwaccel: none
  preset: veryfast

epg:
  enabled: true
  refresh_cron: "0 3 * * *"
  keep_days: 7
  default_urls: []
  max_mb: 200
  max_programmes: 500000

probe:
  enabled: true
  interval_minutes: 30
  timeout_seconds: 8
  concurrency: 4

timeshift:
  enabled: true
  dir: /app/data/timeshift
  segment_mb: 64
  max_segments: 12

remux:
  enabled: true
  ffmpeg: ""
  dir: /app/data/remux
  segment_seconds: 2
  playlist_size: 30
  idle_timeout_seconds: 60

record:
  enabled: true
  dir: /app/data/recordings

alert:
  enabled: false
  webhook_url: ""
  chat_id: ""
  min_interval_minutes: 30

dlna:
  enabled: false
  friendly_name: "LITV 直播"

log:
  level: info
  max_mb: 10
YAML
  GENERATED=1
  chown 10001:10001 "$CFG"
  chmod 600 "$CFG"
fi

say "==> 写编排文件 $DIR/docker-compose.yml"
OLD_COMPOSE=""
if [ -f "$DIR/docker-compose.yml" ]; then
  OLD_COMPOSE="$DIR/docker-compose.yml.bak.$(date +%s)"
  cp -f "$DIR/docker-compose.yml" "$OLD_COMPOSE"
fi
cat > "$DIR/docker-compose.yml" <<YAML
services:
  litv:
    image: $IMAGE:$VERSION
    container_name: litv
    restart: unless-stopped
    ports:
      - "$BIND:$PORT:28027"
    volumes:
      - "$DIR/data:/app/data"
    environment:
      TZ: Asia/Shanghai
    read_only: true
    tmpfs:
      - /tmp:size=64m
    cap_drop:
      - ALL
    security_opt:
      - no-new-privileges:true
    healthcheck:
      test: ["CMD", "curl", "-fsS", "-o", "/dev/null", "http://127.0.0.1:28027/api/v1/health"]
      interval: 30s
      timeout: 5s
      retries: 3
      start_period: 20s
    logging:
      driver: json-file
      options:
        max-size: "10m"
        max-file: "3"
YAML

# 给 litv 管理命令用的状态文件（端口/绑定/镜像仓库），别手工改
conf_escape() { printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'; }
cat > "$DIR/.litv.conf" <<CONF
# 由 install.sh 生成，litv 命令读取它
LITV_DIR="$(conf_escape "$DIR")"
LITV_PORT=$PORT
LITV_BIND="$BIND"
LITV_IMAGE="$IMAGE"
CONF
chmod 600 "$DIR/.litv.conf" 2>/dev/null || true

say "==> 装管理命令 litv"
if [ -z "$CLI_TAG" ]; then
  if [ -n "$VERSION" ] && [ "$VERSION" != "latest" ]; then CLI_TAG="v$VERSION"; else CLI_TAG="v0.1.24"; fi
fi
if [ -z "$CLI_URL" ]; then
  CLI_URL="https://raw.githubusercontent.com/ybd156/litv/${CLI_TAG}/scripts/litv"
fi
CLI_TMP="$(mktemp)"
CLI_OK=0
if curl -fsSL --connect-timeout 15 "$CLI_URL" -o "$CLI_TMP" 2>/dev/null && [ -s "$CLI_TMP" ]; then
  EXPECT_SHA="$CLI_SHA256"
  if [ -z "$EXPECT_SHA" ]; then
    SUMS_URL="https://raw.githubusercontent.com/ybd156/litv/${CLI_TAG}/scripts/SHA256SUMS"
    SUMS_TXT="$(curl -fsSL --connect-timeout 15 "$SUMS_URL" 2>/dev/null || true)"
    EXPECT_SHA="$(printf '%s\n' "$SUMS_TXT" | awk '$2 ~ /(^|\/)litv$/ || $2 ~ /\*litv$/ {print $1; exit}')"
  fi
  if [ -z "$EXPECT_SHA" ]; then
    warn "    取不到 scripts/SHA256SUMS（tag ${CLI_TAG}），拒绝安装未校验的 litv 命令"
  elif ! command -v sha256sum >/dev/null 2>&1 && ! command -v shasum >/dev/null 2>&1; then
    warn "    缺少 sha256sum/shasum，拒绝安装未校验的 litv 命令"
  else
    if command -v sha256sum >/dev/null 2>&1; then GOT_SHA="$(sha256sum "$CLI_TMP" | awk '{print $1}')"; else GOT_SHA="$(shasum -a 256 "$CLI_TMP" | awk '{print $1}')"; fi
    if [ "$GOT_SHA" = "$EXPECT_SHA" ]; then
      CLI_OK=1
    else
      warn "    litv 命令 sha256 不匹配（期望 ${EXPECT_SHA}，实际 ${GOT_SHA}），已丢弃"
    fi
  fi
else
  warn "    下载 litv 命令失败（$CLI_URL）"
fi
if [ "$CLI_OK" = "1" ]; then
  mv -f "$CLI_TMP" "$DIR/litv"
  chmod +x "$DIR/litv"
  if [ -w /usr/local/bin ] || [ "$(id -u)" = "0" ]; then
    ln -sf "$DIR/litv" /usr/local/bin/litv 2>/dev/null && say "    已链到 /usr/local/bin/litv"
  else
    warn "    没权限写 /usr/local/bin，用 $DIR/litv 调用（或手工加 PATH）"
  fi
else
  rm -f "$CLI_TMP"
  warn "    未安装 litv 管理命令；可手工下载 tag ${CLI_TAG} 的 scripts/litv 并核对 SHA256SUMS 后放到 $DIR/litv"
fi

rollback_install() {
  warn "回滚：$1"
  if [ -n "$OLD_COMPOSE" ] && [ -f "$OLD_COMPOSE" ]; then
    cp -f "$OLD_COMPOSE" "$DIR/docker-compose.yml"
    docker compose -f "$DIR/docker-compose.yml" up -d >/dev/null 2>&1 || warn "回滚启动也失败了，请手工检查：docker compose -f $DIR/docker-compose.yml logs --tail 50"
  fi
  exit 1
}

say "==> 拉镜像 $IMAGE:$VERSION"
if ! docker compose -f "$DIR/docker-compose.yml" pull; then
  rollback_install "镜像拉取失败（$IMAGE:$VERSION）"
fi

say "==> 启动"
if ! docker compose -f "$DIR/docker-compose.yml" up -d; then
  docker compose -f "$DIR/docker-compose.yml" logs --tail 30 2>/dev/null || true
  rollback_install "docker compose up 失败"
fi

say "==> 等健康检查（最多 90 秒）"
ok=0
for i in $(seq 1 30); do
  if curl -fsS -o /dev/null "http://127.0.0.1:$PORT/api/v1/health" 2>/dev/null; then ok=1; break; fi
  sleep 3
done

echo
if [ "$ok" = "1" ]; then
  say "✅ 起来了"
else
  warn "⚠️  健康检查没通过，先看日志："
  docker compose -f "$DIR/docker-compose.yml" logs --tail 30 2>/dev/null || true
  echo "   docker compose -f $DIR/docker-compose.yml logs --tail 50"
fi

# 顺手开自动升级
if [ -n "$AUTO_UPGRADE" ]; then
  AT="04:30"
  case "$AUTO_UPGRADE" in
    daily|on|1) AT="04:30" ;;
    off|0|no) AT="" ;;
    *) AT="$AUTO_UPGRADE" ;;
  esac
  if [ -x "$DIR/litv" ]; then
    if [ -n "$AT" ]; then
      say "==> 开自动升级（每天 $AT）"
      "$DIR/litv" auto on "$AT" || warn "自动升级没开成，可稍后手工：litv auto on"
    else
      say "==> 关闭自动升级"
      "$DIR/litv" auto off || true
    fi
  fi
fi

echo
echo "  管理台：   http://127.0.0.1:$PORT/   （默认只绑本机，用 1Panel 反代对外）"
if [ "$BIND" = "0.0.0.0" ]; then
  echo "            （已绑 0.0.0.0，同网段可直接访问 http://<服务器IP>:$PORT/）"
fi
echo "  安装目录： $DIR"
if [ "$GENERATED" = "1" ]; then
  echo "  管理密码： 首次打开管理台时自己设（$CFG 里的 admin_password 留空）"
else
  echo "  管理密码： 沿用你原来的（$CFG）"
fi
echo
echo "下一步："
echo "  1) 1Panel → 网站 → 反向代理到 http://127.0.0.1:$PORT"
echo "  2) 反代配置里补：proxy_read_timeout 3600s;  proxy_buffering off;"
echo "  3) 登录管理台，导入你自己的源（本项目不内置任何直播源）"
echo
echo "日常运维（装好了一个 litv 命令）："
echo "  litv status            看容器与健康状态"
echo "  litv list              列出可用版本（* 标当前）"
echo "  litv upgrade           升到最新版（起不来会自动回滚）"
echo "  litv upgrade 0.1.24    指定版本 / 回滚"
echo "  litv auto on           打开每天自动升级（off 关闭，status 查看）"
echo "  litv logs -n 200       看日志"
