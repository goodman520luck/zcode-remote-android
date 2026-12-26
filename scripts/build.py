#!/usr/bin/env python3
"""不用 Gradle，直接调用 Android build-tools 打出签名 APK。

流程: aapt2 编译/链接资源 → javac → d8 转 dex → 并入 APK → zipalign → apksigner 签名并校验。

用法:
    python -I scripts/build.py [--version-name 1.0.0] [--version-code 10000] [--toolchain DIR]

依赖 scripts/setup_toolchain.py 准备好的便携工具链。
产物在 dist/ 下；签名证书首次构建时生成在 keystore/，请务必保留，以后才能覆盖升级。
"""

import argparse
import hashlib
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app"
BUILD = ROOT / "build"
DIST = ROOT / "dist"
KEYSTORE_DIR = ROOT / "keystore"
KEYSTORE = KEYSTORE_DIR / "zcode-remote.p12"
KEYSTORE_PROPS = KEYSTORE_DIR / "keystore.properties"
KEY_ALIAS = "zcode-remote"
APK_BASE_NAME = "zcode-remote"

# App 的 minSdk 是 26；这里故意给 d8 一个更低的 min-api，让它把 lambda 脱成普通类，运行期更稳
D8_MIN_API = "24"

# 让 Java 工具用英文、UTF-8 输出诊断，免得中文 Windows 上乱码（javac 的要加 -J 前缀）
JAVA_FLAGS = ("-Duser.language=en", "-Duser.country=US", "-Dfile.encoding=UTF-8")
JAVAC_FLAGS = tuple("-J" + flag for flag in JAVA_FLAGS)

ENV_TOOLCHAIN = "ZCODE_TOOLCHAIN"
ENV_KS_PASS = "ZCODE_KS_PASS"

DEFAULT_TOOLCHAIN = Path(os.environ.get(ENV_TOOLCHAIN) or (Path.home() / "android-toolchain"))

# 内置默认链接：仓库里的 connect.properties 是通用值；自己的电脑链接放 connect.local.properties（已 gitignore）
CONNECT_PROPERTIES = APP / "connect.properties"
CONNECT_LOCAL_PROPERTIES = APP / "connect.local.properties"


def log(message: str) -> None:
    print(message, flush=True)


def load_toolchain(toolchain_dir: Path) -> dict:
    layout = {"jdk": "jdk", "build_tools": "build-tools/34.0.0", "android_jar": "platforms/android-35/android.jar"}
    meta = toolchain_dir / "toolchain.json"
    if meta.exists():
        try:
            layout.update(json.loads(meta.read_text(encoding="utf-8")).get("layout", {}))
        except (OSError, ValueError):
            pass
    jdk = toolchain_dir / layout["jdk"]
    build_tools = toolchain_dir / layout["build_tools"]
    tools = {
        "java": jdk / "bin" / "java.exe",
        "javac": jdk / "bin" / "javac.exe",
        "keytool": jdk / "bin" / "keytool.exe",
        "aapt2": build_tools / "aapt2.exe",
        "zipalign": build_tools / "zipalign.exe",
        "d8_jar": build_tools / "lib" / "d8.jar",
        "apksigner_jar": build_tools / "lib" / "apksigner.jar",
        "android_jar": toolchain_dir / layout["android_jar"],
    }
    for name, path in tools.items():
        if not path.exists():
            raise SystemExit(f"工具链不完整，缺少 {name}: {path}\n先运行: python -I scripts/setup_toolchain.py")
    return tools


def run(title: str, args, env=None, show: bool = False, keep: tuple = ()) -> str:
    command = [str(arg) for arg in args for arg in (arg if isinstance(arg, tuple) else (arg,))]
    log(f"==> {title}")
    try:
        result = subprocess.run(command, env=env, capture_output=True, text=True,
                                encoding="utf-8", errors="replace", timeout=1800)
    except subprocess.TimeoutExpired as error:
        raise SystemExit(f"{title} 超时（>1800s），已中止") from error
    output = (result.stdout or "") + (result.stderr or "")
    if result.returncode != 0:
        log(output)
        raise SystemExit(f"{title} 失败（退出码 {result.returncode}）")
    if show:
        for line in output.splitlines():
            if not keep or line.startswith(keep):
                log("  " + line)
    return output


def java_string(value: str) -> str:
    out = '"'
    for char in value:
        code = ord(char)
        if char in '\\"':
            out += "\\" + char
        elif char == "\n":
            out += "\\n"
        elif code < 0x20 or code > 0x7E:
            out += "\\u%04x" % code
        else:
            out += char
    return out + '"'


def read_connect_url() -> str:
    """自己的电脑链接放 connect.local.properties（不入库）；没有就用仓库里的通用默认值。"""
    source = CONNECT_LOCAL_PROPERTIES if CONNECT_LOCAL_PROPERTIES.exists() else CONNECT_PROPERTIES
    for line in source.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        if key.strip() == "connect_url":
            return value.strip()
    raise SystemExit(f"{source} 里没有 connect_url")


