package com.wb.videoplayer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 家庭影院主界面：
 * 1) 自动扫描局域网里运行 video_server.py 的电脑（9999 端口）
 * 2) 列出电脑上的视频，点击交给 PlayerActivity 播放
 */
public class MainActivity extends Activity {
    private static final int PORT = 9999;
    private EditText addrEdit;
    private TextView statusText;
    private LinearLayout listBox;
    private LinearLayout recentBox;   // 「最近播放」区，固定在列表上方
    private String baseUrl = "";
    private String[] playUrls;      // 服务器上所有视频的播放地址（供连播）
    private String[] playNames;     // 对应名字
    private String[] playPaths;     // 对应服务器相对路径（记进度用）
    private JSONArray allFiles;     // 服务器上所有视频的原始列表
    private String currentFolder = "";  // 当前浏览的相对文件夹，"" 表示根目录
    private final Handler handler = new Handler(Looper.getMainLooper());

    /** 文件夹树节点：子文件夹 + 本层视频（存 allFiles 里的下标）。 */
    private static class FolderNode {
        LinkedHashMap<String, FolderNode> dirs = new LinkedHashMap<String, FolderNode>();
        ArrayList<Integer> files = new ArrayList<Integer>();
        int total = 0;   // 含所有子文件夹的视频总数
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        log("onCreate");
        buildUi();
        autoDiscover();
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderRecent();   // 从播放器回来时进度可能变了，刷新「最近播放」
    }

    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF101822);
        root.setPadding((int) dp(18), (int) dp(22), (int) dp(18), (int) dp(14));

        TextView title = new TextView(this);
        title.setText("家庭影院");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26);
        title.setGravity(Gravity.CENTER);
        root.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView sub = new TextView(this);
        sub.setText("电脑当服务器 · 平板看视频");
        sub.setTextColor(0xFF8FA6BF);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.bottomMargin = (int) dp(14);
        root.addView(sub, subLp);

        // 地址输入行
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        addrEdit = new EditText(this);
        addrEdit.setHint("服务器地址，如 192.168.1.7:9999");
        addrEdit.setHintTextColor(0xFF6B7E93);
        addrEdit.setTextColor(0xFFFFFFFF);
        addrEdit.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        addrEdit.setSingleLine(true);
        addrEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        addrEdit.setBackgroundColor(0xFF1E2B3A);
        addrEdit.setPadding((int) dp(10), (int) dp(10), (int) dp(10), (int) dp(10));
        LinearLayout.LayoutParams addrLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        addrLp.rightMargin = (int) dp(8);
        row.addView(addrEdit, addrLp);

        Button scanBtn = new Button(this);
        scanBtn.setText("搜索");
        scanBtn.setTextColor(0xFFFFFFFF);
        scanBtn.setBackgroundColor(0xFF2E7D32);
        scanBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                statusText.setText("正在搜索局域网服务器…");
                autoDiscover();
            }
        });
        LinearLayout.LayoutParams scanLp = new LinearLayout.LayoutParams(
                (int) dp(72), ViewGroup.LayoutParams.WRAP_CONTENT);
        scanLp.rightMargin = (int) dp(8);
        row.addView(scanBtn, scanLp);

        Button connBtn = new Button(this);
        connBtn.setText("连接");
        connBtn.setTextColor(0xFFFFFFFF);
        connBtn.setBackgroundColor(0xFF1565C0);
        connBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                connectTo(addrEdit.getText().toString().trim());
            }
        });
        row.addView(connBtn, new LinearLayout.LayoutParams(
                (int) dp(72), ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        statusText = new TextView(this);
        statusText.setText("正在搜索电脑服务器…");
        statusText.setTextColor(0xFFB0C4DE);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = (int) dp(10);
        stLp.bottomMargin = (int) dp(10);
        root.addView(statusText, stLp);

        ScrollView sv = new ScrollView(this);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        // 最近播放：放在文件列表上方，进入 app 第一眼就能接着上次看
        recentBox = new LinearLayout(this);
        recentBox.setOrientation(LinearLayout.VERTICAL);
        page.addView(recentBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        page.addView(listBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        sv.addView(page, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    /**
     * 唤醒服务器：对本网段每台机器的 8888 端口调用 fuzhu news.py 的
     * /ensure_video_server 接口，让它确保本机 video_server.py 在运行。
     * 用 CountDownLatch 并发，最多等 6 秒；失败不影响后续扫描。
     */
    private void wakeServer(String prefix) {
        final CountDownLatch latch = new CountDownLatch(254);
        ExecutorService pool = Executors.newFixedThreadPool(48);
        for (int i = 1; i <= 254; i++) {
            final String host = prefix + "." + i;
            pool.execute(new Runnable() {
                public void run() {
                    try {
                        httpGet("http://" + host + ":8888/ensure_video_server", 500, 3000);
                    } catch (Throwable ignored) {
                    } finally {
                        latch.countDown();
                    }
                }
            });
        }
        try {
            latch.await(6, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        pool.shutdownNow();
        log("wakeServer done");
    }

    /** 扫描本网段所有 IP 的 9999 端口，找 /api/ping 返回 pong 的服务器。 */
    private void autoDiscover() {
        new Thread(new Runnable() {
            public void run() {
                String prefix = ipPrefix();
                if (prefix == null) {
                    handler.post(new Runnable() {
                        public void run() {
                            statusText.setText("未连上 Wi-Fi，请手动输入服务器地址");
                        }
                    });
                    return;
                }
                // 先唤醒 fuzhu 上的 video_server（若未运行会被独立启动），再扫描
                wakeServer(prefix);
                final AtomicReference<String> found = new AtomicReference<String>();
                final CountDownLatch latch = new CountDownLatch(254);
                ExecutorService pool = Executors.newFixedThreadPool(48);
                for (int i = 1; i <= 254; i++) {
                    final String host = prefix + "." + i;
                    pool.execute(new Runnable() {
                        public void run() {
                            try {
                                if (found.get() == null) {
                                    String r = httpGet("http://" + host + ":" + PORT + "/api/ping", 400, 700);
                                    if ("pong".equals(r)) {
                                        found.compareAndSet(null, host);
                                    }
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                latch.countDown();
                            }
                        }
                    });
                }
                try {
                    latch.await(12, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                pool.shutdownNow();
                final String host = found.get();
                log("discover prefix=" + prefix + " found=" + host);
                handler.post(new Runnable() {
                    public void run() {
                        if (host != null) {
                            String url = "http://" + host + ":" + PORT;
                            addrEdit.setText(url);
                            connectTo(url);
                        } else {
                            statusText.setText("没找到服务器。请确认电脑上的 video_server.py 已启动；"
                                    + "也可手动输入地址后点连接。");
                        }
                    }
                });
            }
        }, "discover").start();
    }

    private String ipPrefix() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            int ip = wm.getConnectionInfo().getIpAddress();
            if (ip == 0) return null;
            return (ip & 255) + "." + ((ip >> 8) & 255) + "." + ((ip >> 16) & 255);
        } catch (Throwable t) {
            log("ipPrefix fail " + t);
            return null;
        }
    }

    private void connectTo(String addr) {
        if (addr == null || addr.length() == 0) {
            toast("请输入服务器地址");
            return;
        }
        if (!addr.startsWith("http://") && !addr.startsWith("https://")) {
            addr = "http://" + addr;
        }
        while (addr.endsWith("/")) {
            addr = addr.substring(0, addr.length() - 1);
        }
        final String url = addr;
        baseUrl = url;
        statusText.setText("正在连接 " + url + " …");
        log("connect " + url);
        new Thread(new Runnable() {
            public void run() {
                try {
                    String r = httpGet(url + "/api/list", 3000, 8000);
                    final JSONArray files = new JSONObject(r).getJSONArray("files");
                    handler.post(new Runnable() {
                        public void run() {
                            renderList(files);
                        }
                    });
                } catch (final Exception e) {
                    handler.post(new Runnable() {
                        public void run() {
                            statusText.setText("连接失败：" + e.getMessage());
                            log("connect fail " + e);
                        }
                    });
                }
            }
        }, "connect").start();
    }

    private void renderList(final JSONArray files) {
        allFiles = files;
        currentFolder = "";   // 重新连接时回到根目录
        final int n = files.length();
        playUrls = new String[n];
        playNames = new String[n];
        playPaths = new String[n];
        for (int i = 0; i < n; i++) {
            try {
                JSONObject f = files.getJSONObject(i);
                String path = f.getString("path");
                playUrls[i] = baseUrl + "/api/play?path=" + URLEncoder.encode(path, "UTF-8");
                playNames[i] = f.getString("name");
                playPaths[i] = path;
            } catch (Exception ignored) {
            }
        }
        log("list " + n);
        renderFolderView();
    }

    /** 按文件夹树渲染当前层级：先子文件夹，再本层视频。 */
    private void renderFolderView() {
        listBox.removeAllViews();
        if (allFiles == null) return;

        FolderNode root = new FolderNode();
        for (int i = 0; i < allFiles.length(); i++) {
            try {
                String path = allFiles.getJSONObject(i).getString("path");
                String[] parts = path.split("/");
                FolderNode node = root;
                node.total++;
                for (int p = 0; p < parts.length - 1; p++) {
                    String dir = parts[p];
                    if (dir.length() == 0) continue;
                    FolderNode child = node.dirs.get(dir);
                    if (child == null) {
                        child = new FolderNode();
                        node.dirs.put(dir, child);
                    }
                    node = child;
                    node.total++;
                }
                node.files.add(i);
            } catch (Exception ignored) {
            }
        }

        FolderNode cur = root;
        if (currentFolder.length() > 0) {
            String[] parts = currentFolder.split("/");
            for (String dir : parts) {
                FolderNode child = cur.dirs.get(dir);
                if (child == null) break;
                cur = child;
            }
        }

        // 返回上一级
        if (currentFolder.length() > 0) {
            final String parent = currentFolder.contains("/")
                    ? currentFolder.substring(0, currentFolder.lastIndexOf('/')) : "";
            listBox.addView(makeRow("← 返回上一级", 0xFF80CBC4, 17, new View.OnClickListener() {
                public void onClick(View v) {
                    currentFolder = parent;
                    renderFolderView();
                }
            }));
        }

        // 子文件夹
        for (final Map.Entry<String, FolderNode> e : cur.dirs.entrySet()) {
            final String name = e.getKey();
            listBox.addView(makeRow("📁 " + name + "   (" + e.getValue().total + ")",
                    0xFF80CBC4, 17, new View.OnClickListener() {
                        public void onClick(View v) {
                            currentFolder = currentFolder.length() == 0 ? name : currentFolder + "/" + name;
                            renderFolderView();
                        }
                    }));
        }

        // 本层视频：连播范围限制在当前文件夹，播完最后一个回到文件夹列表
        final int scopeStart = cur.files.isEmpty() ? 0 : cur.files.get(0);
        final int scopeEnd = cur.files.isEmpty() ? -1 : cur.files.get(cur.files.size() - 1);
        // 哪些视频看过、看到哪儿：直接在列表里标出来，不用先回顶部看「最近播放」
        final Map<String, PlayHistory.Item> hist = new LinkedHashMap<String, PlayHistory.Item>();
        for (PlayHistory.Item h : PlayHistory.load(this)) {
            hist.put(h.path, h);
        }
        for (final Integer idx : cur.files) {
            try {
                JSONObject f = allFiles.getJSONObject(idx);
                final String name = f.getString("name");
                long size = f.optLong("size", 0);
                final String p = playPaths != null && idx < playPaths.length ? playPaths[idx] : null;
                PlayHistory.Item h = p == null ? null : hist.get(p);
                String tail = "";
                if (h != null) {
                    tail = h.done ? "    · 已看完" : "    · 看到 " + PlayHistory.fmt(h.pos);
                }
                listBox.addView(makeRow("▶ " + name + "    " + (size / 1048576) + " MB" + tail,
                        h != null ? 0xFFB9D4E8 : 0xFFFFFFFF, 16, new View.OnClickListener() {
                            public void onClick(View v) {
                                try {
                                    // 列表放进程内，Intent 只带下标：
                                    // 三千多个视频的 urls/names 塞进 Intent 会超过
                                    // Binder 1MB 上限，startActivity 直接失败。
                                    Playlist.set(playUrls, playNames, playPaths);
                                    Intent it = new Intent(MainActivity.this, PlayerActivity.class);
                                    it.putExtra("index", idx.intValue());
                                    it.putExtra("scopeStart", scopeStart);
                                    it.putExtra("scopeEnd", scopeEnd);
                                    startActivity(it);
                                    log("open " + name + " index=" + idx
                                            + " scope=" + scopeStart + "-" + scopeEnd);
                                } catch (Exception ex) {
                                    log("open fail " + ex);
                                }
                            }
                        }));
            } catch (Exception ignored) {
            }
        }

        String where = currentFolder.length() == 0 ? "全部文件夹" : currentFolder;
        statusText.setText("当前：" + where + " · " + cur.total + " 个视频"
                + (cur.dirs.isEmpty() ? "" : " · " + cur.dirs.size() + " 个子文件夹"));
    }

    /** 「最近播放」区：只放最近一条，带进度条，点一下往回倒 20 秒接着播。 */
    private void renderRecent() {
        if (recentBox == null) return;
        recentBox.removeAllViews();
        final ArrayList<PlayHistory.Item> items = PlayHistory.load(this);
        if (items.isEmpty()) return;

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, 0, 0, (int) dp(8));

        TextView title = new TextView(this);
        title.setText("最近播放");
        title.setTextColor(0xFF80CBC4);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        head.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView clear = new TextView(this);
        clear.setText("清空");
        clear.setTextColor(0xFF8FA6BF);
        clear.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        clear.setPadding((int) dp(10), (int) dp(4), (int) dp(6), (int) dp(4));
        clear.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("清空最近播放")
                        .setMessage("所有播放进度都会被删掉，确定吗？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                PlayHistory.clear(MainActivity.this);
                                renderRecent();
                                toast("已清空");
                            }
                        })
                        .show();
            }
        });
        head.addView(clear);
        recentBox.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 只放最近的一条：够「接着上次看」，又不占地方
        int show = Math.min(items.size(), 1);
        for (int i = 0; i < show; i++) {
            recentBox.addView(makeRecentRow(items.get(i)));
        }
        // 和下面的文件列表隔开
        View gap = new View(this);
        LinearLayout.LayoutParams gapLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) dp(14));
        recentBox.addView(gap, gapLp);
    }

    private View makeRecentRow(final PlayHistory.Item it) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(0xFF1E2B3A);
        box.setPadding((int) dp(14), (int) dp(10), (int) dp(14), (int) dp(11));
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        boxLp.bottomMargin = (int) dp(8);
        box.setLayoutParams(boxLp);

        TextView name = new TextView(this);
        name.setText("▶ " + it.name);
        name.setTextColor(0xFFFFFFFF);
        name.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView sub = new TextView(this);
        sub.setTextColor(0xFF8FA6BF);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        // 带上所属文件夹：不同剧集里都有「02. xxx」时才分得清是哪一部
        String dir = parentOf(it.path);
        String where = dir.length() == 0 ? "" : dir + " · ";
        if (it.done) {
            sub.setText(where + "已看完 · 点一下从头播放");
        } else {
            sub.setText(where + PlayHistory.fmt(it.pos) + " / " + PlayHistory.fmt(it.dur)
                    + " · 已看 " + Math.round(it.ratio() * 100) + "%");
        }
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = (int) dp(4);
        subLp.bottomMargin = (int) dp(6);
        box.addView(sub, subLp);

        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(1000);
        pb.setProgress(it.done ? 1000 : Math.round(it.ratio() * 1000));
        pb.setProgressTintList(ColorStateList.valueOf(it.done ? 0xFF4E6B7E : 0xFF4CAF50));
        pb.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF2A3A4A));
        box.addView(pb, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) dp(4)));

        box.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                resumeFrom(it);
            }
        });
        box.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("删除这条记录")
                        .setMessage(it.name)
                        .setNegativeButton("取消", null)
                        .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                PlayHistory.remove(MainActivity.this, it.path);
                                renderRecent();
                            }
                        })
                        .show();
                return true;
            }
        });
        return box;
    }

    /** 点「最近播放」：找回它在服务器列表里的下标，带上上次的位置直接播。 */
    private void resumeFrom(PlayHistory.Item it) {
        if (allFiles == null || playPaths == null || playUrls == null) {
            toast("先连接电脑服务器，再点这里继续播放");
            return;
        }
        int idx = -1;
        for (int i = 0; i < playPaths.length; i++) {
            if (it.path.equals(playPaths[i])) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            toast("服务器上没找到这个视频，可能被移动或删除了");
            log("resume miss " + it.path);
            return;
        }
        // 连播范围沿用「同一文件夹」，跟从列表点进去时的行为一致
        String dir = parentOf(it.path);
        int s = idx, e = idx;
        for (int i = 0; i < playPaths.length; i++) {
            if (playPaths[i] != null && parentOf(playPaths[i]).equals(dir)) {
                if (i < s) s = i;
                if (i > e) e = i;
            }
        }
        try {
            Playlist.set(playUrls, playNames, playPaths);
            Intent i2 = new Intent(this, PlayerActivity.class);
            i2.putExtra("index", idx);
            i2.putExtra("scopeStart", s);
            i2.putExtra("scopeEnd", e);
            i2.putExtra("startMs", it.done ? 0L : it.pos);
            startActivity(i2);
            log("resume " + it.path + " idx=" + idx + " startMs=" + (it.done ? 0 : it.pos)
                    + " scope=" + s + "-" + e);
        } catch (Exception ex) {
            log("resume fail " + ex);
        }
    }

    private static String parentOf(String p) {
        if (p == null) return "";
        int k = p.lastIndexOf('/');
        return k < 0 ? "" : p.substring(0, k);
    }

    /** 统一的列表行样式。 */
    private TextView makeRow(String text, int color, float sizeDp, View.OnClickListener click) {
        TextView item = new TextView(this);
        item.setText(text);
        item.setTextColor(color);
        item.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp);
        item.setBackgroundColor(0xFF1E2B3A);
        item.setPadding((int) dp(14), (int) dp(12), (int) dp(14), (int) dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = (int) dp(8);
        item.setLayoutParams(lp);
        item.setOnClickListener(click);
        return item;
    }

    private static String httpGet(String urlStr, int connectMs, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
        c.setRequestMethod("GET");
        int code = c.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            if (is != null) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                }
                is.close();
            }
        } finally {
            c.disconnect();
        }
        return new String(bos.toByteArray(), "UTF-8").trim();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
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
