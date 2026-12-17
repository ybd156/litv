#!/usr/bin/env bash
# =============================================================================
# LITV 服务端 · 卸载（1Panel / 任意用 install.sh 装的环境）
#
# 用法：
#   curl -fsSL https://raw.githubusercontent.com/ybd156/litv/main/scripts/uninstall.sh | bash
#   # 想连数据一起删（非交互必须加 --yes）：
#   curl -fsSL .../uninstall.sh | bash -s -- --purge --yes
#
# 参数：
#   --dir <路径>     安装目录（默认读 /opt/litv，其次当前目录；再不行用 /opt/litv）
#   --purge          连 <dir>/data（数据库 + 配置 + 录播 + 时移缓存）一起删
#   --keep-image     保留本地镜像（默认顺手删掉，省空间）
#   --yes            不问，直接执行（无 TTY 时必须显式给出，否则中止）
#
# 默认行为（不带 --purge）：
#   停容器 → 删容器/网络 → 关自动升级 → 删 litv 命令 → 保留数据目录并告诉你路径。
#   也就是「卸载程序、留住数据」，重装后把 data/ 放回去就能恢复。
#
# 安全护栏：
#   - 路径经 realpath -m 规范化，拒绝符号链接，拒绝 /opt/../ 这类绕行
#   - 只允许批准安装根（/opt/litv、/srv/litv、$HOME/litv 等）及其下的 litv 目录
#   - 任何删除（包括非 --purge）前都要求目录内存在 LITV 的 docker-compose.yml
#   - .litv.conf 逐行白名单解析，不 source（避免以 root 执行任意代码）
#   - 无 TTY 且未给 --yes 时中止
# =============================================================================
set -eEuo pipefail
trap 'printf "\033[31m✗ 第 %s 行失败（退出码 %s）。把上面最后几行贴回来即可定位。\033[0m\n" "$LINENO" "$?" >&2' ERR

DIR=""
PURGE=0
KEEP_IMAGE=0
YES=0
UNIT_NAME="litv-upgrade"
LITV_IMAGE="ghcr.io/ybd156/litv"
LITV_PORT="28027"
LITV_VERSION=""

while [ $# -gt 0 ]; do
  case "$1" in
    --dir)
      [ $# -ge 2 ] || { echo "--dir 需要一个路径参数" >&2; exit 2; }
      DIR="$2"; shift 2 ;;
    --purge) PURGE=1; shift ;;
    --keep-image) KEEP_IMAGE=1; shift ;;
    --yes|-y) YES=1; shift ;;
    -h|--help) sed -n '2,28p' "$0"; exit 0 ;;
    *) echo "未知参数：$1（支持 --dir/--purge/--keep-image/--yes）" >&2; exit 2 ;;
  esac
done

say()  { printf '\033[36m%s\033[0m\n' "$*"; }
warn() { printf '\033[33m%s\033[0m\n' "$*"; }
die()  { printf '\033[31m%s\033[0m\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------- 定位安装目录
if [ -z "$DIR" ]; then
  if [ -f /opt/litv/.litv.conf ]; then
    DIR="/opt/litv"
  elif [ -f ./docker-compose.yml ] && grep -q 'ghcr.io/ybd156/litv' ./docker-compose.yml; then
    DIR="$(pwd)"
  else
    DIR="/opt/litv"
  fi
fi

# 规范化：拒绝符号链接与魔法路径，所有后续判断都用 DIR 的规范绝对路径
[ -L "$DIR" ] && die "拒绝操作：$DIR 是符号链接。请指向真实安装目录。"
command -v realpath >/dev/null 2>&1 || die "缺少 realpath（coreutils），无法规范化路径"
CANON="$(realpath -m -- "$DIR" 2>/dev/null || true)"
[ -n "$CANON" ] && [ "$CANON" != "/" ] || die "拒绝操作：无法规范化路径 $DIR"
case "$CANON" in
  *'/../'*|*/..|*/./*|*/.) die "拒绝操作：路径 $DIR 规范化后仍含相对段（$CANON）" ;;
esac
[ "$CANON" = "$DIR" ] || die "拒绝操作：$DIR 与实际路径 $CANON 不一致（可能含 /../ 或符号链接），请使用规范路径。"
DIR="$CANON"
[ -L "$DIR" ] && die "拒绝操作：$DIR 是符号链接"

