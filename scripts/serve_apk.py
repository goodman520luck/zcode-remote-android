#!/usr/bin/env python3
"""把 dist/ 下的 APK 分享到局域网，并接收手机 App 发来的反馈。

手机连上和电脑同一个 Wi-Fi，浏览器打开 http://<电脑IP>:8765 即可下载安装；
App 里的「反馈 → 发送到电脑」会 POST 到本服务的 /feedback，存到
项目根目录的 received-feedback/ 下，随时可查。

用法:
    python -I scripts/serve_apk.py [--port 8765]

注意: 第一次运行时 Windows 防火墙可能弹窗，允许“专用网络”访问即可；
     用完按 Ctrl+C 停掉，服务只对外提供 dist/ 里的 .apk 和接收反馈。
"""

import argparse
import html
import http.server
import shutil
import socket
import sys
import urllib.parse
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APK_MIME = "application/vnd.android.package-archive"

PAGE = """<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>ZCode 远程 APK</title>
<style>
  body {{ margin:0; padding:24px 18px 48px; background:#161616; color:#f5f5f5;
         font:16px/1.6 -apple-system, "PingFang SC", "Microsoft YaHei", sans-serif; }}
  h1 {{ font-size:22px; margin:0 0 4px; }}
  p.sub {{ margin:0 0 24px; color:#a1a1aa; font-size:14px; }}
  a.apk {{ display:block; padding:16px; margin:0 0 12px; border-radius:12px; background:#5eead4; color:#111;
           text-decoration:none; font-weight:600; }}
  a.apk small {{ display:block; font-weight:400; font-size:13px; margin-top:2px; }}
  h2 {{ font-size:16px; margin:28px 0 8px; }}
  ol {{ padding-left:22px; margin:0; }}
  li {{ margin:4px 0; }}
  .tip {{ margin-top:24px; padding:12px 14px; border-radius:10px; background:#222226; font-size:14px; color:#d4d4d8; }}
</style>
</head>
<body>
<h1>ZCode 远程 APK</h1>
<p class="sub">非官方第三方壳，在应用内打开 ZCode 官方网页远程控制。</p>
{files}
<h2>安装步骤</h2>
<ol>
  <li>点上面的绿色按钮下载 APK。</li>
  <li>打开下载好的文件，按提示允许“安装未知来源应用”，完成安装。</li>
  <li>打开「ZCode 远程」，登录和电脑上<b>相同</b>的 ZCode 账号（区域也要一致）。</li>
  <li>电脑端确认已开启远程控制：ZCode 左下角手机图标 →「移动端远程控制」。</li>
</ol>
<div class="tip">连不上？确认手机和电脑都能上网、电脑上的 ZCode 正在运行（关到托盘也算运行）。
App 里长按桌面图标 →「设置」可以修改电脑连接链接或清除登录数据。</div>
</body>
</html>
"""


def lan_addresses():
    """优先给出默认路由所在网卡的地址，再补上其它 IPv4 地址。"""
    addresses = []
    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.connect(("223.5.5.5", 80))  # UDP 的 connect 只用来选网卡，不会发包
        addresses.append(probe.getsockname()[0])
    except OSError:
        pass
    finally:
        probe.close()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and ip not in addresses:
                addresses.append(ip)
    except socket.gaierror:
        pass
    return addresses or ["127.0.0.1"]


def build_page(files):
    if not files:
        return "<p>dist/ 目录里还没有 APK，先运行 python -I scripts/build.py。</p>"
    items = []
    for path in files:
        modified = datetime.fromtimestamp(path.stat().st_mtime).strftime("%Y-%m-%d %H:%M")
        items.append(
            f'<a class="apk" href="/{html.escape(path.name)}">下载 {html.escape(path.name)}'
            f"<small>{path.stat().st_size / 1024:.0f} KB · 构建于 {modified}</small></a>"
        )
    return "\n".join(items)


class Handler(http.server.BaseHTTPRequestHandler):
    dist_dir = ROOT / "dist"

    def do_GET(self):
        path = urllib.parse.unquote(urllib.parse.urlsplit(self.path).path)
        if path in ("/", "/index.html"):
            self.send_page()
            return
        target = self.resolve_apk(path)
        if target is None:
            self.send_error(404, "Not found")
            return
        self.send_apk_headers(target)
        with open(target, "rb") as source:
            shutil.copyfileobj(source, self.wfile)

    def do_HEAD(self):
        target = self.resolve_apk(urllib.parse.unquote(urllib.parse.urlsplit(self.path).path))
        if target is None:
            self.send_error(404, "Not found")
            return
        self.send_apk_headers(target)

    def do_POST(self):
        path = urllib.parse.unquote(urllib.parse.urlsplit(self.path).path)
        if path != "/feedback":
            self.send_error(404, "Not found")
            return
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = 0
        if length <= 0 or length > (1 << 20):
            self.send_error(400, "Bad request")
            return
        body = self.rfile.read(length).decode("utf-8", "replace")
        received_dir = ROOT / "received-feedback"
        received_dir.mkdir(exist_ok=True)
        stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
        target = received_dir / f"feedback-{stamp}.txt"
        target.write_text(body, encoding="utf-8")
        print(f"  收到反馈: {target.name}（{length} 字节）")
        sys.stdout.flush()
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", 2)
        self.end_headers()
        self.wfile.write(b"ok")

    def resolve_apk(self, path):
        """只允许 dist/ 目录里真实存在的 .apk，别的都当作不存在。"""
        target = (self.dist_dir / path.lstrip("/")).resolve()
        if target.suffix == ".apk" and self.dist_dir.resolve() in target.parents and target.is_file():
            return target
        return None

    def send_apk_headers(self, target):
        self.send_response(200)
        self.send_header("Content-Type", APK_MIME)
        self.send_header("Content-Length", str(target.stat().st_size))
        self.send_header("Content-Disposition", f'attachment; filename="{target.name}"')
        self.end_headers()

    def send_page(self):
        body = PAGE.format(files=build_page(sorted(self.dist_dir.glob("*.apk")))).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):
        sys.stdout.write("  %s - %s\n" % (self.address_string(), fmt % args))
        sys.stdout.flush()


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(description="在局域网内分享 dist/ 下的 APK")
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()

    files = sorted((ROOT / "dist").glob("*.apk"))
    print("可分享的 APK:")
    for path in files:
        print(f"  {path.name}  ({path.stat().st_size / 1024:.0f} KB)")
    if not files:
        print("  （没有，先运行: python -I scripts/build.py）")

    server = http.server.ThreadingHTTPServer(("0.0.0.0", args.port), Handler)
    print("\n手机连上同一个 Wi-Fi，用浏览器打开下面的地址:")
    for ip in lan_addresses():
        print(f"  http://{ip}:{args.port}/")
    print("\nCtrl+C 停止。")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n已停止。")
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
