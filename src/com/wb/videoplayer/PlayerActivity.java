package com.wb.videoplayer;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import java.io.FileOutputStream;

/** 视频播放页：用系统 VideoView 播放服务器上的视频，支持拖动进度、播完自动连播下一集。 */
public class PlayerActivity extends Activity {
    private CoverVideoView video;
    private MediaController ctrl;
    private TextView hint;
    private TextView backBtn;
    private TextView prevBtn;
    private TextView nextBtn;
    private TextView scaleBtn;              // 「铺满 / 完整显示」切换
    private int scaleMode = -1;             // -1=自动；0=完整显示；1=铺满
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideBackRunnable = new Runnable() {
        public void run() {
            if (backBtn != null) backBtn.setVisibility(View.GONE);
            if (prevBtn != null) prevBtn.setVisibility(View.GONE);
            if (nextBtn != null) nextBtn.setVisibility(View.GONE);
            if (scaleBtn != null) scaleBtn.setVisibility(View.GONE);
        }
    };

    private String[] urls;
    private String[] names;
    private String[] paths;       // 服务器相对路径，用来记播放进度
    private int index = 0;
    private int scopeStart = 0;   // 当前文件夹在全局列表里的起止下标
    private int scopeEnd = 0;
    private long startMs = 0;     // 从「最近播放」进来时的续播位置
    /** 续播时往回倒的时长：直接跳到上次那一帧，记不清前情。 */
    private static final long REWIND_MS = 20_000L;
    /** 位置比上次看到的小这么多，就认为是用户手动把进度条往回拖了（而不是缓冲抖动）。 */
    private static final long SEEK_BACK_TOLERANCE_MS = 2_000L;
    private boolean manualFinish = false;   // 用户按返回键，不再连播
    private MediaSession mediaSession;      // 让动画管家能暂停播放
    /** 上一次观察到的播放位置（毫秒）；-1 表示还没开始/刚切集。 */
    private long lastSeenPos = -1;

    /** 每 10 秒把播放位置写进「最近播放」，防止直接杀进程丢进度。 */
    private final Runnable saveTick = new Runnable() {
        public void run() {
            saveProgress();
            handler.postDelayed(this, 10000);
        }
    };