# .litv.conf 只按白名单 key=value 解析，绝不 source（这是 root 执行的文件）
parse_litv_conf() {
  local file="$1" line key val
  while IFS= read -r line || [ -n "$line" ]; do
    line="${line%$'\r'}"
    case "$line" in ''|'#'*) continue ;; esac
    case "$line" in *=*) ;; *) continue ;; esac
    key="${line%%=*}"
    val="${line#*=}"
    # 去掉配对的首尾引号
    case "$val" in
      \"*\") val="${val#\"}"; val="${val%\"}" ;;
      \'*\') val="${val#\'}"; val="${val%\'}" ;;
    esac
    case "$key" in
      LITV_PORT)
        case "$val" in *[!0-9]*|'') warn "忽略非法 LITV_PORT: $val" ;; *)
          if [ "$val" -ge 1 ] && [ "$val" -le 65535 ]; then LITV_PORT="$val"; fi ;;
        esac ;;
      LITV_VERSION)
        case "$val" in *[!0-9A-Za-z._-]*|'') warn "忽略非法 LITV_VERSION: $val" ;; *) LITV_VERSION="$val" ;; esac ;;
      LITV_DIR|LITV_BIND|LITV_SUBNET|LITV_BACKEND)
        : # 已知字段，卸载不依赖其值
        ;;
      *) : ;; # 未知键忽略
    esac
  done < "$file"
}

if [ -f "$DIR/.litv.conf" ] && [ ! -L "$DIR/.litv.conf" ]; then
  parse_litv_conf "$DIR/.litv.conf"
fi

COMPOSE="$DIR/docker-compose.yml"

