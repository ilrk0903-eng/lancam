package com.zflip.lancam;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Point;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 三星 Z Flip3 外屏（封面屏）专用界面。
 * 外屏带 FLAG_PRESENTATION，需用 Presentation 把内容投到该 Display。
 * 竖屏约 260x512（density=160，1dp≈1px），界面紧凑：状态条 + 16:9 实时预览 + 信息 + 5 个控制按钮。
 */
public class CoverPresentation extends Presentation {
    private static final String TAG = "CoverPresentation";

    public interface Callback {
        void onSurfaceReady(Surface surface);
        void onSurfaceDestroyed();
        void onToggleStream();
        void onToggleFlash();
        void onToggleRecord();
        void onTogglePause();
        void onToggleScreen();
    }

    private final Callback cb;
    private TextureView preview;
    private TextView status;
    private Button streamBtn;
    private Button recordBtn;
    private Button pauseBtn;
    private Button flashBtn;
    private Button screenBtn;
    private View headerDot;

    public CoverPresentation(Context outer, Display display, Callback cb) {
        super(outer, display);
        this.cb = cb;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Point size = new Point();
        getDisplay().getRealSize(size);
        int sw = size.x, sh = size.y;
        Log.i(TAG, "cover display " + sw + "x" + sh);
        // 外屏可能是 512x260（横）或 260x512（竖）；按短边算预览高度，保证不变形
        int shortEdge = Math.min(sw, sh);
        int previewH = Math.round(shortEdge * 9f / 16f);

        LinearLayout root = new LinearLayout(getContext());
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF05080D);

        // 顶部状态条
        LinearLayout header = new LinearLayout(getContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), dp(4), dp(8), dp(2));
        TextView brand = new TextView(getContext());
        brand.setText("LanCam");
        brand.setTextColor(0xFFDCE8F6);
        brand.setTextSize(11);
        headerDot = new View(getContext());
        headerDot.setBackground(rounded(0xFF5B6675, 0, 999));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dotLp.setMargins(dp(8), 0, 0, 0);
        header.addView(brand, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(headerDot, dotLp);
        root.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 16:9 实时预览
        FrameLayout previewFrame = new FrameLayout(getContext());
        previewFrame.setBackground(rounded(0xFF0C1420, 0x24FFFFFF, dp(10)));
        preview = new TextureView(getContext());
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                Log.i(TAG, "cover surface available " + w + "x" + h);
                if (cb != null) cb.onSurfaceReady(new Surface(st));
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                Log.i(TAG, "cover surface destroyed");
                if (cb != null) cb.onSurfaceDestroyed();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
        previewFrame.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams pfLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, previewH);
        pfLp.setMargins(dp(6), 0, dp(6), 0);
        root.addView(previewFrame, pfLp);

        // 状态信息
        status = new TextView(getContext());
        status.setText("正在启动…");
        status.setTextColor(0xFFA8B8CC);
        status.setTextSize(10);
        status.setGravity(Gravity.CENTER);
        status.setMaxLines(2);
        status.setPadding(dp(8), dp(2), dp(8), dp(2));
        root.addView(status, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 底部控制按钮：推流 / 录像 / 暂停 / 闪光 / 锁屏·点亮 一行均分
        LinearLayout bar = new LinearLayout(getContext());
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(2), dp(6), dp(4));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        btnLp.setMargins(dp(2), 0, dp(2), 0);

        streamBtn = mkBtn("\u25B6 推流", btnLp, () -> { if (cb != null) cb.onToggleStream(); });
        recordBtn = mkBtn("\u25CF 录像", btnLp, () -> { if (cb != null) cb.onToggleRecord(); });
        pauseBtn  = mkBtn("\u23F8 暂停", btnLp, () -> { if (cb != null) cb.onTogglePause(); });
        flashBtn  = mkBtn("\uD83D\uDD26 闪光", btnLp, () -> { if (cb != null) cb.onToggleFlash(); });
        screenBtn = mkBtn("\uD83D\uDD12 锁屏", btnLp, () -> { if (cb != null) cb.onToggleScreen(); });
        bar.addView(streamBtn);
        bar.addView(recordBtn);
        bar.addView(pauseBtn);
        bar.addView(flashBtn);
        bar.addView(screenBtn);
        root.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    private Button mkBtn(String text, LinearLayout.LayoutParams lp, Runnable onClick) {
        Button b = new Button(getContext());
        b.setText(text);
        b.setTextSize(9.5f);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setPadding(0, 0, 0, 0);
        b.setTextColor(0xFFFFFFFF);
        b.setBackground(rounded(0xFF1B2533, 0x2EFFFFFF, dp(9)));
        b.setOnClickListener(v -> onClick.run());
        b.setLayoutParams(lp);
        return b;
    }

    /**
     * 状态同步。
     * @param recState  0=未录像 1=录像中 2=已暂停
     * @param screenOn  true=屏幕点亮（显示“锁屏”），false=已熄灭（显示“点亮”）
     */
    public void updateState(boolean streaming, boolean torchOn, boolean hasFlash,
                            int recState, boolean screenOn, String info) {
        if (status == null) return;
        status.setText(info);
        headerDot.setBackground(rounded(streaming ? 0xFF2BE08A : 0xFF5B6675, 0, 999));

        streamBtn.setText(streaming ? "\u23F9 停止" : "\u25B6 推流");
        streamBtn.setBackground(rounded(streaming ? 0xFFE14B5E : 0xFF1FA98A, 0, dp(9)));

        boolean recording = recState > 0;
        recordBtn.setText(recording ? "\u25A0 停止" : "\u25CF 录像");
        recordBtn.setBackground(rounded(recording ? 0xFFE14B5E : 0xFF2A6FB5, 0, dp(9)));

        pauseBtn.setText(recState == 2 ? "\u25B6 继续" : "\u23F8 暂停");
        pauseBtn.setEnabled(recording);
        pauseBtn.setTextColor(recording ? 0xFFFFFFFF : 0xFF7C8796);
        pauseBtn.setBackground(rounded(recording ? 0xFF3A4657 : 0xFF1B2230,
                recording ? 0x24FFFFFF : 0, dp(9)));

        flashBtn.setTextColor(hasFlash ? (torchOn ? 0xFF2A1B02 : 0xFFFFFFFF) : 0xFF8A94A3);
        flashBtn.setBackground(rounded(
                !hasFlash ? 0xFF2A303B : (torchOn ? 0xFFFFB84D : 0xFF1B2533), 0, dp(9)));
        flashBtn.setEnabled(hasFlash);

        screenBtn.setText(screenOn ? "\uD83D\uDD12 锁屏" : "\u2600 点亮");
        screenBtn.setBackground(rounded(screenOn ? 0xFF3A4657 : 0xFF6B5A12,
                0x24FFFFFF, dp(9)));
    }

    public Surface getSurface() {
        return preview != null && preview.getSurfaceTexture() != null
                ? new Surface(preview.getSurfaceTexture()) : null;
    }

    private GradientDrawable rounded(int fill, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(radius);
        d.setColor(fill);
        if (stroke != 0) d.setStroke(1, stroke);
        return d;
    }

    private int dp(int v) {
        float d = getContext().getResources().getDisplayMetrics().density;
        return Math.max(1, Math.round(v * d));
    }
}
