#!/usr/bin/env python3
"""拒绝 YAML 重复键。

PyYAML 的 safe_load 遇到重复键会静默保留最后一个值，导致「本地解析通过、
GitHub Actions 却报 startup_failure」的假绿灯（2026-12-17 实际踩过：
native-build.yml 重复 steps、device-ipa.yml 重复 timeout-minutes、
edge-deploy.yml 重复 with）。

用法：
    python3 tools/checks/check-yaml-duplicate-keys.py [file ...]
不给参数时检查工作流、Compose 与 ios/project.yml。
"""
from __future__ import annotations

import glob
import sys

import yaml


class UniqueKeyLoader(yaml.SafeLoader):
    pass


def _construct_unique_mapping(loader: yaml.SafeLoader, node: yaml.MappingNode, deep: bool = False):
    mapping = {}
    for key_node, value_node in node.value:
        key = loader.construct_object(key_node, deep=deep)
        if key in mapping:
            line = key_node.start_mark.line + 1
            raise ValueError(f"重复键 {key!r}（第 {line} 行）")
        mapping[key] = loader.construct_object(value_node, deep=deep)
    return mapping


UniqueKeyLoader.add_constructor(
    yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG,
    _construct_unique_mapping,
)


def main(argv: list[str]) -> int:
    files = argv[1:] or sorted(
        glob.glob(".github/workflows/*.yml")
        + glob.glob(".github/workflows/*.yaml")
        + ["ios/project.yml", "docker-compose.yml", "docker-compose.image.yml"]
    )
    if not files:
        print("没有找到需要检查的 YAML 文件")
        return 1
    failed = False
    for path in files:
        try:
            with open(path, encoding="utf-8") as fh:
                yaml.load(fh, Loader=UniqueKeyLoader)
        except FileNotFoundError:
            print(f"[FAIL] {path}: 文件不存在")
            failed = True
        except Exception as exc:  # noqa: BLE001 - 报告任意解析错误
            print(f"[FAIL] {path}: {exc}")
            failed = True
        else:
            print(f"[ok] {path}")
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
