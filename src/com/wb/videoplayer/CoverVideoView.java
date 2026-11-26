package com.wb.videoplayer;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.VideoView;

/**
 * 支持两种显示方式的 VideoView：
 *   MODE_FIT   —— 完整显示整幅画面，比例不符时留黑边（不会切掉字幕）
 *   MODE_COVER —— 铺满屏幕，超出的部分被父布局裁掉（无黑边，但会切边）
 *
 * 默认 FIT：字幕、台标通常在画面最下/最上沿，铺满一旦切边就看不全。
 */
public class CoverVideoView extends VideoView {
    public static final int MODE_FIT = 0;
    public static final int MODE_COVER = 1;

    /** 铺满时被裁掉的比例超过这个值，就默认改成完整显示。 */
    private static final float CROP_TOLERANCE = 0.03f;

    private int videoW = 0;
    private int videoH = 0;
    private int mode = MODE_FIT;

    public CoverVideoView(Context context) {
        super(context);
    }

    public CoverVideoView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    /** 在 onPrepared 里用真实视频宽高调用。 */
    public void setVideoSize(int w, int h) {
        if (w != videoW || h != videoH) {
            videoW = w;
            videoH = h;
            requestLayout();
        }
    }

    public void setScaleMode(int m) {
        if (m != mode) {
            mode = m;
            requestLayout();
        }
    }

    public int getScaleMode() {
        return mode;
    }

    /**
     * 自动选显示方式：视频和屏幕比例差得不多（裁掉不到 3%）就铺满，
     * 差得多就完整显示，避免把上下或左右的内容切掉。
     */
    public static int autoMode(int vw, int vh, int sw, int sh) {
        if (vw <= 0 || vh <= 0 || sw <= 0 || sh <= 0) {
            return MODE_FIT;
        }
        float vr = (float) vw / vh;
        float sr = (float) sw / sh;
        float big = Math.max(vr, sr);
        float small = Math.min(vr, sr);
        float cropped = 1f - small / big;      // 铺满时会被裁掉的比例
        return cropped <= CROP_TOLERANCE ? MODE_COVER : MODE_FIT;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (videoW <= 0 || videoH <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            return;
        }
        int sw = MeasureSpec.getSize(widthMeasureSpec);
        int sh = MeasureSpec.getSize(heightMeasureSpec);
        if (sw == 0 || sh == 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            return;
        }
        float screenRatio = (float) sw / sh;
        float videoRatio = (float) videoW / videoH;
        int w, h;
        if (mode == MODE_COVER) {
            // 铺满：按较长的那一边放大，超出的部分交给父布局裁掉
            if (videoRatio > screenRatio) {
                h = sh;                        // 视频更宽：高度铺满，左右超出
                w = Math.round(sh * videoRatio);
            } else {
                w = sw;                        // 视频更高：宽度铺满，上下超出
                h = Math.round(sw / videoRatio);
            }
        } else {
            // 完整显示：整幅画面都塞进来，剩下的地方留黑边
            if (videoRatio > screenRatio) {
                w = sw;                        // 视频更宽：宽度顶满，上下留边
                h = Math.round(sw / videoRatio);
            } else {
                h = sh;                        // 视频更高：高度顶满，左右留边
                w = Math.round(sh * videoRatio);
            }
        }
        setMeasuredDimension(w, h);
    }
}