def read_properties_value(path: Path, key: str, default: str = "") -> str:
    if not path.exists():
        return default
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        name, value = line.split("=", 1)
        if name.strip() == key:
            return value.strip()
    return default


def generate_default_link(gen_root: Path) -> None:
    package_dir = gen_root / "com" / "gslhz" / "zcoderemote"
    package_dir.mkdir(parents=True, exist_ok=True)
    source = (
        "package com.gslhz.zcoderemote;\n\n"
        "/** 由 scripts/build.py 根据 app/connect.properties 生成，不要手改。 */\n"
        "final class DefaultLink {\n"
        f"    static final String URL = {java_string(read_connect_url())};\n\n"
        "    private DefaultLink() {\n"
        "    }\n"
        "}\n"
    )
    (package_dir / "DefaultLink.java").write_text(source, encoding="utf-8")


def generate_feedback_config(gen_root: Path) -> None:
    package_dir = gen_root / "com" / "gslhz" / "zcoderemote"
    package_dir.mkdir(parents=True, exist_ok=True)
    issue_url = read_properties_value(APP / "feedback.properties", "issue_new_url")
    upload_url = read_properties_value(APP / "feedback.properties", "upload_url")
    source = (
        "package com.gslhz.zcoderemote;\n\n"
        "/** 由 scripts/build.py 根据 app/feedback.properties 生成，不要手改。"
        "UPLOAD_URL 是局域网反馈接收服务（scripts/serve_apk.py）的地址；"
        "ISSUE_NEW_URL 目前未使用，保留备用。 */\n"
        "final class FeedbackConfig {\n"
        f"    static final String ISSUE_NEW_URL = {java_string(issue_url)};\n"
        f"    static final String UPLOAD_URL = {java_string(upload_url)};\n\n"
        "    private FeedbackConfig() {\n"
        "    }\n"
        "}\n"
    )
    (package_dir / "FeedbackConfig.java").write_text(source, encoding="utf-8")


def generate_network_security_config() -> None:
    """只对家里电脑的 IP 放行局域网 HTTP 明文（反馈直传），其余流量仍强制 HTTPS。"""
    host = read_properties_value(APP / "feedback.properties", "upload_host")
    if not host:
        host = "192.168.0.88"
    xml = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<!-- 由 scripts/build.py 根据 app/feedback.properties 的 upload_host 生成，不要手改。\n"
        "     电脑 IP 变了就改 properties 重新构建。 -->\n"
        '<network-security-config>\n'
        '    <base-config cleartextTrafficPermitted="false" />\n'
        '    <domain-config cleartextTrafficPermitted="true">\n'
        f'        <domain>{host}</domain>\n'
        '    </domain-config>\n'
        '</network-security-config>\n'
    )
    target = APP / "res" / "xml" / "network_security_config.xml"
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(xml, encoding="utf-8")


def ensure_keystore(keytool: Path) -> str:
    """没有签名证书就生成一个；返回口令（通过环境变量传给子进程）。"""
    if KEYSTORE.exists():
        if not KEYSTORE_PROPS.exists():
            raise SystemExit(f"签名证书 {KEYSTORE} 存在但缺少 {KEYSTORE_PROPS}，无法取得口令")
        for line in KEYSTORE_PROPS.read_text(encoding="utf-8").splitlines():
            if line.startswith("storePassword="):
                return line.split("=", 1)[1].strip()
        raise SystemExit(f"{KEYSTORE_PROPS} 里没有 storePassword")
    KEYSTORE_DIR.mkdir(parents=True, exist_ok=True)
    password = secrets.token_urlsafe(18)
    env = os.environ.copy()
    env[ENV_KS_PASS] = password
    run("keytool 生成签名证书", [
        keytool, "-genkeypair", "-keystore", KEYSTORE, "-storetype", "PKCS12",
        "-alias", KEY_ALIAS, "-keyalg", "RSA", "-keysize", "2048", "-validity", "10950",
        "-storepass:env", ENV_KS_PASS, "-keypass:env", ENV_KS_PASS,
        "-dname", "CN=ZCode Remote, OU=Personal, O=ZCode Remote, C=CN",
    ], env=env)
    KEYSTORE_PROPS.write_text(f"storePassword={password}\n", encoding="utf-8")
    log(f"  已生成签名证书: {KEYSTORE}（请连同 keystore/ 一起保留）")
    return password


