#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
家庭影院 - 局域网视频服务器

把电脑变成平板/手机的视频服务器。平板上的「家庭影院」App 会自动发现
这台电脑，列出视频并直接播放。支持 HTTP Range，所以进度条可以拖动。

用法：
    python Z:\\video_server.py                  # 默认目录 D:\\迅雷下载，端口 9999
    python Z:\\video_server.py E:\\电影          # 指定视频目录
    python Z:\\video_server.py E:\\电影 9000     # 指定目录和端口

提供三个接口：
    GET /api/ping              -> pong（供 App 自动发现服务器）
    GET /api/list              -> JSON 视频列表
    GET /api/play?path=<相对路径> -> 视频流（支持 Range 断点/拖动）

按 Ctrl+C 停止服务。
"""
import json
import mimetypes
import os
import re
import socket
import sys
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VIDEO_EXT = {
    ".mp4", ".mkv", ".avi", ".mov", ".webm", ".flv",
    ".wmv", ".m4v", ".3gp", ".ts", ".rmvb", ".mpg", ".mpeg",
}

DEFAULT_DIR = r"D:\迅雷下载"
DEFAULT_PORT = 9999

ROOT = DEFAULT_DIR
PORT = DEFAULT_PORT
# 4K/H.265 等平板硬解不了的视频，可预先转码成 1080p 放到这个目录；
# 目录名以 "." 开头，不会被 /api/list 扫出来。文件相对路径与原视频一致。
CACHE_DIR_NAME = ".transcoded_1080p"


def cached_video(rel):
    """若该视频存在转码缓存，返回缓存文件路径，否则 None。"""
    if not rel:
        return None
    rel_path = rel.replace("/", os.sep).replace("\\", os.sep)
    full = os.path.realpath(os.path.join(ROOT, CACHE_DIR_NAME, rel_path))
    root_real = os.path.realpath(ROOT)
    if not (full.startswith(root_real + os.sep)):
        return None
    return full if os.path.isfile(full) else None


def local_ip():
    """取本机在局域网里的 IP（用 UDP connect 不会真的发包）。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"
    finally:
        s.close()


def scan_videos():
    """递归扫描 ROOT 下的视频文件。"""
    out = []
    for dirpath, dirnames, filenames in os.walk(ROOT):
        dirnames[:] = [d for d in dirnames if not d.startswith(".")]
        for fn in filenames:
            if os.path.splitext(fn)[1].lower() not in VIDEO_EXT:
                continue
            full = os.path.join(dirpath, fn)
            try:
                size = os.path.getsize(full)
            except OSError:
                continue
            rel = os.path.relpath(full, ROOT).replace("\\", "/")
            out.append({"name": fn, "path": rel, "size": size})
    out.sort(key=lambda x: x["path"])
    return out


