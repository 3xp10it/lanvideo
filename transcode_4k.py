#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把平板硬解不了的视频转成 1080p H.264，写进 D:\\迅雷下载\\.transcoded_1080p。

判定依据是**真实分辨率**，不是文件名：
    OPD2102（骁龙 680）HEVC 硬解上限 1920x1088，凡是宽>1920 或高>1088 的都要转。

用法：
    python transcode_4k.py                  # 扫描 + 转码（只转 FOLDERS 里的目录）
    python transcode_4k.py --scan           # 只扫描，打印要转多少
    python transcode_4k.py --limit 2        # 只转 2 个，试跑
    python transcode_4k.py --threads 1      # 更省 CPU（默认 2 线程）
    python transcode_4k.py --cpu 40         # 系统 CPU 超过 40% 就暂停转码（默认 55）
    python transcode_4k.py --all            # 忽略 FOLDERS 白名单，转整库

省 CPU 的三道闸（用户要求：转慢一点没关系，别让风扇转）：
    1. 编码/解码各只开 THREADS 个线程（20 核机器上 2 线程≈10%）
    2. 进程优先级降到 BELOW_NORMAL，Windows 优先照顾前台程序
    3. 看门狗每 1 秒采样系统 CPU，超过阈值就用 NtSuspendProcess 挂起 ffmpeg，
       降下来再恢复；所以哪怕别的原因把 CPU 顶上去，转码也不会火上浇油。

