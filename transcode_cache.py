#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把平板硬解不了的 4K/H.265 视频转成 1080p H.264，写进视频服务器的缓存目录。

用法：
    python transcode_cache.py                # 默认处理 D:\\迅雷下载 下的小猪佩奇 4K 集
    python transcode_cache.py <关键词>        # 只处理文件名含该关键词的视频
    python transcode_cache.py --all-4k       # 处理所有文件名含 4K/2160p/H265/HEVC 的视频（量大，谨慎）

转码产物：D:\\迅雷下载\\.transcoded_1080p\\<原相对路径>
服务器 Z:\\video_server.py 会自动优先发送同名缓存文件，App 不需要改。
"""
import os
import subprocess
import sys

ROOT = r"D:\迅雷下载"
CACHE = os.path.join(ROOT, ".transcoded_1080p")
FFMPEG = r"C:\Android\tools\ffmpeg\ffmpeg-master-latest-win64-gpl\bin\ffmpeg.exe"
FFPROBE = r"C:\Android\tools\ffmpeg\ffmpeg-master-latest-win64-gpl\bin\ffprobe.exe"
VIDEO_EXT = (".mp4", ".mkv", ".avi", ".mov", ".webm", ".m4v", ".ts")
SCALE = "1920:-2"          # 高度取偶数，保持比例
CRF = "23"
PRESET = "veryfast"


def find_targets(keyword=None, all4k=False):
    out = []
    for dp, dirs, files in os.walk(ROOT):
        dirs[:] = [d for d in dirs if not d.startswith(".")]
        for fn in files:
            if not fn.lower().endswith(VIDEO_EXT):
                continue
            low = fn.lower()
            if all4k:
                if not any(p in low for p in ("4k", "2160p", "h265", "hevc")):
                    continue
            elif keyword:
                if keyword.lower() not in low:
                    continue
            else:
                if "peppa" not in low or "4k" not in low or "h265" not in low:
                    continue
            out.append(os.path.join(dp, fn))
    return sorted(out)


def cache_path(src):
    rel = os.path.relpath(src, ROOT)
    return os.path.join(CACHE, rel)


def transcode(src, dst):
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    tmp = dst + ".part.mp4"
    cmd = [
        FFMPEG, "-y", "-hide_banner", "-loglevel", "error", "-stats",
        "-i", src,
        "-vf", "scale=%s" % SCALE,
        "-c:v", "libx264", "-preset", PRESET, "-crf", CRF,
        "-pix_fmt", "yuv420p", "-profile:v", "high", "-level:v", "4.1",
        "-c:a", "aac", "-b:a", "128k", "-ac", "2",
        "-movflags", "+faststart",
        tmp,
    ]
    print("→ " + os.path.basename(src), flush=True)
    rc = subprocess.call(cmd)
    if rc != 0:
        print("  转码失败 rc=%d" % rc, flush=True)
        if os.path.exists(tmp):
            os.remove(tmp)
        return False
    os.replace(tmp, dst)
    print("  完成 %.1f MB" % (os.path.getsize(dst) / 1048576.0), flush=True)
    return True


def main():
    if not os.path.isfile(FFMPEG):
        print("找不到 ffmpeg: " + FFMPEG)
        return 1
    keyword = None
    all4k = False
    for arg in sys.argv[1:]:
        if arg == "--all-4k":
            all4k = True
        else:
            keyword = arg
    targets = find_targets(keyword, all4k)
    print("待处理 %d 个视频，缓存目录 %s" % (len(targets), CACHE), flush=True)
    ok = skip = fail = 0
    for src in targets:
        dst = cache_path(src)
        if os.path.isfile(dst) and os.path.getsize(dst) > 100000:
            skip += 1
            continue
        if transcode(src, dst):
            ok += 1
        else:
            fail += 1
    print("完成：新转 %d，跳过 %d，失败 %d" % (ok, skip, fail), flush=True)
    return 0 if fail == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
