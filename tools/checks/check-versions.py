#!/usr/bin/env python3
"""检查发版版本号在所有位置是否一致且构建号递增。

版本号必须同步的位置（AGENTS.md §11）：
  - packaging/fnos/manifest            version
  - android/app/build.gradle.kts       versionName
  - ios/project.yml                    CFBundleShortVersionString
  - .github/workflows/release.yml      DEFAULT_VERSION
  - .github/workflows/docker-image.yml DEFAULT_VERSION
  - docker-compose.yml                 build args VERSION
  - docker-compose.image.yml           默认 LITV_VERSION
  - CHANGELOG.md                       最新的 ## [x.y.z]

构建号（versionCode / CFBundleVersion）必须递增：
  - 仓库内 tools/checks/build-numbers.json 记录「最近一次已写入仓库的版本 + 构建号」。
  - 版本号未变时，构建号必须与该记录一致；
  - 版本号前进时，构建号必须严格大于记录值（同一版本内可以继续加大，但发新版不能回退）。
  - 新发一版时同步更新这个文件。

用法：
    python3 tools/checks/check-versions.py
    python3 tools/checks/check-versions.py --expect 0.1.24
    python3 tools/checks/check-versions.py --check-tag   # 需联网：tag 已存在则失败

`--expect` 用于发版：把 tag 推出来的版本号和上面所有位置对齐。
有不一致时返回 1。所有路径都相对仓库根目录推出来，不依赖当前目录。
"""

from __future__ import annotations

import json
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

# (文件, 提取版本号的正则, 位置说明)
CHECKS = [
    ("packaging/fnos/manifest", r"^version\s*=\s*(\S+)", "version"),
    ("android/app/build.gradle.kts", r'versionName\s*=\s*"([^"]+)"', "versionName"),
    ("ios/project.yml", r'CFBundleShortVersionString:\s*"?([^"\s]+)"?', "CFBundleShortVersionString"),
    (".github/workflows/release.yml", r'DEFAULT_VERSION:\s*"?([^"\s]+)"?', "DEFAULT_VERSION"),
    (".github/workflows/docker-image.yml", r'^\s+DEFAULT_VERSION:\s*"?([^"\s]+)"?', "DEFAULT_VERSION"),
    ("docker-compose.yml", r'^\s+VERSION:\s*"([^"]+)"', "build args VERSION"),
    ("docker-compose.image.yml", r"LITV_VERSION:-([^}]+)\}", "默认 LITV_VERSION"),
    ("CHANGELOG.md", r"^##\s*\[([0-9][^\]]*)\]", "最新的 ## [x.y.z]"),
]

# (文件, 提取构建号的正则, 位置说明)
BUILD_NUMBERS = [
    ("android/app/build.gradle.kts", r"^\s*versionCode\s*=\s*(\d+)", "versionCode"),
    ("ios/project.yml", r'CFBundleVersion:\s*"?(\d+)"?', "CFBundleVersion"),
]

BASELINE = "tools/checks/build-numbers.json"


def extract(rel: str, pattern: str) -> str | None:
    path = ROOT / rel
    if not path.exists():
        print(f"[错误] 找不到文件：{rel}")
        return None
    text = path.read_text(encoding="utf-8", errors="replace")
    m = re.search(pattern, text, re.M)
    if not m:
        return None
    return m.group(1).strip().strip("\"'")


def parse_expect(argv: list[str]) -> str | None:
    """取出 --expect 的值（兼容 --expect=1.2.3 与 --expect 1.2.3 两种写法）。"""
    for i, arg in enumerate(argv):
        if arg == "--expect" and i + 1 < len(argv):
            return argv[i + 1].strip().lstrip("v")
        if arg.startswith("--expect="):
            return arg.split("=", 1)[1].strip().lstrip("v")
    return None


def ver_tuple(v: str) -> tuple[int, ...] | None:
    if not re.fullmatch(r"\d+(\.\d+){2}", v):
        return None
    return tuple(int(x) for x in v.split("."))