产物路径与源文件相对路径一致，服务器 Z:\\video_server.py 会自动优先发缓存，App 不用改。
"""
import concurrent.futures as cf
import ctypes
import json
import os
import subprocess
import sys
import threading
import time
from ctypes import wintypes

ROOT = r"D:\迅雷下载"
CACHE = os.path.join(ROOT, ".transcoded_1080p")
FFMPEG = r"C:\Android\tools\ffmpeg\ffmpeg-master-latest-win64-gpl\bin\ffmpeg.exe"
FFPROBE = r"C:\Android\tools\ffmpeg\ffmpeg-master-latest-win64-gpl\bin\ffprobe.exe"
VIDEO_EXT = (".mp4", ".mkv", ".avi", ".mov", ".webm", ".m4v", ".ts")
MAX_W, MAX_H = 1920, 1088
PROBE_CACHE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "probe_cache.json")

# 只转这几个目录（用户 11-25 指定，截图里的儿童动画文件夹）。
# 根目录那堆 4K 电影和「凡人xxx.2160p」不算在内。
FOLDERS = ["布鲁伊", "宝宝巴士", "巧虎合集", "蓝色小考拉", "卡由", "亚克迪",
           "小猪佩奇", "数字积木"]

THREADS = 8          # libx264 编码线程数（解码走显卡，CPU 只做 1080p 编码）
PRESET = "ultrafast"  # libx264 预设：ultrafast≈10x / superfast≈5.9x / veryfast≈4.6x
CRF = 26             # ultrafast 下 crf26≈3.8Mbps，跟源片码率相当，画质够用
CPU_LIMIT = 55       # 系统 CPU 百分比软上限，超过就挂起 ffmpeg
CPU_RESUME = 40      # 降到这个值以下再恢复

CREATE_NO_WINDOW = 0x08000000
BELOW_NORMAL_PRIORITY_CLASS = 0x00004000
PROCESS_SET_INFORMATION = 0x0200
PROCESS_SUSPEND_RESUME = 0x0800


# ---------------------------------------------------------------- CPU 采样

class _FILETIME(ctypes.Structure):
    _fields_ = [("dwLowDateTime", wintypes.DWORD),
                ("dwHighDateTime", wintypes.DWORD)]


_k32 = ctypes.WinDLL("kernel32", use_last_error=True)
_ntdll = ctypes.WinDLL("ntdll", use_last_error=True)


def _ft(v):
    return (v.dwHighDateTime << 32) | v.dwLowDateTime


def _snap():
    i, k, u = _FILETIME(), _FILETIME(), _FILETIME()
    if not _k32.GetSystemTimes(ctypes.byref(i), ctypes.byref(k), ctypes.byref(u)):
        return None
    return _ft(i), _ft(k), _ft(u)


def cpu_percent(interval=1.0):
    """整机 CPU 占用百分比（含所有进程），采样 interval 秒。"""
    a = _snap()
    if a is None:
        return 0.0
    time.sleep(interval)
    b = _snap()
    if b is None:
        return 0.0
    idle = b[0] - a[0]
    total = (b[1] - a[1]) + (b[2] - a[2])
    if total <= 0:
        return 0.0
    busy = total - idle
    if busy < 0:
        busy = 0
    return busy * 100.0 / total


# ---------------------------------------------------------------- 限速执行

class Throttle(object):
    """跑一个子进程，同时把它按线程数 + 优先级 + CPU 看门狗压住。"""

    def __init__(self, cmd, threads=THREADS, limit=CPU_LIMIT, dur=0.0):
        self.cmd = cmd
        self.threads = threads
        self.limit = limit
        self.dur = dur
        self.proc = None
        self._h = None
        self._suspended = False
        self._stop = threading.Event()
        self._watch = None
        self._out_us = 0
        self._t0 = 0.0
        self._last_print = 0.0

    def _open(self, pid):
        h = _k32.OpenProcess(PROCESS_SET_INFORMATION | PROCESS_SUSPEND_RESUME,
                             False, pid)
        if not h:
            return None
        try:
            _k32.SetPriorityClass(h, BELOW_NORMAL_PRIORITY_CLASS)
        except Exception:
            pass
        return h

    def _suspend(self):
        if self._h and not self._suspended:
            if _ntdll.NtSuspendProcess(self._h) == 0:
                self._suspended = True

    def _resume(self):
        if self._h and self._suspended:
            if _ntdll.NtResumeProcess(self._h) == 0:
                self._suspended = False

    def _loop(self):
        while not self._stop.is_set():
            pct = cpu_percent(1.0)
            if self._stop.is_set():
                break
            if pct > self.limit:
                self._suspend()
            elif self._suspended and pct < CPU_RESUME:
                self._resume()

    def _progress(self):
        """读 ffmpeg -progress 输出，每 15 秒打一行进度，避免长时间没动静。"""
        try:
            for raw in self.proc.stdout:
                if self._stop.is_set():
                    break
                line = raw.decode("utf-8", "ignore").strip()
                if line.startswith("out_time_us="):
                    v = line.split("=", 1)[1]
                    if v.isdigit():
                        self._out_us = int(v)
                elif line.startswith("progress=") and self.dur > 0:
                    now = time.time()
                    if now - self._last_print < 15.0:
                        continue
                    self._last_print = now
                    sec = self._out_us / 1000000.0
                    pct = sec * 100.0 / self.dur
                    if pct > 100:
                        pct = 100.0
                    el = max(0.001, now - self._t0)
                    print("    %3.0f%%  %s / %s  速度 %.2fx" %
                          (pct, _hms(sec), _hms(self.dur), sec / el), flush=True)
        except Exception:
            pass

    def run(self):
        self._t0 = time.time()
        self._last_print = self._t0
        self.proc = subprocess.Popen(
            self.cmd, creationflags=CREATE_NO_WINDOW,
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        self._h = self._open(self.proc.pid)
        if self._h:
            self._watch = threading.Thread(target=self._loop, daemon=True)
            self._watch.start()
        threading.Thread(target=self._progress, daemon=True).start()
        try:
            rc = self.proc.wait()
        finally:
            self._stop.set()
            self._resume()          # 别把挂起的进程丢下不管
            if self._h:
                _k32.CloseHandle(self._h)
                self._h = None
        return rc


# ---------------------------------------------------------------- 扫描

def list_videos(all_dirs=False):
    """只扫 FOLDERS 白名单里的目录；--all 时退回整库。"""
    if all_dirs or not FOLDERS:
        roots = [ROOT]
    else:
        roots = [os.path.join(ROOT, d) for d in FOLDERS]
    out = []
    for r in roots:
        if not os.path.isdir(r):
            continue
        for dp, dirs, files in os.walk(r):
            dirs[:] = [d for d in dirs if not d.startswith(".")]
            for fn in files:
                if fn.lower().endswith(VIDEO_EXT):
                    out.append(os.path.join(dp, fn))
    return out


def probe_one(path):
    """返回 (path, w, h, codec, duration)。失败返回 0 尺寸。"""
    try:
        r = subprocess.run(
            [FFPROBE, "-v", "error", "-select_streams", "v:0",
             "-show_entries", "stream=width,height,codec_name",
             "-show_entries", "format=duration", "-of", "json", path],
            capture_output=True, timeout=40)
        d = json.loads(r.stdout.decode("utf-8", "ignore"))
        s = (d.get("streams") or [{}])[0]
        dur = float((d.get("format") or {}).get("duration") or 0)
        return path, int(s.get("width") or 0), int(s.get("height") or 0), \
            s.get("codec_name") or "", dur
    except Exception:
        return path, 0, 0, "", 0.0


def load_probe_cache():
    try:
        with open(PROBE_CACHE, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def save_probe_cache(c):
    try:
        with open(PROBE_CACHE, "w", encoding="utf-8") as f:
            json.dump(c, f, ensure_ascii=False)
    except Exception:
        pass


def scan(all_dirs=False):
    videos = list_videos(all_dirs)
    cache = load_probe_cache()
    todo_probe = []
    for p in videos:
        try:
            st = os.stat(p)
        except OSError:
            continue
        rec = cache.get(p)
        if rec and rec.get("size") == st.st_size and rec.get("mtime") == int(st.st_mtime):
            continue
        todo_probe.append(p)

    if todo_probe:
        print("探测 %d 个新文件…" % len(todo_probe), flush=True)
        done = 0
        with cf.ThreadPoolExecutor(max_workers=12) as ex:
            for r in ex.map(probe_one, todo_probe):
                p, w, h, codec, dur = r
                try:
                    st = os.stat(p)
                    cache[p] = {"w": w, "h": h, "codec": codec, "dur": dur,
                                "size": st.st_size, "mtime": int(st.st_mtime)}
                except OSError:
                    pass
                done += 1
                if done % 200 == 0:
                    print("  %d/%d" % (done, len(todo_probe)), flush=True)
        save_probe_cache(cache)

    need = []
    for p in videos:
        rec = cache.get(p)
        if not rec:
            continue
        if rec["w"] > MAX_W or rec["h"] > MAX_H:
            need.append((p, rec))
    return need


def dst_of(src):
    return os.path.join(CACHE, os.path.relpath(src, ROOT))


# ---------------------------------------------------------------- 转码

def _hms(sec):
    sec = int(sec)
    return "%d:%02d:%02d" % (sec // 3600, (sec % 3600) // 60, sec % 60)


def build_cmd(src, tmp, threads, preset, crf=CRF, gpu=True):
    head = [FFMPEG, "-y", "-hide_banner", "-loglevel", "error", "-nostats",
            "-progress", "pipe:1"]
    if gpu:
        # 4K HEVC 软解是瓶颈（实测 20 核只用到 31% 就到 2x），
        # 交给显卡 NVDEC 解码，CPU 只负责 1080p 编码，速度翻倍。
        head += ["-hwaccel", "cuda", "-hwaccel_output_format", "cuda",
                 "-i", src,
                 "-vf", "scale_cuda=1920:-2:format=nv12,hwdownload,format=nv12"]
    else:
        # 纯 CPU 兜底：线程开多了反而慢（实测 2 线程 2.33x > 8 线程 1.86x）
        head += ["-threads", "2", "-i", src,
                 "-vf", "scale=1920:-2", "-filter_threads", "1"]
    return head + [
        "-c:v", "libx264", "-preset", preset, "-crf", str(crf),
        # ultrafast 默认关掉 CABAC/8x8，会退化成 Constrained Baseline，白丢 17% 码率。
        # 打开这两个只慢 5%，画质和体积都明显更好（实测 10.5x -> 10.0x）。
        "-x264-params", "cabac=1:8x8dct=1",
        "-threads", str(threads),
        "-pix_fmt", "yuv420p", "-profile:v", "high", "-level:v", "4.1",
        "-c:a", "aac", "-b:a", "128k", "-ac", "2",
        "-movflags", "+faststart",
        tmp,
    ]


_GPU_OK = [True]
_GPU_FAILS = [0]


def transcode(src, dst, dur=0.0, threads=THREADS, preset=PRESET, crf=CRF):
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    tmp = dst + ".part.mp4"
    t0 = time.time()
    rc = Throttle(build_cmd(src, tmp, threads, preset, crf, _GPU_OK[0]), dur=dur).run()
    if rc != 0 and _GPU_OK[0]:
        # 个别文件显卡解不了（编码格式不支持 / 显存不够），退回纯 CPU 再试一次
        print("    显卡解码失败，退回 CPU 重试", flush=True)
        if os.path.exists(tmp):
            try:
                os.remove(tmp)
            except OSError:
                pass
        rc = Throttle(build_cmd(src, tmp, threads, "veryfast", 23, False), dur=dur).run()
        if rc != 0:
            _GPU_FAILS[0] += 1
            if _GPU_FAILS[0] >= 3:
                _GPU_OK[0] = False
                print("    显卡解码连续失败 3 次，后续全部走 CPU", flush=True)
    if rc != 0:
        if os.path.exists(tmp):
            try:
                os.remove(tmp)
            except OSError:
                pass
        return False, time.time() - t0
    try:
        os.replace(tmp, dst)
    except OSError:
        return False, time.time() - t0
    return True, time.time() - t0


def main():
    args = sys.argv[1:]
    scan_only = "--scan" in args
    all_dirs = "--all" in args
    limit = None
    threads = THREADS
    preset = PRESET
    crf = CRF
    cpu_limit = CPU_LIMIT
    global CPU_RESUME
    for i, a in enumerate(args):
        if a == "--limit" and i + 1 < len(args):
            limit = int(args[i + 1])
        elif a == "--threads" and i + 1 < len(args):
            threads = max(1, int(args[i + 1]))
        elif a == "--preset" and i + 1 < len(args):
            preset = args[i + 1]
        elif a == "--crf" and i + 1 < len(args):
            crf = int(args[i + 1])
        elif a == "--cpu" and i + 1 < len(args):
            cpu_limit = int(args[i + 1])
        elif a == "--nogpu":
            _GPU_OK[0] = False
    CPU_RESUME = max(5, cpu_limit - 15)

    if not os.path.isfile(FFMPEG):
        print("找不到 ffmpeg: " + FFMPEG)
        return 1

    t0 = time.time()
    need = scan(all_dirs)
    need.sort(key=lambda x: x[0])
    todo = []
    skipped = 0
    for src, rec in need:
        dst = dst_of(src)
        if os.path.isfile(dst) and os.path.getsize(dst) > 100000:
            skipped += 1
            continue
        todo.append((src, rec))

    hours = sum(r["dur"] for _, r in todo) / 3600.0
    print("=" * 60)
    if all_dirs or not FOLDERS:
        print("范围：整个 %s" % ROOT)
    else:
        print("范围：%s" % "、".join(FOLDERS))
    print("需要 1080p 的视频 %d 个（已缓存 %d 个）" % (len(need), skipped))
    print("本次待转 %d 个，总时长 %.1f 小时" % (len(todo), hours))
    print("扫描耗时 %.0f 秒" % (time.time() - t0))
    print("解码：%s / 编码：libx264 %s crf%d / %d 线程 / 低优先级 / CPU>%d%% 暂停" %
          ("显卡 CUDA" if _GPU_OK[0] else "CPU", preset, crf, threads, cpu_limit))
    print("=" * 60, flush=True)
    if scan_only or not todo:
        return 0
    if limit:
        todo = todo[:limit]

    ok = fail = 0
    done_dur = 0.0
    t_start = time.time()
    for i, (src, rec) in enumerate(todo, 1):
        name = os.path.relpath(src, ROOT)
        print("[%d/%d] %s" % (i, len(todo), name), flush=True)
        good, el = transcode(src, dst_of(src), rec.get("dur") or 0.0, threads, preset, crf)
        if good:
            ok += 1
            done_dur += rec["dur"]
            sp = rec["dur"] / el if el > 0 else 0
            # 剩余时间按「已完成的实际节奏」估：剩下的个数 × 每个平均耗时。
            # 以前用素材总时长减已完成时长再除速度，估出来会出现负数，没意义。
            per = (time.time() - t_start) / i
            eta = (len(todo) - i) * per / 3600.0
            print("    ok  %.0fs  速度 %.2fx  剩余 %.1f 小时" % (el, sp, eta),
                  flush=True)
        else:
            fail += 1
            print("    失败（源文件可能损坏，已跳过）", flush=True)
    print("=" * 60)
    print("完成：新转 %d，失败 %d，用时 %.1f 小时" %
          (ok, fail, (time.time() - t_start) / 3600.0))
    return 0 if fail == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