def sha256_of(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser(description="构建并签名 ZCode 远程 APK")
    parser.add_argument("--version-name", default="1.1.2")
    parser.add_argument("--version-code", default="10120")
    parser.add_argument("--toolchain", default=str(DEFAULT_TOOLCHAIN))
    args = parser.parse_args()

    # 版本号直接进清单和输出文件名，只留安全字符
    args.version_name = re.sub(r"[^0-9A-Za-z._-]", "", args.version_name) or "1.0.0"
    args.version_code = re.sub(r"\D", "", args.version_code) or "10000"

    tools = load_toolchain(Path(args.toolchain))
    android_jar = tools["android_jar"]

    if BUILD.exists():
        shutil.rmtree(BUILD)
    BUILD.mkdir(parents=True)
    DIST.mkdir(exist_ok=True)

    # 0. 内置默认链接与反馈上报配置
    gen_src = BUILD / "gen-src"
    generate_default_link(gen_src)
    generate_feedback_config(gen_src)
    generate_network_security_config()

    # 1. 资源：编译再链接，顺便生成 R.java
    run("aapt2 compile", [tools["aapt2"], "compile", "--dir", APP / "res", "-o", BUILD / "res.zip"])
    gen_r = BUILD / "gen-r"
    run("aapt2 link", [
        tools["aapt2"], "link", "-o", BUILD / "base.apk", "-I", android_jar,
        "--manifest", APP / "AndroidManifest.xml", "-R", BUILD / "res.zip", "--java", gen_r,
        "--auto-add-overlay", "--replace-version",
        "--version-code", args.version_code, "--version-name", args.version_name,
    ])

    # 2. Java → class
    sources = sorted((APP / "src").rglob("*.java")) + sorted(gen_r.rglob("*.java")) + sorted(gen_src.rglob("*.java"))
    argfile = BUILD / "javac-sources.txt"
    argfile.write_text("\n".join(f'"{path.as_posix()}"' for path in sources), encoding="utf-8")
    classes = BUILD / "classes"
    run("javac", [
        tools["javac"], *JAVAC_FLAGS,
        "--release", "8", "-encoding", "UTF-8", "-Xlint:-options",
        "-classpath", android_jar, "-d", classes, "@" + argfile.as_posix(),
    ])

    # 3. class → dex
    classes_jar = BUILD / "classes.jar"
    with zipfile.ZipFile(classes_jar, "w", zipfile.ZIP_DEFLATED) as archive:
        for path in sorted(classes.rglob("*.class")):
            archive.write(path, path.relative_to(classes).as_posix())
    dex_dir = BUILD / "dex"
    dex_dir.mkdir()  # d8 要求输出目录事先存在
    run("d8", [
        tools["java"], JAVA_FLAGS, "-cp", tools["d8_jar"], "com.android.tools.r8.D8",
        "--release", "--min-api", D8_MIN_API, "--lib", android_jar, "--output", dex_dir, classes_jar,
    ])
    dex_files = sorted(dex_dir.glob("*.dex")) if dex_dir.exists() else []
    if not dex_files:
        raise SystemExit("d8 没有产出任何 dex 文件")

    # 4. dex 并入 APK
    base_apk = BUILD / "base.apk"
    with zipfile.ZipFile(base_apk, "a", zipfile.ZIP_DEFLATED) as archive:
        for dex in dex_files:
            archive.write(dex, dex.name)

    # 5. 对齐
    aligned = BUILD / "aligned.apk"
    run("zipalign", [tools["zipalign"], "-f", "-p", "4", base_apk, aligned])

    # 6. 签名
    password = ensure_keystore(tools["keytool"])
    env = os.environ.copy()
    env[ENV_KS_PASS] = password
    output = DIST / f"{APK_BASE_NAME}-{args.version_name}.apk"
    if output.exists():
        output.unlink()
    run("apksigner sign", [
        tools["java"], JAVA_FLAGS, "-jar", tools["apksigner_jar"], "sign",
        "--ks", KEYSTORE, "--ks-key-alias", KEY_ALIAS,
        "--ks-pass", f"env:{ENV_KS_PASS}", "--key-pass", f"env:{ENV_KS_PASS}",
        "--v1-signing-enabled", "true", "--v2-signing-enabled", "true", "--v3-signing-enabled", "true",
        "--v4-signing-enabled", "false",  # v4 只用于 adb 增量安装，没必要多出一个 .idsig
        "--out", output, aligned,
    ], env=env)

    # 7. 校验
    run("apksigner verify", [tools["java"], JAVA_FLAGS, "-jar", tools["apksigner_jar"], "verify", "--verbose", "--print-certs", output],
        show=True, keep=("Verifies", "Verified using", "Number of signers", "Signer #1 certificate DN"))
    run("aapt2 dump badging", [tools["aapt2"], "dump", "badging", output], show=True,
        keep=("package:", "sdkVersion", "targetSdkVersion", "application-label", "uses-permission", "launchable-activity"))

    log("")
    log(f"完成: {output}")
    log(f"大小: {output.stat().st_size / 1024:.1f} KB")
    log(f"SHA-256: {sha256_of(output)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