def safe_path(rel):
    """把相对路径解析成 ROOT 下的绝对路径，阻止 ../ 穿越。返回 None 表示非法。"""
    if not rel:
        return None
    rel = rel.replace("/", os.sep).replace("\\", os.sep)
    full = os.path.realpath(os.path.join(ROOT, rel))
    root_real = os.path.realpath(ROOT)
    norm_full = os.path.normcase(full)
    norm_root = os.path.normcase(root_real)
    if not (norm_full.startswith(norm_root + os.sep) or norm_full == norm_root):
        return None
    if not os.path.isfile(full):
        return None
    return full


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        # 视频流会产生大量日志，只打印关键请求
        pass

    def _head(self, code, headers, body_len=0):
        self.send_response(code)
        for k, v in headers:
            self.send_header(k, v)
        self.send_header("Content-Length", str(body_len))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()

    def _send(self, code, body, ctype="text/plain; charset=utf-8"):
        if isinstance(body, str):
            body = body.encode("utf-8")
        self._head(code, [("Content-Type", ctype)], len(body))
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _json(self, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self._send(200, body, "application/json; charset=utf-8")

    def do_HEAD(self):
        u = urllib.parse.urlparse(self.path)
        if urllib.parse.unquote(u.path) == "/api/play":
            self._serve_video(urllib.parse.parse_qs(u.query).get("path", [""])[0], head_only=True)
        else:
            self._head(200, [("Content-Type", "text/plain")], 0)

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        path = urllib.parse.unquote(u.path)

        if path == "/api/ping":
            self._send(200, "pong")
        elif path == "/api/list":
            self._json({"root": ROOT, "files": scan_videos()})
        elif path == "/api/play":
            self._serve_video(urllib.parse.parse_qs(u.query).get("path", [""])[0])
        elif path == "/":
            self._send(200, "Family Video Server OK. Use the Android app.", "text/plain; charset=utf-8")
        else:
            self._send(404, "not found")

    def _serve_video(self, rel, head_only=False):
        full = safe_path(rel)
        if not full:
            self._send(404, "video not found")
            return
        cache = cached_video(rel)
        if cache:
            print("serve transcoded: %s" % rel, flush=True)
            full = cache
        size = os.path.getsize(full)
        ctype = mimetypes.guess_type(full)[0] or "video/mp4"
        base_headers = [
            ("Content-Type", ctype),
            ("Accept-Ranges", "bytes"),
            ("Access-Control-Allow-Origin", "*"),
        ]

        rng = self.headers.get("Range") or self.headers.get("range")
        if rng:
            m = re.match(r"bytes=(\d*)-(\d*)", rng.strip())
            if not m:
                self._head(416, [("Content-Range", "bytes */%d" % size)] + base_headers)
                return
            start = int(m.group(1)) if m.group(1) else 0
            end = int(m.group(2)) if m.group(2) else size - 1
            if start >= size:
                self._head(416, [("Content-Range", "bytes */%d" % size)] + base_headers)
                return
            end = min(end, size - 1)
            length = end - start + 1
            headers = [
                ("Content-Range", "bytes %d-%d/%d" % (start, end, size)),
            ] + base_headers
            self._head(206, headers, length)
            if head_only:
                return
            try:
                with open(full, "rb") as f:
                    f.seek(start)
                    left = length
                    while left > 0:
                        chunk = f.read(min(64 * 1024, left))
                        if not chunk:
                            break
                        self.wfile.write(chunk)
                        left -= len(chunk)
            except (BrokenPipeError, ConnectionResetError):
                pass
        else:
            self._head(200, base_headers, size)
            if head_only:
                return
            try:
                with open(full, "rb") as f:
                    while True:
                        chunk = f.read(64 * 1024)
                        if not chunk:
                            break
                        self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError):
                pass


def main():
    global ROOT, PORT
    if len(sys.argv) > 1:
        ROOT = sys.argv[1]
    if len(sys.argv) > 2:
        try:
            PORT = int(sys.argv[2])
        except ValueError:
            print("端口必须是数字")
            return
    ROOT = os.path.abspath(ROOT)
    if not os.path.isdir(ROOT):
        print("视频目录不存在: %s" % ROOT)
        print("用法: video_server.py [视频目录] [端口]")
        return

    videos = scan_videos()
    ip = local_ip()
    line = "=" * 58
    print(line)
    print("  家庭影院 - 局域网视频服务器已启动")
    print(line)
    print("  视频目录 : %s" % ROOT)
    print("  本机地址 : http://%s:%d" % (ip, PORT))
    print("  视频数量 : %d" % len(videos))
    for v in videos[:10]:
        print("    - %s (%.1f MB)" % (v["path"], v["size"] / 1048576.0))
    if len(videos) > 10:
        print("    ... 还有 %d 个" % (len(videos) - 10))
    print(line)
    print("  在平板上打开「家庭影院」App，会自动搜索本机；")
    print("  若搜索不到，手动输入上面的地址即可。")
    print("  按 Ctrl+C 停止服务。")
    print(line)
    sys.stdout.flush()

    srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    srv.daemon_threads = True
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        print("\n服务已停止")
        srv.shutdown()


if __name__ == "__main__":
    main()
