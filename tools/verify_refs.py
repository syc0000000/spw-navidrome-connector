#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
静态自检：插件编译产物引用的每个「类 / 方法 / 字段」在宿主的类里是否真的存在。

为什么需要：Kotlin + Compose 编译器插件是按<b>它自己那版</b> Compose 运行时生成代码的，
而运行时用的是宿主打包的那一版。生成代码里只要有一个方法在宿主运行时里不存在，
插件一加载就会 NoSuchMethodError。这里在打包前把这种错全部拦下来。

用法：
    python tools/verify_refs.py [--classes build/classes]
"""
from __future__ import annotations

import argparse
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
from cf import CF  # noqa: E402

HOST_JAR = Path(r"C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows\app\ffmpeg-x64.dll")
JDK_PREFIXES = ("java/", "javax/", "jdk/", "sun/", "com/sun/", "org/w3c/", "org/xml/")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--classes", default=str(ROOT / "build" / "classes"))
    parser.add_argument("--host", default=str(HOST_JAR))
    args = parser.parse_args()

    classes_dir = Path(args.classes)
    ours = {p.relative_to(classes_dir).as_posix(): p.read_bytes() for p in classes_dir.rglob("*.class")}
    host_zip = zipfile.ZipFile(args.host)
    host_names = {i.filename for i in host_zip.infolist() if i.filename.endswith(".class")}

    parsed: dict[str, CF | None] = {}

    def load(name: str) -> CF | None:
        key = name if name.endswith(".class") else name + ".class"
        if key in parsed:
            return parsed[key]
        cf = None
        try:
            if key in ours:
                cf = CF(ours[key])
            elif key in host_names:
                cf = CF(host_zip.read(key))
        except Exception:
            cf = None
        parsed[key] = cf
        return cf

    def members(cf: CF) -> set[tuple[str, str]]:
        out = {(m["name"], m["desc"]) for m in cf.methods}
        out |= {(f["name"], f["desc"]) for f in cf.fields}
        return out

    def find_member(owner: str, name: str, desc: str, depth: int = 0, seen: set[str] | None = None) -> bool:
        seen = seen or set()
        if owner in seen or depth > 12:
            return False
        seen.add(owner)
        cf = load(owner)
        if cf is None:
            return False
        if (name, desc) in members(cf):
            return True
        parents = []
        if cf.super and cf.super != "java/lang/Object":
            parents.append(cf.super.replace(".", "/"))
        parents += [i.replace(".", "/") for i in getattr(cf, "interfaces", [])]
        for p in parents:
            if p.startswith(JDK_PREFIXES):
                return True  # JDK 父类（如 Enum.name()）无法从宿主 JAR 校验，按存在处理
            if find_member(p, name, desc, depth + 1, seen):
                return True
        return False

    problems: list[str] = []
    checked = 0
    for path, data in sorted(ours.items()):
        try:
            cf = CF(data)
        except Exception as exc:  # noqa: BLE001
            problems.append(f"{path}: 解析失败 {exc}")
            continue
        for idx, entry in enumerate(cf.cp):
            if not entry:
                continue
            tag = entry[0]
            if tag == 7:  # Class
                name = cf.cp[entry[1]][1].replace(".", "/")
                if name.startswith(JDK_PREFIXES) or name.startswith("["):
                    continue
                checked += 1
                if load(name) is None:
                    problems.append(f"{path}: 引用了不存在的类 {name}")
            elif tag in (9, 10, 11):  # Fieldref / Methodref / InterfaceMethodref
                cls_i, nat_i = entry[1]
                owner = cf.cp[cf.cp[cls_i][1]][1].replace(".", "/")
                nat = cf.cp[nat_i][1]
                name = cf.cp[nat[0]][1]
                desc = cf.cp[nat[1]][1]
                if owner.startswith(JDK_PREFIXES) or owner.startswith("["):
                    continue
                checked += 1
                if load(owner) is None:
                    problems.append(f"{path}: 引用了不存在的类 {owner}（成员 {name}{desc}）")
                elif not find_member(owner, name, desc):
                    problems.append(f"{path}: {owner} 里没有 {name}{desc}")

    print(f"检查 {len(ours)} 个插件类、{checked} 处引用")
    if problems:
        print(f"✗ 发现 {len(problems)} 处问题：")
        for p in problems[:60]:
            print("   ", p)
        return 1
    print("✓ 插件引用的宿主符号全部存在")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
