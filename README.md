# 家庭影院

把电脑变成视频服务器，平板/手机当播放器。适合给孩子在平板上看动画片：
电脑上放视频，平板上点开就看，不用拷来拷去，也不用买会员。

- **电脑端**：一个 `video_server.py`，标准库实现，不用装任何依赖
- **平板端**：一个几万字节的 APK，自动发现电脑、列出视频、播放、连播

配合 [动画管家](https://github.com/3xp10it/kidscreen) 使用效果更好：
到点自动暂停播放，管住看动画的时长。

## 功能

**平板端**

- 自动扫描局域网找到电脑上的服务器，也可以手动输地址
- 按文件夹浏览，显示每个文件夹里的视频数量
- 播放支持拖动进度、上一集/下一集、自动连播（播完一集自动下一集）
- 「铺满屏幕 / 完整显示」切换，默认按视频比例自动选，避免切掉字幕
- **最近播放 / 断点续播**：记住看到哪儿，下次点一下接着看，并且往回倒 20 秒
  帮你想起来上次播了什么；文件夹列表里也会标「· 看到 0:57」
- 刚点开看了一两秒就按返回，也会立刻记成「最近播放」第一条；重看旧视频同样会置顶
- 播完自动标记「已看完」，下次点它从头播

**电脑端**

- 递归扫描视频目录，支持 mp4/mkv/avi/mov/webm/flv/wmv/m4v/ts/rmvb 等
- HTTP Range，进度条可以随便拖
- `/api/ping` 供 App 自动发现

## 用法

### 1. 电脑上起服务

```bash
python video_server.py                    # 默认 C:\Users\<你>\Videos，端口 8899
python video_server.py D:\动画              # 指定视频目录
python video_server.py D:\动画 9999         # 指定目录和端口
```

启动后它会打印本机 IP，比如 `http://192.168.1.7:8899`。

### 2. 平板上装 App

编译产物是 `app.apk`，`adb install -r app.apk` 或直接拷到平板上装。

打开后会自动搜索局域网里的服务器；搜不到就手动填 `192.168.1.7:8899` 点连接。

## 编译

不用 Gradle，`build.py` 直接调 aapt2 → javac → d8 → zipalign → apksigner：

```bash
python build.py
```

默认路径可以用环境变量覆盖：

| 变量 | 默认值 |
|---|---|
| `ANDROID_DEV` | `C:\Android\dev` |
| `ANDROID_BUILD_TOOLS` | `<DEV>\android-14` |
| `ANDROID_JAR` | `<DEV>\android-13\android.jar` |
| `JAVA_BIN` | `<DEV>\jdk-17.0.21.1+2\bin` |

## 代码结构

```
src/com/wb/videoplayer/
  MainActivity.java    主界面：发现服务器、文件夹浏览、最近播放
  PlayerActivity.java  播放页：VideoView + 控制条 + 连播 + 进度记录
  CoverVideoView.java  支持「铺满 / 完整显示」两种显示模式的 VideoView
  PlayHistory.java     播放进度存储（SharedPreferences + JSON）
  Playlist.java        播放列表进程内共享（三千多个文件塞 Intent 会超 Binder 上限）
video_server.py        电脑端 HTTP 视频服务器
transcode_4k.py        4K 视频转码辅助脚本（可选）
transcode_cache.py     转码缓存（可选）
```

## 更新记录

- **v1.4**：修复「最近播放」更新不及时 ——
  之前新视频要连续看满 5 秒才会记录，重看旧视频时进度没超过旧值也会被跳过，
  导致点开一个视频看一两秒就返回，「最近播放」里还是更早的那一条。
  现在只要开始播放就立刻把它置顶为最近播放第一条（进度仍然只前进不后退）。

## 已知限制

- 服务器 IP 变了不用重新记进度：记录按**文件相对路径**存，不绑 IP
- 换电脑或改了视频目录结构，旧记录会对不上，点的时候提示「服务器上没找到这个视频」
- 进度最多每 10 秒落一次盘，直接划掉卡片杀进程最多丢 10 秒；正常返回、按 Home、
  被动画管家暂停都会立刻保存

## License

MIT