def check_tags(tag: str) -> bool:
    """--check-tag：远端已有同名 tag 说明版本号已发布，不能复用。"""
    try:
        out = subprocess.run(
            ["git", "ls-remote", "--tags", "origin", f"refs/tags/{tag}"],
            cwd=ROOT, capture_output=True, text=True, timeout=30,
        )
    except Exception as exc:  # noqa: BLE001
        print(f"[警告] 无法查询远端 tag（{exc}），跳过已发布检查")
        return True
    if out.returncode != 0:
        print(f"[警告] git ls-remote 失败，跳过已发布检查：{out.stderr.strip()[:200]}")
        return True
    if out.stdout.strip():
        print(f"[错误] tag {tag} 已存在于远端：已发布的版本号不能复用，请提升版本号。")
        return False
    print(f"[OK] 远端尚无 tag {tag}")
    return True


def main() -> int:
    argv = sys.argv[1:]
    expect = parse_expect(argv)
    found: dict[str, str] = {}
    missing = False
    for rel, pattern, label in CHECKS:
        value = extract(rel, pattern)
        if not value:
            print(f"[错误] {rel}: 找不到 {label}")
            missing = True
            continue
        found[f"{rel} [{label}]"] = value
        print(f"{rel}: {label} = {value}")

    if missing:
        return 1

    versions = set(found.values())
    if len(versions) != 1:
        print("[错误] 版本号不一致（AGENTS.md §11 要求这些位置同步）：")
        for rel, value in found.items():
            print(f"   {value:<10} {rel}")
        return 1

    actual = versions.pop()
    if ver_tuple(actual) is None:
        print(f"[错误] 版本号 {actual!r} 不是 x.y.z 格式")
        return 1

    # ---- 构建号：存在、为正整数、相对于仓库基线递增 ----
    builds: dict[str, int] = {}
    for rel, pattern, label in BUILD_NUMBERS:
        raw = extract(rel, pattern)
        if not raw:
            print(f"[错误] {rel}: 找不到 {label}")
            return 1
        value = int(raw)
        if value <= 0:
            print(f"[错误] {rel}: {label} 必须是正整数，当前 {value}")
            return 1
        builds[label] = value
        print(f"{rel}: {label} = {value}")

    base_path = ROOT / BASELINE
    if not base_path.exists():
        print(f"[错误] 找不到构建号基线 {BASELINE}（记录最近一次写入仓库的版本与构建号）")
        return 1
    try:
        base = json.loads(base_path.read_text(encoding="utf-8"))
        base_ver = str(base["version"])
        base_builds = {k: int(base[k]) for k in builds}
    except Exception as exc:  # noqa: BLE001
        print(f"[错误] {BASELINE} 格式不对：{exc}")
        return 1

    if actual == base_ver:
        for label, value in builds.items():
            if value != base_builds[label]:
                print(f"[错误] 版本 {actual} 未变，但 {label} 从基线 {base_builds[label]} 变成了 {value}；"
                      f"同步更新 {BASELINE} 或保持构建号稳定")
                return 1
        print(f"[OK] 构建号与仓库基线 {base_ver} 一致")
    elif ver_tuple(actual) > ver_tuple(base_ver):
        for label, value in builds.items():
            if value <= base_builds[label]:
                print(f"[错误] 版本从 {base_ver} 升到 {actual}，但 {label}={value} 没有大于基线 {base_builds[label]}；"
                      f"递增后同步更新 {BASELINE}")
                return 1
        print(f"[错误] 版本已从基线 {base_ver} 升到 {actual}，构建号递增正确，"
              f"但 {BASELINE} 还没更新到该版本（应写 {actual} + {builds}）")
        return 1
    else:
        print(f"[错误] 版本 {actual} 低于仓库基线 {base_ver}，版本号不能回退")
        return 1

    if expect and actual != expect:
        # 这一条比"位置自洽"更重要：所有位置可以一起停在旧版本，
        # 那样 tag 是新版本、产物里的「关于」却是旧版本。
        print(f"[错误] 本次发版版本是 {expect}，但仓库里所有位置都是 {actual}。")
        print("       发版前请同步：manifest / versionName / CFBundleShortVersionString /")
        print("       release.yml & docker-image.yml DEFAULT_VERSION / docker-compose*.yml /")
        print(f"       CHANGELOG 顶部 / {BASELINE}。")
        return 1

    for arg in argv:
        if arg == "--check-tag":
            if not check_tags(f"v{expect or actual}"):
                return 1

    suffix = f"（与本次发版 {expect} 一致）" if expect else ""
    print(f"[OK] 版本号一致：{actual}{suffix}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
