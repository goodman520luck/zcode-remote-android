#!/usr/bin/env python3
"""在电脑的 JVM 上跑 tests/LogicSmokeTest.java，不需要 Android 设备。

用法:
    python -I scripts/smoke_test.py      # 先跑过 scripts/build.py，build/classes 里才有编译产物
"""

import os
import subprocess
import sys
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPTS))
from build import DEFAULT_TOOLCHAIN, JAVA_FLAGS, JAVAC_FLAGS, load_toolchain  # noqa: E402

ROOT = SCRIPTS.parent
CLASSES = ROOT / "build" / "classes"
TEST_CLASSES = ROOT / "build" / "test-classes"


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    if not CLASSES.exists():
        raise SystemExit("缺少 build/classes，先运行: python -I scripts/build.py")
    tools = load_toolchain(DEFAULT_TOOLCHAIN)
    TEST_CLASSES.mkdir(parents=True, exist_ok=True)
    # EventParser 的 JVM 测试需要真实现 org.json（android.jar 里是桩），且必须排在 android.jar 之前
    json_jar = DEFAULT_TOOLCHAIN / "test-libs" / "json-20240303.jar"
    if not json_jar.exists():
        raise SystemExit("缺少测试用 org.json jar，先运行: python -I scripts/setup_toolchain.py")
    separator = ";" if os.name == "nt" else ":"
    classpath = separator.join(str(path) for path in (TEST_CLASSES, CLASSES, json_jar, tools["android_jar"]))

    compiled = subprocess.run(
        [str(tools["javac"]), *JAVAC_FLAGS, "-encoding", "UTF-8", "-cp", classpath, "-d", str(TEST_CLASSES),
         str(ROOT / "tests" / "LogicSmokeTest.java")],
        capture_output=True, text=True, encoding="utf-8", errors="replace",
    )
    if compiled.returncode != 0:
        print(compiled.stdout + compiled.stderr)
        return compiled.returncode

    ran = subprocess.run(
        [str(tools["java"]), *JAVA_FLAGS, "-cp", classpath, "com.gslhz.zcoderemote.LogicSmokeTest"],
        capture_output=False,
    )
    return ran.returncode


if __name__ == "__main__":
    sys.exit(main())