# ---------------------------------------------------------------- 安全护栏
is_approved_path() {
  local d="$1"
  [ -L "$d" ] && return 1
  case "$d" in
    /opt/litv|/srv/litv) return 0 ;;
    /opt|/opt/|/srv|/srv/|/usr|/usr/|/home|/root|/etc|/var|/var/|/tmp|/) return 1 ;;
    /etc/*|/usr/*|/bin/*|/sbin/*|/lib/*|/lib64/*|/boot/*|/dev/*|/proc/*|/sys/*|/run/*|/root|/root/*) return 1 ;;
  esac
  if [ -n "${HOME:-}" ] && [ "${HOME}" != "/" ]; then
    case "$d" in
      "${HOME}/litv"|"${HOME}/.litv") return 0 ;;
    esac
  fi
  # 其他自定义目录：末段必须正好是 litv，且至少有 2 层
  [ "$(basename -- "$d")" = "litv" ] || return 1
  local depth; depth="$(printf '%s' "$d" | tr -cd '/' | wc -c)"
  [ "$depth" -ge 2 ]
}

is_install_dir() {
  local d="$1"
  [ -d "$d" ] && [ ! -L "$d" ] || return 1
  [ -f "$d/docker-compose.yml" ] && [ ! -L "$d/docker-compose.yml" ] || return 1
  grep -Fq 'ghcr.io/ybd156/litv' "$d/docker-compose.yml"
}

if ! is_approved_path "$DIR"; then
  die "拒绝操作：$DIR 不在批准的 LITV 安装根白名单内（允许 /opt/litv、/srv/litv、\$HOME/litv，或末段为 litv 的自定义目录）。"
fi

if [ ! -d "$DIR" ]; then
  warn "$DIR 不存在，可能已经卸载过了"
  if [ "$PURGE" = "1" ]; then die "没有可删的数据目录"; fi
  exit 0
fi

# 任何删除动作之前都必须先证明这是 LITV 安装目录
if ! is_install_dir "$DIR"; then
  die "$DIR 里没有 LITV 的 docker-compose.yml（或它是符号链接），拒绝卸载/删除。确认路径后用 --dir 再试。"
fi

# 从编排文件里取镜像 tag（仅用于展示与删镜像）
VERSION="$(sed -n 's/^[[:space:]]*image:[[:space:]]*[^:]*:\(.*\)$/\1/p' "$COMPOSE" 2>/dev/null | head -n1 || true)"
VERSION="${VERSION:-$LITV_VERSION}"
case "$VERSION" in *[!0-9A-Za-z._-]*) VERSION="" ;; esac

# ---------------------------------------------------------------- 确认
say "==> 即将卸载"
echo "    安装目录： $DIR"
echo "    镜像版本： ${VERSION:-未知}"
if [ "$PURGE" = "1" ]; then
  echo "    数据目录： $DIR/data  —— ⚠️  会被删除（数据库、配置、录播、时移缓存）"
else
  echo "    数据目录： $DIR/data  —— 保留"
fi

if [ "$YES" != "1" ]; then
  if [ -r /dev/tty ] && [ -t 0 ] || [ -r /dev/tty ]; then
    printf '继续？输入 yes 回车确认：' > /dev/tty 2>/dev/null || true
    ANS=""
    if [ -r /dev/tty ]; then read -r ANS < /dev/tty || ANS=""; fi
    [ "$ANS" = "yes" ] || { echo "已取消"; exit 0; }
  else
    die "无交互终端：请显式加 --yes 确认后再执行卸载。"
  fi
fi

# ---------------------------------------------------------------- 关自动升级
# 只清理确实属于本应用的条目/单元文件
say "==> 关闭自动升级"
if command -v systemctl >/dev/null 2>&1; then
  for unit in "/etc/systemd/system/$UNIT_NAME.service" "/etc/systemd/system/$UNIT_NAME.timer"; do
    if [ -f "$unit" ] && grep -Eq '/litv|litv-upgrade' "$unit"; then
      rm -f -- "$unit"
    fi
  done
  systemctl disable --now "$UNIT_NAME.timer" >/dev/null 2>&1 || true
  systemctl daemon-reload >/dev/null 2>&1 || true
fi
if command -v crontab >/dev/null 2>&1; then
  if crontab -l 2>/dev/null | grep -Eq '(# litv-upgrade-managed|litv-upgrade|(^|[[:space:]/])litv[^[:space:]]*[[:space:]]+upgrade[[:space:]]+--auto)'; then
    ( crontab -l 2>/dev/null | grep -Ev '(# litv-upgrade-managed|litv-upgrade|(^|[[:space:]/])litv[^[:space:]]*[[:space:]]+upgrade[[:space:]]+--auto)' ) | crontab - 2>/dev/null || true
  fi
fi

# ---------------------------------------------------------------- 停容器
if command -v docker >/dev/null 2>&1; then
  say "==> 停止并删除容器"
  docker compose -f "$COMPOSE" down --remove-orphans || warn "docker compose down 失败，容器可能还在（docker ps 看一下）"
else
  warn "没有 docker，跳过容器清理"
fi

# ---------------------------------------------------------------- 删镜像
if [ "$KEEP_IMAGE" != "1" ] && [ -n "${VERSION:-}" ] && command -v docker >/dev/null 2>&1; then
  say "==> 删除镜像 $LITV_IMAGE:$VERSION"
  docker rmi "$LITV_IMAGE:$VERSION" >/dev/null 2>&1 || warn "镜像没删掉（可能在用或已不存在）"
fi

# ---------------------------------------------------------------- 删 litv 命令
if [ -L /usr/local/bin/litv ] || [ -f /usr/local/bin/litv ]; then
  say "==> 删除 /usr/local/bin/litv"
  rm -f -- /usr/local/bin/litv
fi

# ---------------------------------------------------------------- 数据与目录
if [ "$PURGE" = "1" ]; then
  # 再校验一次：删除瞬间之前目录仍是真实 LITV 安装目录
  if ! is_install_dir "$DIR" || [ -L "$DIR" ]; then
    die "目录状态在卸载过程中发生变化，停止删除：$DIR"
  fi
  say "==> 删除整个安装目录 $DIR"
  rm -rf --one-file-system -- "$DIR"
  echo
  printf '\033[32m%s\033[0m\n' "✅ 已卸载，数据也删了"
else
  # 只删程序部分，data/ 留着
  say "==> 删除编排与命令文件（保留 data/）"
  [ -f "$COMPOSE" ] && rm -f -- "$COMPOSE"
  [ -f "$DIR/.litv.conf" ] && [ ! -L "$DIR/.litv.conf" ] && rm -f -- "$DIR/.litv.conf"
  [ -f "$DIR/litv" ] && [ ! -L "$DIR/litv" ] && rm -f -- "$DIR/litv"
  for f in "$DIR"/docker-compose.yml.bak.*; do
    [ -e "$f" ] && [ ! -L "$f" ] && rm -f -- "$f"
  done
  echo
  printf '\033[32m%s\033[0m\n' "✅ 已卸载，数据保留在 $DIR/data"
  echo
  echo "  重装：跑 install.sh 时指定同一个目录，例如"
  echo "    curl -fsSL https://raw.githubusercontent.com/ybd156/litv/main/scripts/install.sh | bash -s -- --dir $DIR"
  echo "  彻底删除（不可恢复）："
  echo "    rm -rf -- $DIR"
fi

echo
echo "如果 1Panel 里建过反代，记得去「网站 → 反向代理」把那条也删掉（脚本不动面板数据）。"
