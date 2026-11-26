package com.wb.videoplayer;

/**
 * 播放列表在进程内共享，不走 Intent。
 *
 * 视频库现在有三千多个文件，把 urls/names 两个 String[] 塞进 Intent，
 * Parcel 会到 2MB 以上，超过 Binder 单次 1MB 的上限，
 * startActivity 就会抛 RuntimeException: Failure from system（点视频没反应）。
 * 两个 Activity 在同一个进程里，静态持有就够了。
 *
 * paths 是服务器上的相对路径，用来记「最近播放」进度：换 IP/端口也能对上。
 */
final class Playlist {

    private static String[] sUrls;
    private static String[] sNames;
    private static String[] sPaths;

    private Playlist() {
    }

    static void set(String[] urls, String[] names, String[] paths) {
        sUrls = urls;
        sNames = names;
        sPaths = paths;
    }

    static String[] urls() {
        return sUrls;
    }

    static String[] names() {
        return sNames;
    }

    static String[] paths() {
        return sPaths;
    }

    static void clear() {
        sUrls = null;
        sNames = null;
        sPaths = null;
    }
}
