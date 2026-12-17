#!/usr/bin/env bash
# =============================================================================
# 推送前自检
#
# 为什么要有这个：这个仓库的 CI 一轮要 10 分钟以上（native 构建更久），
# 而最近的失败里有好几次是**本地就能查出来的低级错误**——
# YAML 语法错、shell 续行被注释截断、工作流表达式写错。
# 拿 CI 当语法检查器太贵了，推之前先跑这个。
#
# 检查内容：
#   1. 所有 .github/workflows/*.yml 能被 YAML 解析
#   2. 所有 .sh 脚本，以及无扩展名但带 bash shebang 的脚本（scripts/litv、
#      packaging/fnos/cmd/*、packaging/fnos/wizard/* 等）bash -n 通过
#   3. 所有 .py 脚本语法正确
#   4. 上述 shell 脚本里没有「注释插进续行命令」
#
# 用法：./tools/checks/preflight.sh
# =============================================================================
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT" || exit 1

# Windows 的 Git Bash 里通常只有 python，没有 python3
PY=""
for c in python3 python; do
  if command -v "$c" >/dev/null 2>&1; then PY="$c"; break; fi
done

fail=0
say() { printf '\n\033[36m==> %s\033[0m\n' "$*"; }
ok()  { printf '\033[32m[ok]\033[0m %s\n' "$*"; }
bad() { printf '\033[31m[FAIL]\033[0m %s\n' "$*"; fail=1; }

# ---------------------------------------------------------------- 1. YAML
say "检查工作流 YAML"
if [ -z "$PY" ]; then
  echo "  （没有 python，跳过 YAML 检查）"
elif ! "$PY" -c "import yaml" >/dev/null 2>&1; then
  # 「有 python 但没装 PyYAML」必须和「YAML 真写坏了」区分开。
  # 以前这里不区分：缺依赖时每个工作流都报「解析失败」，
  # 于是「装个包就好」和「门禁文件真的坏了」在日志里长得一模一样。
  # CI 里由 LITV_STRICT_YAML=1 强制为失败（build-check 会先装 PyYAML），
  # 本地则只提示，不让人为了跑一次预检先装一堆东西。
  if [ "${LITV_STRICT_YAML:-0}" = "1" ]; then
    bad "缺少 PyYAML，无法解析工作流 YAML（CI 里必须装：python3 -m pip install pyyaml==6.0.2）"
  else
    echo "  （缺少 PyYAML，跳过工作流 YAML 检查；CI 会强制检查。本地装：pip install pyyaml）"
  fi
else
  for f in .github/workflows/*.yml; do
    [ -f "$f" ] || continue
    if "$PY" -c "import yaml,sys; yaml.safe_load(open(sys.argv[1],encoding='utf-8'))" "$f" 2>/dev/null; then
      ok "$f"
    else
      bad "$f YAML 解析失败"
      "$PY" -c "import yaml,sys; yaml.safe_load(open(sys.argv[1],encoding='utf-8'))" "$f" 2>&1 | tail -3
    fi
  done
  # PyYAML 对重复键静默取最后一个值；GitHub Actions 会以 workflow file issue
  # 直接拒绝整个工作流。必须单独检查重复键，否则就会出现「YAML 解析通过、
  # CI 连 job 都起不来」的假绿灯。
  if "$PY" tools/checks/check-yaml-duplicate-keys.py; then
    ok "YAML 重复键检查通过"
  else
    bad "YAML 存在重复键（GitHub 会拒绝整个工作流）"
  fi
fi

# ---------------------------------------------------------------- 2. bash -n
say "检查 shell 脚本语法"
# 先收 .sh，再收无扩展名但 shebang 是 bash/sh 的脚本（scripts/litv、fnOS 生命周期脚本、向导等）。
# 用 bash -n 本身判断可解析性，不依赖扩展名。
list_shell_files() {
  find . -name '*.sh' -not -path './.git/*' -not -path '*/node_modules/*' -not -path '*/build/*' 2>/dev/null
  while IFS= read -r f; do
    case "$f" in
      *.sh) continue ;;
    esac
    [ -f "$f" ] || continue
    head_line=$(head -n 1 "$f" 2>/dev/null || true)
    case "$head_line" in
      '#!/bin/bash'*|'#!/usr/bin/env bash'*|'#!/bin/sh'*|'#!/usr/bin/env sh'*) printf '%s\n' "$f" ;;
    esac
  done < <(find scripts packaging/fnos/cmd packaging/fnos/wizard tools build/test -type f \
             -not -path '*/node_modules/*' -not -path '*/build/*' 2>/dev/null)
}
mapfile -t SHELL_FILES < <(list_shell_files | sort -u)
if [ "${#SHELL_FILES[@]}" -eq 0 ]; then
  bad "没有找到任何 shell 脚本，预检失去了意义"
fi
for f in "${SHELL_FILES[@]}"; do
  if bash -n "$f" 2>/dev/null; then
    ok "$f"
  else
    bad "$f bash -n 失败"
    bash -n "$f" 2>&1 | head -3
  fi
done

# ---------------------------------------------------------------- 3. python 语法
say "检查 python 脚本语法"
while IFS= read -r f; do
  if "$PY" -m py_compile "$f" 2>/dev/null; then
    ok "$f"
  else
    bad "$f 语法错误"
    "$PY" -m py_compile "$f" 2>&1 | tail -3
  fi
done < <(find tools -name '*.py' -not -path '*/.git/*' 2>/dev/null)

# ---------------------------------------------------------------- 4. 续行注释
say "检查续行命令里有没有插注释"
if [ "${#SHELL_FILES[@]}" -gt 0 ]; then
  if "$PY" tools/checks/check-continuation.py "${SHELL_FILES[@]}"; then
    ok "续行检查通过"
  else
    bad "有注释插在续行命令里"
  fi
fi

# ---------------------------------------------------------------- 结果
echo
if [ "$fail" -ne 0 ]; then
  printf '\033[31m预检失败，先修再推。\033[0m\n'
  exit 1
fi
printf '\033[32m预检全部通过，可以推送。\033[0m\n'
