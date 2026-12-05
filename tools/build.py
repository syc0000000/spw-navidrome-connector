#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
插件打包器：抽取宿主编译期 classpath → javac(JDK 25) → 组装并自检 .spmod。

用法：
    python tools/build.py            # 抽取 + 编译 + 打包 + 自检
    python tools/build.py --no-clean # 保留 build/classes
    python tools/build.py --package-only --classes-dir build/classes

产物：build/dist/plugin-<pluginId>-<version>.spmod（就是 ZIP）。

.spmod 结构（宿主解压后的插件目录）：
    META-INF/MANIFEST.MF                       根 manifest（PF4J 读它）
    classes/**                                 编译产物 + 资源 + META-INF/{MANIFEST.MF,extensions.idx,services/*}
    LICENSE / THIRD_PARTY.md
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

for _stream in (sys.stdout, sys.stderr):
    try:
        _stream.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

ROOT = Path(__file__).resolve().parent.parent
TOOLS = ROOT / "tools"
CACHE = TOOLS / ".cache"
HOST_COMPILE_JAR = CACHE / "host-compile.jar"
KOTLIN_CACHE = CACHE / "kotlin"
KOTLIN_COMPILER = KOTLIN_CACHE / "kotlin-compiler-embeddable-2.4.21.jar"
KOTLIN_STDLIB = KOTLIN_CACHE / "kotlin-stdlib-2.4.21.jar"
KOTLIN_COROUTINES = KOTLIN_CACHE / "kotlinx-coroutines-core-jvm-1.11.0.jar"
KOTLIN_ANNOTATIONS = KOTLIN_CACHE / "annotations-26.0.2.jar"
COMPOSE_PLUGIN = KOTLIN_CACHE / "kotlin-compose-compiler-plugin-embeddable-2.4.21.jar"
BUILD = ROOT / "build"
CLASSES = BUILD / "classes"
STAGE = BUILD / "stage"
DIST = BUILD / "dist"

MANIFEST_LINE_LIMIT = 72  # jar 规范：每物理行 UTF-8 字节数上限
MIN_JDK_MAJOR = 25
KOTLIN_JVM_TARGET = "21"  # 宿主运行时是 25；Kotlin 侧不必跟着抬

HOST_JAR_CANDIDATES = [
    os.environ.get("SPW_HOST_JAR", ""),
    r"C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows\app\ffmpeg-x64.dll",
    r"C:\Program Files\Steam\steamapps\common\Salt Player for Windows\app\ffmpeg-x64.dll",
    r"C:\Program Files\Salt Player for Windows\app\ffmpeg-x64.dll",
    r"C:\Program Files (x86)\Salt Player for Windows\app\ffmpeg-x64.dll",
]
# kotlin/ 只为让 javac 读宿主 API 上的 Kotlin 注解时不报「未知枚举常量」；同样不进插件包
COMPILE_PREFIXES = ("com/xuncorp/spw/workshop/", "org/pf4j/", "kotlin/")


def log(msg: str = "") -> None:
    print(msg, flush=True)


def die(msg: str) -> "NoReturn":  # type: ignore[name-defined]
    print(f"\n[构建失败] {msg}\n", file=sys.stderr, flush=True)
    raise SystemExit(1)


def load_project() -> dict:
    data = json.loads((ROOT / "project.json").read_text(encoding="utf-8"))
    data.pop("$comment", None)
    for key in ("pluginId", "version", "name", "mainClass", "extensionPoint", "extensionClasses"):
        if not data.get(key):
            die(f"project.json 缺少必填字段：{key}")
    if not isinstance(data["extensionClasses"], list) or not data["extensionClasses"]:
        die("project.json 的 extensionClasses 必须是非空数组")
    return data


# --------------------------------------------------------------------- JDK

def _javac_major(javac: str) -> int:
    try:
        proc = subprocess.run([javac, "-version"], capture_output=True, text=True)
    except OSError:
        return 0
    raw = (proc.stdout or "") + (proc.stderr or "")
    m = re.search(r"(\d+)(?:\.\d+)*", raw)
    return int(m.group(1)) if m else 0


def find_javac() -> str:
    tried: list[str] = []
    cands: list[Path] = []
    for var in ("SPW_JDK_HOME", "JAVA_HOME"):
        v = os.environ.get(var)
        if v:
            cands.append(Path(v))
    for pf in (os.environ.get("ProgramFiles"), os.environ.get("ProgramFiles(x86)")):
        if pf:
            for root in (Path(pf) / "Java", Path(pf) / "Eclipse Adoptium"):
                if root.exists():
                    cands += sorted(root.glob("jdk-25*"))
    found = shutil.which("javac")
    if found:
        cands.append(Path(found).resolve().parent.parent)
    for cand in cands:
        javac = cand / "bin" / ("javac.exe" if os.name == "nt" else "javac")
        if not javac.exists():
            continue
        major = _javac_major(str(javac))
        tried.append(f"{cand} (javac major={major})")
        if major >= MIN_JDK_MAJOR:
            return str(javac)
    die("找不到 JDK 25+（宿主 API 是 Java 25 字节码）。已尝试：" + ("; ".join(tried) or "无") +
        "\n请设置 SPW_JDK_HOME 或 JAVA_HOME 指向 JDK 25。")


# ------------------------------------------------------- 宿主编译期 classpath

def find_host_jar() -> Path:
    for cand in HOST_JAR_CANDIDATES:
        if cand and Path(cand).is_file():
            return Path(cand)
    die("找不到宿主内嵌 JAR（app\\ffmpeg-x64.dll）。请设置 SPW_HOST_JAR 环境变量。")


def ensure_host_compile_jar(force: bool = False) -> Path:
    if HOST_COMPILE_JAR.is_file() and not force:
        log(f"  ✓ 复用宿主编译期 classpath：{HOST_COMPILE_JAR}")
        return HOST_COMPILE_JAR
    host = find_host_jar()
    CACHE.mkdir(parents=True, exist_ok=True)
    count = 0
    with zipfile.ZipFile(host) as src, zipfile.ZipFile(HOST_COMPILE_JAR, "w", zipfile.ZIP_DEFLATED) as out:
        for info in src.infolist():
            if not info.filename.endswith(".class"):
                continue
            if not info.filename.startswith(COMPILE_PREFIXES):
                continue
            out.writestr(info.filename, src.read(info.filename))
            count += 1
    log(f"  ✓ 已从宿主抽取 {count} 个 class → {HOST_COMPILE_JAR}")
    if count < 30:
        die(f"抽取到的 class 过少（{count}），宿主结构可能已变化")
    return HOST_COMPILE_JAR


# --------------------------------------------------------------------- 编译

def java_of(javac: str) -> str:
    exe = "java.exe" if os.name == "nt" else "java"
    java = Path(javac).parent / exe
    if not java.exists():
        die(f"找不到与 javac 同目录的 {exe}：{javac}")
    return str(java)


def compile_kotlin(project: dict, javac: str) -> int:
    """编译 src/main/kotlin（Compose 需要 Kotlin 编译器插件）。返回编译的 .kt 文件数。"""
    kt_root = ROOT / "src" / "main" / "kotlin"
    sources = sorted(str(p) for p in kt_root.rglob("*.kt")) if kt_root.is_dir() else []
    if not sources:
        return 0
    for jar in (KOTLIN_COMPILER, KOTLIN_STDLIB, KOTLIN_COROUTINES, KOTLIN_ANNOTATIONS, COMPOSE_PLUGIN):
        if not jar.is_file():
            die(f"缺少 Kotlin 工具链：{jar}\n"
                "  下载（走本机代理 127.0.0.1:7897）到 tools/.cache/kotlin/：\n"
                "  https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-compiler-embeddable/2.4.21/kotlin-compiler-embeddable-2.4.21.jar\n"
                "  https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.4.21/kotlin-stdlib-2.4.21.jar\n"
                "  https://repo1.maven.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.11.0/kotlinx-coroutines-core-jvm-1.11.0.jar\n"
                "  https://repo1.maven.org/maven2/org/jetbrains/annotations/26.0.2/annotations-26.0.2.jar\n"
                "  https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-compose-compiler-plugin-embeddable/2.4.21/kotlin-compose-compiler-plugin-embeddable-2.4.21.jar")
    CLASSES.mkdir(parents=True, exist_ok=True)
    host = find_host_jar()
    args = [
        java_of(javac),
        "-Xmx2g",
        "-cp", os.pathsep.join(
            [str(KOTLIN_COMPILER), str(KOTLIN_STDLIB), str(KOTLIN_COROUTINES), str(KOTLIN_ANNOTATIONS)]
        ),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        f"-Xplugin={COMPOSE_PLUGIN}",
        "-no-stdlib",
        "-no-reflect",
        "-nowarn",
        "-jvm-target", KOTLIN_JVM_TARGET,
        "-classpath", str(host),
        "-d", str(CLASSES),
        # Java 源目录只用于解析（Kotlin 引用了 Java 侧的类型），产物由 javac 负责
        str(kt_root),
        str(ROOT / project["sourceDir"]),
    ]
    proc = subprocess.run(args, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if proc.stdout:
        log(proc.stdout.rstrip())
    if proc.stderr:
        log(proc.stderr.rstrip())
    if proc.returncode != 0:
        die("Kotlin 编译失败")
    log(f"  ✓ 编译 {len(sources)} 个 Kotlin 源文件 → {CLASSES}")
    return len(sources)


def compile_sources(project: dict, javac: str, classpath: Path) -> None:
    src_root = ROOT / project["sourceDir"]
    sources = sorted(str(p) for p in src_root.rglob("*.java"))
    if not sources:
        die(f"{src_root} 下没有 Java 源文件")
    CLASSES.mkdir(parents=True, exist_ok=True)
    cp = str(classpath) + os.pathsep + str(CLASSES)  # Kotlin 产物（ConfigPage）也在 classpath 上
    args = [
        javac,
        "--release", str(project.get("javaRelease", "25")),
        "-encoding", "UTF-8",
        "-Xlint:-options",
        "-cp", cp,
        "-d", str(CLASSES),
    ] + sources
    proc = subprocess.run(args, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if proc.stdout:
        log(proc.stdout.rstrip())
    if proc.stderr:
        log(proc.stderr.rstrip())
    if proc.returncode != 0:
        die("javac 编译失败")
    log(f"  ✓ 编译 {len(sources)} 个源文件 → {CLASSES}")


# --------------------------------------------------------------------- 打包

def _fold_line(line: str) -> list[bytes]:
    """jar 规范折行：每物理行 ≤72 字节（UTF-8），续行以单个空格开头。"""
    raw = line.encode("utf-8")
    if len(raw) <= MANIFEST_LINE_LIMIT:
        return [raw]
    out: list[bytes] = []
    limit = MANIFEST_LINE_LIMIT
    first = True
    while raw:
        take = limit if first else limit - 1
        chunk, raw = raw[:take], raw[take:]
        out.append(chunk if first else b" " + chunk)
        first = False
    return out


def build_manifest(project: dict) -> bytes:
    entries: list[tuple[str, str]] = [
        ("Manifest-Version", str(project.get("manifestVersion", "1.0"))),
        ("Plugin-Class", project["mainClass"]),
        ("Plugin-Id", project["pluginId"]),
        ("Plugin-Version", str(project["version"])),
        ("Plugin-Name", project["name"]),
        ("Plugin-Description", project.get("description", "")),
        ("Plugin-Provider", project.get("provider", "")),
        ("Plugin-Open-Source-Url", project.get("openSourceUrl", "")),
        ("Plugin-Has-Config", "true" if project.get("hasConfig") else "false"),
    ]
    perms = project.get("permissions") or []
    if perms:
        entries.append(("Plugin-Permissions", ",".join(perms)))
    entries.append(("Created-By", "spw-navidrome-connector/tools/build.py"))
    out = bytearray()
    for key, value in entries:
        for physical in _fold_line(f"{key}: {value}"):
            out += physical + b"\r\n"
    return bytes(out)


def parse_manifest(raw: bytes) -> dict[str, str]:
    # 折行是按字节切的（可能把一个多字节字符拆成两段），必须先在字节层展开再解码
    unfolded = raw.replace(b"\r\n ", b"").replace(b"\n ", b"")
    text = unfolded.decode("utf-8")
    result: dict[str, str] = {}
    for line in text.splitlines():
        if not line.strip():
            continue
        key, _, value = line.partition(":")
        result[key.strip()] = value.strip()
    return result


def stage(project: dict) -> None:
    if STAGE.exists():
        shutil.rmtree(STAGE)
    (STAGE / "classes").mkdir(parents=True)
    # 编译产物
    for item in CLASSES.rglob("*"):
        rel = item.relative_to(CLASSES)
        target = STAGE / "classes" / rel
        if item.is_dir():
            target.mkdir(parents=True, exist_ok=True)
        else:
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(item, target)
    # 资源平铺进 classes/ 根
    res_root = ROOT / project["resourceDir"]
    if res_root.is_dir():
        for item in res_root.rglob("*"):
            rel = item.relative_to(res_root)
            target = STAGE / "classes" / rel
            if item.is_dir():
                target.mkdir(parents=True, exist_ok=True)
            else:
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(item, target)
    manifest = build_manifest(project)
    (STAGE / "META-INF").mkdir(parents=True, exist_ok=True)
    (STAGE / "META-INF" / "MANIFEST.MF").write_bytes(manifest)
    classes_meta = STAGE / "classes" / "META-INF"
    classes_meta.mkdir(parents=True, exist_ok=True)
    (classes_meta / "MANIFEST.MF").write_bytes(manifest)
    idx = "# Generated by PF4J\n" + "".join(f"{c}\n" for c in project["extensionClasses"])
    (classes_meta / "extensions.idx").write_text(idx, encoding="utf-8", newline="\n")
    services = classes_meta / "services" / project["extensionPoint"]
    services.parent.mkdir(parents=True, exist_ok=True)
    services.write_text("".join(f"{c}\n" for c in project["extensionClasses"]), encoding="utf-8", newline="\n")
    for extra in ("LICENSE", "THIRD_PARTY.md", "README.md"):
        src = ROOT / extra
        if src.is_file():
            shutil.copy2(src, STAGE / extra)


def pack(project: dict) -> Path:
    DIST.mkdir(parents=True, exist_ok=True)
    out = DIST / f"plugin-{project['pluginId']}-{project['version']}.spmod"
    if out.exists():
        out.unlink()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        for item in sorted(STAGE.rglob("*")):
            if item.is_dir():
                continue
            z.write(item, item.relative_to(STAGE).as_posix())
    return out


def verify(project: dict, spmod: Path) -> list[str]:
    problems: list[str] = []
    with zipfile.ZipFile(spmod) as z:
        names = set(z.namelist())
        main_class = project["mainClass"].replace(".", "/") + ".class"
        required = [
            "META-INF/MANIFEST.MF",
            "classes/" + main_class,
            "classes/META-INF/MANIFEST.MF",
            "classes/META-INF/extensions.idx",
            "classes/META-INF/services/" + project["extensionPoint"],
        ] + ["classes/" + c.replace(".", "/") + ".class" for c in project["extensionClasses"]]
        for need in required:
            if need not in names:
                problems.append(f"缺少条目：{need}")
        if "META-INF/MANIFEST.MF" in names:
            manifest = parse_manifest(z.read("META-INF/MANIFEST.MF"))
            for key, expected in (
                ("Plugin-Class", project["mainClass"]),
                ("Plugin-Id", project["pluginId"]),
                ("Plugin-Version", str(project["version"])),
                ("Plugin-Name", project["name"]),
            ):
                if manifest.get(key) != expected:
                    problems.append(f"manifest {key} = {manifest.get(key)!r}，期望 {expected!r}（折行可能出错）")
            if "classes/META-INF/MANIFEST.MF" in names and \
                    z.read("META-INF/MANIFEST.MF") != z.read("classes/META-INF/MANIFEST.MF"):
                problems.append("根 manifest 与 classes/META-INF/MANIFEST.MF 不一致")
            declared = {p.strip() for p in manifest.get("Plugin-Permissions", "").split(",") if p.strip()}
            for perm in project.get("permissions") or []:
                if perm not in declared:
                    problems.append(f"manifest 缺少权限声明：{perm}")
        if project.get("hasConfig") and "classes/preference_config.json" not in names:
            problems.append("Plugin-Has-Config=true 但包内没有 classes/preference_config.json")
        if "classes/preference_config.json" in names:
            try:
                json.loads(z.read("classes/preference_config.json").decode("utf-8"))
            except Exception as exc:  # noqa: BLE001
                problems.append(f"preference_config.json 不是合法 JSON：{exc}")
        # 不允许把宿主 API / PF4J 打进包
        for name in names:
            if name.startswith("classes/com/xuncorp/") or name.startswith("classes/org/pf4j/"):
                problems.append(f"包内混入宿主类：{name}")
    return problems


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--no-clean", action="store_true")
    parser.add_argument("--package-only", action="store_true")
    parser.add_argument("--classes-dir", default="")
    parser.add_argument("--force-extract", action="store_true")
    args = parser.parse_args()

    project = load_project()
    log(f"▶ 插件 {project['pluginId']} {project['version']}")

    if args.package_only:
        global CLASSES  # noqa: PLW0603
        CLASSES = (ROOT / args.classes_dir).resolve() if args.classes_dir else CLASSES
    else:
        if not args.no_clean and CLASSES.exists():
            shutil.rmtree(CLASSES)
        log("▶ 1/4 宿主编译期 classpath")
        classpath = ensure_host_compile_jar(force=args.force_extract)
        log("▶ 2/4 编译")
        javac = find_javac()
        compile_kotlin(project, javac)  # 先 Kotlin（要读 Java 源），再 javac（要读 Kotlin 产物）
        compile_sources(project, javac, classpath)

    log("▶ 3/4 组装 .spmod")
    stage(project)
    spmod = pack(project)
    log(f"  ✓ {spmod}（{spmod.stat().st_size} 字节）")

    log("▶ 4/4 自检")
    problems = verify(project, spmod)
    if problems:
        for p in problems:
            print(f"  ✗ {p}", file=sys.stderr)
        die("产物自检未通过")
    log("  ✓ 自检通过")


if __name__ == "__main__":
    main()