    /** 每秒盯一下播放位置，只为了发现「用户把进度条往回拖了」并立刻记下来。 */
    private final Runnable posWatch = new Runnable() {
        public void run() {
            watchPosition();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 播放强制横屏 + 隐藏系统栏，实现真正全屏
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        hideSystemUI();
        // 列表从进程内取；取不到（进程被回收后恢复）再退回 Intent 里的旧字段
        urls = Playlist.urls();
        names = Playlist.names();
        paths = Playlist.paths();
        if (urls == null) {
            urls = getIntent().getStringArrayExtra("urls");
            names = getIntent().getStringArrayExtra("names");
        }
        index = getIntent().getIntExtra("index", 0);
        startMs = getIntent().getLongExtra("startMs", 0);
        scopeStart = getIntent().getIntExtra("scopeStart", 0);
        scopeEnd = getIntent().getIntExtra("scopeEnd", urls == null ? 0 : urls.length - 1);
        if (urls == null || urls.length == 0) {
            finish();
            return;
        }
        log("play index=" + index + " total=" + urls.length + " startMs=" + startMs);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        // 裁剪掉超出屏幕的部分（center-crop 关键）
        root.setClipChildren(true);

        video = new CoverVideoView(this);
        FrameLayout.LayoutParams videoLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER);
        root.addView(video, videoLp);

        hint = new TextView(this);
        hint.setTextColor(0xFFFFFFFF);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        hint.setGravity(Gravity.CENTER);
        root.addView(hint, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        // 左上角返回箭头：默认隐藏，点屏幕时显示，点它回主页
        backBtn = new TextView(this);
        backBtn.setText("←");
        backBtn.setTextColor(0xFFFFFFFF);
        backBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 34);
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setBackgroundColor(0x80000000);   // 半透明黑底
        int bp = (int) dp(12);
        backBtn.setPadding(bp, (int) dp(4), bp, (int) dp(8));
        backBtn.setVisibility(View.GONE);
        backBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                manualFinish = true;   // 不再连播
                log("back arrow clicked");
                finish();
            }
        });
        FrameLayout.LayoutParams backLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        backLp.setMargins((int) dp(14), (int) dp(14), 0, 0);
        root.addView(backBtn, backLp);

        // 上一集 / 下一集按钮：紧挨控制条的快退/快进两侧（居中偏左右）
        prevBtn = makeEpisodeBtn("⏮ 上一集");
        prevBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { switchEpisode(-1); }
        });
        FrameLayout.LayoutParams prevLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        prevLp.setMargins((int) dp(-97), 0, 0, (int) dp(138));
        root.addView(prevBtn, prevLp);

        nextBtn = makeEpisodeBtn("下一集 ⏭");
        nextBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { switchEpisode(1); }
        });
        FrameLayout.LayoutParams nextLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        nextLp.setMargins((int) dp(155), 0, 0, (int) dp(138));
        root.addView(nextBtn, nextLp);

        // 右上角：画面比例切换。字幕一般贴在画面最下沿，
        // 铺满屏幕会切掉上下边，所以默认按视频比例自动选，切边明显就用完整显示。
        scaleBtn = makeEpisodeBtn("");
        scaleBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                scaleMode = (video.getScaleMode() == CoverVideoView.MODE_COVER)
                        ? CoverVideoView.MODE_FIT : CoverVideoView.MODE_COVER;
                video.setScaleMode(scaleMode);
                getSharedPreferences("player", MODE_PRIVATE).edit()
                        .putInt("scale_mode", scaleMode).apply();
                updateScaleBtn();
                log("scale btn -> mode=" + scaleMode);
                Toast.makeText(PlayerActivity.this,
                        scaleMode == CoverVideoView.MODE_COVER ? "铺满屏幕（可能切边）" : "完整显示（可能有黑边）",
                        Toast.LENGTH_SHORT).show();
                showControls();
            }
        });
        FrameLayout.LayoutParams scaleLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        scaleLp.setMargins(0, (int) dp(14), (int) dp(14), 0);
        root.addView(scaleBtn, scaleLp);

        setContentView(root);

        // 注册媒体会话：动画管家到点后调用 pause()，这里就停播放并停止连播
        mediaSession = new MediaSession(this, "FamilyVideoPlayer");
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPause() {
                log("external pause (动画管家?)");
                manualFinish = true;   // 被外部暂停后不再自动播下一集
                saveProgress();        // 到点被暂停也要记住看到哪儿了
                if (video != null && video.isPlaying()) video.pause();
            }
        });
        mediaSession.setActive(true);

        ctrl = new MediaController(this);
        ctrl.setMediaPlayer(video);
        video.setMediaController(ctrl);
        video.requestFocus();

        video.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            public void onPrepared(MediaPlayer mp) {
                hint.setVisibility(View.GONE);
                // 用真实视频宽高决定显示方式：比例接近就铺满，差得多就完整显示，
                // 否则上下切边会把字幕切掉（比如 1024x720 的卡由在 2000x1200 屏上要切 14%）
                video.setVideoSize(mp.getVideoWidth(), mp.getVideoHeight());
                int vw = mp.getVideoWidth(), vh = mp.getVideoHeight();
                // 屏幕尺寸要从 DisplayMetrics 取：视频 view 的 getWidth() 可能已经被
                // setVideoSize 触发的那次布局改过（会等于按视频比例算出来的宽度），
                // 拿它去比比例会得出「刚好一致」的错误结论。
                android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                int sw = dm.widthPixels;
                int sh = dm.heightPixels;
                int auto = CoverVideoView.autoMode(vw, vh, sw, sh);
                scaleMode = getSharedPreferences("player", MODE_PRIVATE)
                        .getInt("scale_mode", -1);
                video.setScaleMode(scaleMode >= 0 ? scaleMode : auto);
                updateScaleBtn();
                log("scale vw=" + vw + " vh=" + vh + " screen=" + sw + "x" + sh
                        + " auto=" + auto + " use=" + video.getScaleMode());
                // 从「最近播放」进来的：往前倒 20 秒再播，接得上剧情。
                // 只对第一次生效，切集后 onPrepared 会再触发一次，那时 startMs 已经清零了。
                if (startMs > 0) {
                    long d = mp.getDuration();
                    long seek = startMs - REWIND_MS;
                    if (seek < 0) seek = 0;
                    if (d > 0 && seek >= d - 3000) seek = 0;   // 保险：别一进去就播完
                    if (seek > 0) {
                        video.seekTo((int) seek);
                        Toast.makeText(PlayerActivity.this,
                                "从 " + PlayHistory.fmt(seek) + " 接着播（上次看到 "
                                        + PlayHistory.fmt(startMs) + "）",
                                Toast.LENGTH_LONG).show();
                        log("resume seek=" + seek + " from=" + startMs + " dur=" + d);
                    } else {
                        Toast.makeText(PlayerActivity.this,
                                "从头开始播放（上次看到 " + PlayHistory.fmt(startMs) + "）",
                                Toast.LENGTH_LONG).show();
                        log("resume from head, last=" + startMs);
                    }
                    startMs = 0;
                }
                video.start();
                // 只要开始播就把它记成「最近播放」第一条（哪怕只看一两秒就按返回）。
                // 旧逻辑要满 5 秒才记，且重看旧视频时进度没超过旧值会被跳过，
                // 导致刚点开又退出的那个视频不会出现在「最近播放」里。
                String opened = pathAt(index);
                if (opened != null && opened.length() > 0) {
                    PlayHistory.markOpened(PlayerActivity.this, opened, safeName(index),
                            video.getCurrentPosition(), mp.getDuration());
                    log("recent top " + opened + " pos=" + video.getCurrentPosition()
                            + " dur=" + mp.getDuration());
                }
                // 位置基线交给第一次 watchPosition 采样：seekTo 之后实际落点可能和
                // 目标值差几秒（关键帧对齐），不能直接拿目标值当基线，否则会被误判成往回拖。
                lastSeenPos = -1;
                handler.removeCallbacks(posWatch);
                handler.postDelayed(posWatch, 500);
                handler.removeCallbacks(saveTick);
                handler.postDelayed(saveTick, 10000);
                showControls();   // 首次进入显示控制条+返回箭头，5秒后箭头隐藏
                log("prepared idx=" + index + " name=" + safeName(index)
                        + " dur=" + mp.getDuration()
                        + " video=" + mp.getVideoWidth() + "x" + mp.getVideoHeight());
            }
        });
        // 诊断用：记录首帧渲染、视频落后音频等事件，判断软解是否丢帧
        video.setOnInfoListener(new MediaPlayer.OnInfoListener() {
            public boolean onInfo(MediaPlayer mp, int what, int extra) {
                log("info what=" + what + " extra=" + extra + " pos=" + mp.getCurrentPosition());
                return false;
            }
        });
        video.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            public boolean onError(MediaPlayer mp, int what, int extra) {
                hint.setText("播放失败，请确认电脑服务器还在运行");
                hint.setVisibility(View.VISIBLE);
                log("error idx=" + index + " what=" + what + " extra=" + extra);
                return true;
            }
        });
        video.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            public void onCompletion(MediaPlayer mp) {
                log("completed idx=" + index + " scope=" + scopeStart + "-" + scopeEnd);
                // 这一集播完了：标成「已看完」，下次从最近播放点它从头播
                String p = pathAt(index);
                if (p != null) PlayHistory.markDone(PlayerActivity.this, p, safeName(index));
                if (manualFinish) return;
                if (index + 1 <= scopeEnd) {
                    index++;
                    Toast.makeText(PlayerActivity.this,
                            "下一集：" + safeName(index), Toast.LENGTH_LONG).show();
                    log("auto next -> " + index + " " + safeName(index));
                    playCurrent();
                } else {
                    Toast.makeText(PlayerActivity.this, "本文件夹播放完毕，返回列表",
                            Toast.LENGTH_LONG).show();
                    log("folder done, back to list");
                    finish();   // 当前文件夹播完，回文件夹列表
                }
            }
        });

        playCurrent();
    }

    /** 播放当前索引的视频。 */
    private void playCurrent() {
        hint.setText("正在播放：" + safeName(index));
        hint.setVisibility(View.VISIBLE);
        lastSeenPos = -1;   // 切集：等 onPrepared 重新给起点，避免拿上一集的位置误判
        video.setVideoURI(Uri.parse(urls[index]));
    }

    /** 把当前播放位置写进「最近播放」。 */
    private void saveProgress() {
        saveProgressOf(index);
    }

    private void saveProgressOf(int i) {
        if (video == null) return;
        String p = pathAt(i);
        if (p == null || p.length() == 0) return;
        try {
            int dur = video.getDuration();
            int pos = video.getCurrentPosition();
            if (dur <= 0) return;      // 还没 prepared
            // 位置比上次看到的小很多 → 用户把进度条往回拖了，按当前位置覆盖记录
            boolean back = lastSeenPos >= 0 && pos < lastSeenPos - SEEK_BACK_TOLERANCE_MS;
            PlayHistory.record(this, p, safeName(i), pos, dur, back);
            lastSeenPos = pos;
            log("save progress " + p + " " + pos + "/" + dur + (back ? " (seek back)" : ""));
        } catch (Throwable t) {
            log("save progress fail " + t);
        }
    }

    /**
     * 每秒检查一次：如果当前位置比上一次看到的小了一大截，说明用户手动把进度条
     * 往回拖了 —— 立刻按新位置覆盖「最近播放」里的进度。
     * 正常往前走只更新内存里的 lastSeenPos，不写盘（写盘仍走每 10 秒的 saveTick）。
     */
    private void watchPosition() {
        if (video == null) return;
        try {
            int dur = video.getDuration();
            if (dur <= 0) return;
            int pos = video.getCurrentPosition();
            if (lastSeenPos < 0) {
                lastSeenPos = pos;   // 第一次采样只建基线，不做「往回拖」判断
                return;
            }
            if (pos < lastSeenPos - SEEK_BACK_TOLERANCE_MS) {
                String p = pathAt(index);
                if (p != null && p.length() > 0) {
                    PlayHistory.record(this, p, safeName(index), pos, dur, true);
                    log("seek back " + pos + " (was " + lastSeenPos + ") " + p);
                }
            }
            lastSeenPos = pos;
        } catch (Throwable ignored) {
        }
    }

    private String pathAt(int i) {
        if (paths != null && i >= 0 && i < paths.length) return paths[i];
        return null;
    }

    private String safeName(int i) {
        if (names != null && i >= 0 && i < names.length) return names[i];
        return "";
    }

    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private TextView makeEpisodeBtn(String text) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(0xFFFFFFFF);
        b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundColor(0x80000000);   // 半透明黑底
        int hp = (int) dp(12), vp = (int) dp(7);
        b.setPadding(hp, vp, hp, vp);
        b.setVisibility(View.GONE);
        return b;
    }

    /** 切集：delta=-1 上一集，+1 下一集；到边界给提示不越界。 */
    private void switchEpisode(int delta) {
        int ni = index + delta;
        if (ni < scopeStart) {
            Toast.makeText(this, "已经是第一集了", Toast.LENGTH_SHORT).show();
            return;
        }
        if (ni > scopeEnd) {
            Toast.makeText(this, "已经是最后一集了", Toast.LENGTH_SHORT).show();
            return;
        }
        saveProgress();   // 切走之前把这一集看到哪儿记下来
        index = ni;
        log("switch episode -> " + index + " " + safeName(index));        Toast.makeText(this, (delta > 0 ? "下一集：" : "上一集：") + safeName(index),
                Toast.LENGTH_SHORT).show();
        playCurrent();
        showControls();   // 切集后按钮保持显示
    }

    /** 按钮文字写的是「点了会变成什么」，避免歧义。 */
    private void updateScaleBtn() {
        if (scaleBtn == null) {
            return;
        }
        scaleBtn.setText(video != null && video.getScaleMode() == CoverVideoView.MODE_COVER
                ? "\u2921 完整显示" : "\u2921 铺满屏幕");
    }

    /** 显示返回箭头和控制条，并在 5 秒后自动隐藏箭头。 */
    private void showControls() {
        if (ctrl != null) ctrl.show(5000);
        if (backBtn != null) {
            backBtn.setVisibility(View.VISIBLE);
            if (prevBtn != null) prevBtn.setVisibility(View.VISIBLE);
            if (nextBtn != null) nextBtn.setVisibility(View.VISIBLE);
            if (scaleBtn != null) scaleBtn.setVisibility(View.VISIBLE);
            handler.removeCallbacks(hideBackRunnable);
            handler.postDelayed(hideBackRunnable, 5000);
        }
        hideSystemUI();
    }

    @Override
    public void onBackPressed() {
        manualFinish = true;    // 用户主动退出，不再连播
        log("user back");
        super.onBackPressed();
    }

    /** 沉浸式全屏：隐藏状态栏和导航栏，画面铺满。 */
    private void hideSystemUI() {
        if (getWindow() == null) return;
        // API 30+：让内容延伸到系统栏后面，配合下面的 flag 彻底隐藏
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUI();
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        showControls();   // 点屏幕显示箭头+控制条
        return super.onTouchEvent(ev);
    }

    @Override
    protected void onPause() {
        saveProgress();   // 按 Home / 切走时也记一下，5 秒的定时器可能刚好没跑到
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(saveTick);
        handler.removeCallbacks(posWatch);
        saveProgress();   // 必须在 stopPlayback 之前：停下之后位置会归零
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
            mediaSession = null;
        }
        if (video != null) {
            video.stopPlayback();
        }
        // 回主页恢复竖屏
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        super.onDestroy();
    }

    private void log(String s) {
        try {
            FileOutputStream f = openFileOutput("app.log", Context.MODE_APPEND);
            f.write((System.currentTimeMillis() + " " + s + "\n").getBytes("UTF-8"));
            f.close();
        } catch (Throwable ignored) {
        }
    }
}
