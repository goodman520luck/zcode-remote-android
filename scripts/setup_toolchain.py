#!/usr/bin/env python3
"""下载并校验打包 APK 所需的便携工具链（不写注册表、不改 PATH，删目录即卸载）。

用法:
    python -I scripts/setup_toolchain.py [--dest DIR] [--force]

产出目录结构:
    <dest>/jdk/                         Microsoft OpenJDK 17（javac / keytool，以及 d8、apksigner 的运行环境）
    <dest>/build-tools/34.0.0/          aapt2.exe / zipalign.exe / lib/d8.jar / lib/apksigner.jar
    <dest>/platforms/android-35/android.jar
    <dest>/downloads/                   原始 zip 缓存（装好后可删）
    <dest>/toolchain.json               版本与校验和记录，build.py 会读取
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import time
import urllib.error
import urllib.request
import zipfile
from datetime import datetime, timezone
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

DEFAULT_DEST = Path(os.environ.get("ZCODE_TOOLCHAIN") or (Path.home() / "android-toolchain"))
USER_AGENT = "zcode-remote-setup/1.0 (+https://zcode.z.ai/docs)"

JDK_VERSION = "17.0.21.1"
JDK_URL = f"https://aka.ms/download-jdk/microsoft-jdk-{JDK_VERSION}-windows-x64.zip"

# 下载项: name -> {url, size, check, layout}
# Google 的 size/sha1 取自 https://dl.google.com/android/repository/repository2-3.xml
# JDK 不钉长度（微软侧 HEAD 与 GET 给出的长度不一致），以官方 sha256sum 为准
PACKAGES = {
    "jdk": {
        "url": JDK_URL,
        "size": None,
        # SHA-256 取自微软官方 sha256sum 文件（首次安装时已联网核对一致），钉死以免重复安装时再联网取
        "check": "sha256:a07e270f86aec056d9c2acf981eb64a38e30814dacfadbc5f80f31c55d5a4427",
        "layout": "flatten",       # 去掉压缩包内的顶层目录，直接落到 jdk/
        "target": "jdk",
        "probe": "jdk/bin/java.exe",
    },
    "build_tools": {
        "url": "https://dl.google.com/android/repository/build-tools_r34-windows.zip",
        "size": 58253258,
        "check": "sha1:62cfde1b6fcc3ad12a4d2ba1b537e752768bfd47",
        "layout": "flatten",
        "target": "build-tools/34.0.0",
        "probe": "build-tools/34.0.0/aapt2.exe",
    },
    "android_platform": {
        "url": "https://dl.google.com/android/repository/platform-35_r02.zip",
        "size": 64273788,
        "check": "sha1:0bb560a90a7a2cbd0dd8348224d518b638fe7949",
        "layout": "only",         # 只要 android-35/android.jar
        "target": "platforms/android-35",
        "probe": "platforms/android-35/android.jar",
    },
    # 冒烟测试用：android.jar 里的 org.json 是桩（JVM 上跑不了），测试 classpath 需要真实现。
    # APK 本体不用它——Android 系统自带 org.json。
    "org_json": {
        "url": "https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar",
        "size": None,
        "check": "sha1-url:https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar.sha1",
        "layout": "copy",         # 不是压缩包，原样放进 test-libs/
        "target": "test-libs",
        "probe": "test-libs/json-20240303.jar",
    },
}

# 解压后要验证 Authenticode 签名的可执行文件: (相对路径, 签名者关键字)
SIGNED_BINARIES = [
    ("jdk/bin/java.exe", "Microsoft"),
    ("jdk/bin/javac.exe", "Microsoft"),
    ("build-tools/34.0.0/aapt2.exe", "Google"),
    ("build-tools/34.0.0/zipalign.exe", "Google"),
]


class ChecksumMismatch(Exception):
    """下载内容与官方校验值不符。"""


def log(message: str) -> None:
    print(message, flush=True)


def long_path(path) -> str:
    """Windows 下用 \\\\?\\ 前缀绕开 260 字符路径限制。"""
    text = os.path.abspath(str(path))
    if os.name == "nt" and not text.startswith("\\\\?\\"):
        return "\\\\?\\" + text
    return text


def digest_of(path: Path, algorithm) -> str:
    digest = hashlib.new(algorithm)
    with open(long_path(path), "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def fetch_text(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read(64 * 1024).decode("utf-8", "replace")


def remote_size(url: str):
    """HEAD 取远端文件长度；拿不到返回 None。"""
    try:
        request = urllib.request.Request(url, method="HEAD", headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(request, timeout=30) as response:
            value = response.headers.get("Content-Length")
            return int(value) if value else None
    except (OSError, ValueError):
        return None


def download(url: str, dest: Path, expected_size, attempts: int = 8) -> None:
    """带断点续传的下载；未下完的部分留在同目录的 .part 文件里。"""
    part = dest.with_name(dest.name + ".part")
    if dest.exists():
        if expected_size is None or dest.stat().st_size == expected_size:
            log(f"  已存在，跳过下载: {dest.name}")
            part.unlink(missing_ok=True)
            return
        dest.unlink()

    total = expected_size
    for attempt in range(1, attempts + 1):
        try:
            done = part.stat().st_size if part.exists() else 0
            if expected_size is None and done:
                remote = remote_size(url)
                if remote is not None and done >= remote:
                    break
            if expected_size and done >= expected_size:
                if done == expected_size:
                    break
                part.unlink()  # 比预期还长，文件不对，重下
                done = 0
            headers = {"User-Agent": USER_AGENT}
            if done:
                headers["Range"] = f"bytes={done}-"
            try:
                response = urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=60)
            except urllib.error.HTTPError as error:
                if error.code == 416 and done:
                    break  # 服务器说请求范围越界：本地这份已经下完了
                raise
            with response:
                resumed = bool(done) and response.status == 206
                if done and not resumed:
                    done = 0  # 服务器不支持续传，从头再来
                length = int(response.headers.get("Content-Length") or 0)
                if not total:
                    total = length + (done if resumed else 0)
                last_log = 0.0
                with open(long_path(part), "ab" if resumed else "wb") as out:
                    while True:
                        chunk = response.read(1 << 20)
                        if not chunk:
                            break
                        out.write(chunk)
                        done += len(chunk)
                        now = time.monotonic()
                        if now - last_log >= 2:
                            last_log = now
                            percent = f"{done * 100 // total:3d}%" if total else "  ?%"
                            log(f"  {dest.name}: {percent} {done / 1048576:.1f}/{total / 1048576:.1f} MB")
            if expected_size and part.stat().st_size != expected_size:
                raise IOError(f"长度不符: 期望 {expected_size}, 实际 {part.stat().st_size}")
            break
        except Exception as error:  # 网络抖动就重试，续传接着下
            log(f"  第 {attempt}/{attempts} 次下载中断: {error}")
            time.sleep(min(3 * attempt, 15))
    else:
        raise SystemExit(f"下载失败: {url}")
    part.replace(dest)
    log(f"  下载完成: {dest.name}（{dest.stat().st_size / 1048576:.1f} MB）")


def safe_extract(zip_path: Path, target: Path, layout: str) -> int:
    """解压到 target，拒绝越界路径与符号链接。返回写入的文件数。"""
    written = 0
    with zipfile.ZipFile(zip_path) as archive:
        names = archive.namelist()
        top_levels = {name.split("/", 1)[0] for name in names if "/" in name}
        strip = 1 if layout == "flatten" and len(top_levels) == 1 else 0
        for info in archive.infolist():
            raw = info.filename.replace("\\", "/")
            parts = [part for part in raw.split("/") if part not in ("", ".")]
            if ".." in parts or raw.startswith("/") or (len(raw) > 1 and raw[1] == ":"):
                raise SystemExit(f"压缩包内有越界路径，已中止: {info.filename}")
            if stat.S_ISLNK(info.external_attr >> 16):
                continue
            if strip:
                parts = parts[strip:]
            if layout == "only":
                # 只取 android.jar，并去掉它外面的 android-35/ 目录
                if parts[-1] != "android.jar":
                    continue
                parts = [parts[-1]]
            if not parts:
                continue
            destination = Path(long_path(target.joinpath(*parts)))
            if info.is_dir():
                os.makedirs(destination, exist_ok=True)
                continue
            destination.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(info) as source, open(long_path(destination), "wb") as out:
                shutil.copyfileobj(source, out, 1 << 20)
            written += 1
    return written


def marker_path(dest: Path, name: str) -> Path:
    return dest / f".done-{name}"


def mark_done(dest: Path, name: str) -> None:
    marker_path(dest, name).write_text(datetime.now(timezone.utc).isoformat(), encoding="utf-8")


def verify_package(name: str, spec: dict, zip_path: Path) -> str:
    kind, _, value = spec["check"].partition(":")
    if kind == "sha1":
        actual = digest_of(zip_path, "sha1")
        if actual != value:
            raise ChecksumMismatch(f"{name}: SHA-1 不匹配（期望 {value}, 实际 {actual}）")
        return f"sha1={actual}"
    if kind == "sha1-url":
        expected = fetch_text(value).split()[0].strip().lower()
        if not re.fullmatch(r"[0-9a-f]{40}", expected):
            raise SystemExit(f"{name}: 无法取得官方 SHA-1: {value}")
        actual = digest_of(zip_path, "sha1")
        if actual != expected:
            raise ChecksumMismatch(f"{name}: SHA-1 不匹配（期望 {expected}, 实际 {actual}）")
        return f"sha1={actual}"
    if kind == "sha256":
        actual = digest_of(zip_path, "sha256")
        if actual != value:
            raise ChecksumMismatch(f"{name}: SHA-256 不匹配（期望 {value}, 实际 {actual}）")
        return f"sha256={actual}"
    if kind == "sha256-url":
        expected = fetch_text(value).split()[0].strip().lower()
        if not re.fullmatch(r"[0-9a-f]{64}", expected):
            raise SystemExit(f"{name}: 无法取得官方 SHA-256: {value}")
        actual = digest_of(zip_path, "sha256")
        if actual != expected:
            raise ChecksumMismatch(f"{name}: SHA-256 不匹配（期望 {expected}, 实际 {actual}）")
        return f"sha256={actual}"
    raise SystemExit(f"{name}: 未知校验方式 {spec['check']}")


def authenticode_status(path: Path) -> str:
    script = (
        "$s = Get-AuthenticodeSignature -LiteralPath '{}' ; "
        "Write-Output ($s.Status.ToString() + '|' + $s.SignerCertificate.Subject)"
    ).format(str(path).replace("'", "''"))
    try:
        result = subprocess.run(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", script],
            capture_output=True, text=True, timeout=180,
        )
    except (OSError, subprocess.SubprocessError) as error:
        return f"Error|{error}"
    return (result.stdout or result.stderr).strip()


def smoke_test(jdk: Path, build_tools: Path) -> None:
    output = subprocess.run([str(jdk / "bin" / "java.exe"), "-version"], capture_output=True, text=True, timeout=120)
    java_version = (output.stderr or output.stdout).strip().splitlines()
    log(f"  java -version → {java_version[0] if java_version else '?'}")
    aapt = subprocess.run([str(build_tools / "aapt2.exe"), "version"], capture_output=True, text=True, timeout=120)
    log(f"  aapt2 version → {(aapt.stdout or aapt.stderr).strip()}")


def install_package(name: str, spec: dict, dest: Path, downloads: Path) -> str:
    """下载 → 校验（不过就重下一次）→ 解压。返回校验和说明。"""
    target = dest / spec["target"]
    zip_path = downloads / spec["url"].rsplit("/", 1)[-1]
    if target.exists():
        shutil.rmtree(long_path(target))
    for attempt in (1, 2):
        download(spec["url"], zip_path, spec["size"])
        try:
            note = verify_package(name, spec, zip_path)
            break
        except ChecksumMismatch as error:
            log(f"  校验失败: {error}")
            if attempt == 2:
                raise SystemExit(f"{name}: 重下后仍校验失败，已中止") from error
            log("  删除本地文件后重新下载…")
            zip_path.unlink(missing_ok=True)
            zip_path.with_name(zip_path.name + ".part").unlink(missing_ok=True)
    if spec["layout"] == "copy":
        # 单文件包（如测试用 jar）：原样放进目标目录
        target.mkdir(parents=True, exist_ok=True)
        dest_file = target / zip_path.name
        shutil.copyfile(long_path(zip_path), long_path(dest_file))
        count = 1
    else:
        count = safe_extract(zip_path, target, spec["layout"])
    log(f"  解压/放置 {count} 个文件到 {target}")
    mark_done(dest, name)
    return note


def main() -> int:
    parser = argparse.ArgumentParser(description="准备打 APK 用的便携工具链")
    parser.add_argument("--dest", default=str(DEFAULT_DEST), help="安装目录（默认 %(default)s）")
    parser.add_argument("--force", action="store_true", help="忽略已完成标记，重新解压")
    args = parser.parse_args()

    dest = Path(args.dest).resolve()
    downloads = dest / "downloads"
    downloads.mkdir(parents=True, exist_ok=True)
    log(f"工具链目录: {dest}")

    record = {"schema": 1, "created_at": datetime.now(timezone.utc).isoformat()}
    for name, spec in PACKAGES.items():
        log(f"[{name}] {spec['url']}")
        zip_path = downloads / spec["url"].rsplit("/", 1)[-1]
        if marker_path(dest, name).exists() and (dest / spec["probe"]).exists() and not args.force:
            log("  已安装，跳过（加 --force 可重装）")
        else:
            note = install_package(name, spec, dest, downloads)
            log(f"  校验通过 ({note})")
        record[name] = {
            "url": spec["url"],
            "sha256": digest_of(zip_path, "sha256") if zip_path.exists() else None,
        }

    record["layout"] = {
        "jdk": "jdk",
        "build_tools": "build-tools/34.0.0",
        "android_jar": "platforms/android-35/android.jar",
    }
    for key, relative in record["layout"].items():
        probe = dest / relative / "bin" / "java.exe" if key == "jdk" else dest / relative
        if not probe.exists():
            raise SystemExit(f"工具链不完整，缺少: {probe}")
    (dest / "toolchain.json").write_text(json.dumps(record, ensure_ascii=False, indent=2), encoding="utf-8")

    log("验证可执行文件签名:")
    ok = True
    for relative, signer in SIGNED_BINARIES:
        status = authenticode_status(dest / relative)
        good = status.startswith("Valid") and signer.lower() in status.lower()
        ok = ok and good
        log(f"  {'OK ' if good else 'BAD'} {relative}: {status}")
    if not ok:
        raise SystemExit("签名校验未通过，为安全起见停止。")

    log("冒烟测试:")
    smoke_test(dest / "jdk", dest / "build-tools" / "34.0.0")
    log("工具链就绪。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
