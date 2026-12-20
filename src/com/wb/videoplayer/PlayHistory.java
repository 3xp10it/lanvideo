package com.wb.videoplayer;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;

/**
 * 播放进度记录（「最近播放」）。
 *
 * 用服务器上的**相对路径**当主键，不用 URL：服务器换了 IP、端口变了，
 * 只要文件还在同一个相对位置，记录就能对上。
 *
 * 存 SharedPreferences 的 JSON 数组，最多 MAX 条，按最后观看时间倒序。
 */
final class PlayHistory {

    private static final String SP = "history";
    private static final String KEY = "recent";
    private static final int MAX = 30;

    /** 看到最后 30 秒就算看完，下次点它从头播。 */
    private static final long DONE_TAIL_MS = 30_000L;

    static class Item {
        String path = "";
        String name = "";
        long pos = 0;
        long dur = 0;
        long ts = 0;
        boolean done = false;

        /** 0~1 的观看比例，用于画进度条。 */
        float ratio() {
            if (dur <= 0) return 0f;
            float r = (float) pos / dur;
            return r < 0f ? 0f : (r > 1f ? 1f : r);
        }
    }

    private PlayHistory() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    static ArrayList<Item> load(Context c) {
        ArrayList<Item> out = new ArrayList<Item>();
        String raw = sp(c).getString(KEY, "");
        if (raw == null || raw.length() == 0) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Item it = new Item();
                it.path = o.optString("path", "");
                it.name = o.optString("name", "");
                it.pos = o.optLong("pos", 0);
                it.dur = o.optLong("dur", 0);
                it.ts = o.optLong("ts", 0);
                it.done = o.optBoolean("done", false);
                if (it.path.length() > 0) out.add(it);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void persist(Context c, ArrayList<Item> list) {
        JSONArray arr = new JSONArray();
        int n = 0;
        for (Item it : list) {
            if (n++ >= MAX) break;
            try {
                JSONObject o = new JSONObject();
                o.put("path", it.path);
                o.put("name", it.name);
                o.put("pos", it.pos);
                o.put("dur", it.dur);
                o.put("ts", it.ts);
                o.put("done", it.done);
                arr.put(o);
            } catch (Throwable ignored) {
            }
        }
        // 同步落盘：动画管家会 killBackgroundProcesses 强杀进程，apply() 是异步的，
        // 进程被杀时这次写入可能还没刷到磁盘，最后一次播放进度就丢了。
        sp(c).edit().putString(KEY, arr.toString()).commit();
    }

    static Item find(Context c, String path) {
        if (path == null || path.length() == 0) return null;
        for (Item it : load(c)) {
            if (path.equals(it.path)) return it;
        }
        return null;
    }

    /**
     * 刚开始播放就调用：不管看了几秒，立刻把它记成「最近播放」第一条。
     *
     * 之前「点开看了一两秒就按返回」不记录（旧逻辑要求满 5 秒），
     * 已经看过的视频从头重看时又因为「进度没前进」被跳过，
     * 结果回到主页「最近播放」里还是更早的那一条。现在只要开始播就置顶。
     *
     * 进度本身只前进不后退：重看时如果新的位置比旧进度小，保留旧进度。
     */
    static void markOpened(Context c, String path, String name, long pos, long dur) {
        if (path == null || path.length() == 0) return;
        ArrayList<Item> list = load(c);
        Item it = null;
        for (int i = 0; i < list.size(); i++) {
            if (path.equals(list.get(i).path)) {
                it = list.remove(i);
                break;
            }
        }
        if (it == null) {
            it = new Item();
            it.path = path;
        }
        if (name != null && name.length() > 0) it.name = name;
        if (dur > 0) it.dur = dur;
        boolean tail = dur > 0 && pos >= dur - DONE_TAIL_MS;
        if (tail) {
            it.pos = 0;
            it.done = true;
        } else if (it.done) {
            // 之前看完过，这次重新打开：按新位置重新记（从头播就是 0）
            it.pos = Math.max(0L, pos);
            it.done = false;
        } else if (pos > it.pos) {
            it.pos = pos;
        }
        it.ts = System.currentTimeMillis();
        list.add(0, it);
        persist(c, list);
    }

    /**
     * 记录一次进度。位置默认不会倒退：暂停时又存一次旧的 pos 不会把进度改回去。
     * 播到结尾附近按「看完」处理，pos 归零，下次从头播。
     */
    static void record(Context c, String path, String name, long pos, long dur) {
        record(c, path, name, pos, dur, false);
    }

    /**
     * forcePos=true：用户手动把进度条往回拖了，按当前位置覆盖记录（允许进度回退）。
     * 用来区分「续播自动往回倒 20 秒 / 暂停重复保存」这类不该回退的情况。
     */
    static void record(Context c, String path, String name, long pos, long dur, boolean forcePos) {
        if (path == null || path.length() == 0) return;
        ArrayList<Item> list = load(c);
        Item it = null;
        for (int i = 0; i < list.size(); i++) {
            if (path.equals(list.get(i).path)) {
                it = list.remove(i);
                break;
            }
        }
        boolean tail = dur > 0 && pos >= dur - DONE_TAIL_MS;
        if (it == null) {
            it = new Item();
            it.path = path;
        }
        // 进度没前进、状态也没变（暂停/缓冲/续播回退区间都会命中）→ 不写盘。
        // 但用户手动拖回去（forcePos）必须写，不能跳过。
        // 注意 tail（看到结尾）和 done→未看完 的状态变化也必须照常落盘。
        if (!tail && !it.done && !forcePos && pos <= it.pos) return;

        if (name != null && name.length() > 0) it.name = name;
        if (dur > 0) it.dur = dur;
        if (tail) {
            it.pos = 0;
            it.done = true;
        } else if (forcePos || pos > it.pos || it.done) {
            // 只在往前推进时更新，避免暂停后补存的旧值把进度拉回去；
            // forcePos 例外：用户主动拖回去了，按新位置记
            it.pos = Math.max(0L, pos);
            it.done = false;
        }
        it.ts = System.currentTimeMillis();
        list.add(0, it);   // 最近的排最前
        persist(c, list);
    }

    /** 播完了：标记为已看完，位置清零。 */
    static void markDone(Context c, String path, String name) {
        if (path == null || path.length() == 0) return;
        ArrayList<Item> list = load(c);
        Item it = null;
        for (int i = 0; i < list.size(); i++) {
            if (path.equals(list.get(i).path)) {
                it = list.remove(i);
                break;
            }
        }
        if (it == null) {
            it = new Item();
            it.path = path;
        }
        if (name != null && name.length() > 0) it.name = name;
        it.pos = 0;
        it.done = true;
        it.ts = System.currentTimeMillis();
        list.add(0, it);
        persist(c, list);
    }

    static void remove(Context c, String path) {
        ArrayList<Item> list = load(c);
        for (int i = 0; i < list.size(); i++) {
            if (path != null && path.equals(list.get(i).path)) {
                list.remove(i);
                break;
            }
        }
        persist(c, list);
    }

    static void clear(Context c) {
        sp(c).edit().remove(KEY).apply();
    }

    /** 12:34 / 1:02:03 这类时长。 */
    static String fmt(long ms) {
        if (ms < 0) ms = 0;
        long s = ms / 1000;
        long h = s / 3600;
        long m = (s % 3600) / 60;
        long sec = s % 60;
        if (h > 0) {
            return String.format("%d:%02d:%02d", h, m, sec);
        }
        return String.format("%d:%02d", m, sec);
    }
}
