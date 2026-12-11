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
 * 竖屏约 260x512（density=160，1dp≈1px），界面紧凑：状态条 + 16:9 实时预览 + 信息 + 推流/闪光按钮。
 */
public class CoverPresentation extends Presentation {
    private static final String TAG = "CoverPresentation";

    public interface Callback {
        void onSurfaceReady(Surface surface);
        void onSurfaceDestroyed();
        void onToggleStream();
        void onToggleFlash();
    }

    private final Callback cb;
    private TextureView preview;
    private TextView status;
    private Button streamBtn;
    private Button flashBtn;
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
        // 外屏可能是 512x260（横）或 260x512（竖）；按短边算预览高度，保证 16:9 不变形
        int shortEdge = Math.min(sw, sh);
        int previewH = Math.round(shortEdge * 9f / 16f);

        LinearLayout root = new LinearLayout(getContext());
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF05080D);

        // 顶部状态条
        LinearLayout header = new LinearLayout(getContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), dp(6), dp(8), dp(4));
        TextView brand = new TextView(getContext());
        brand.setText("LanCam");
        brand.setTextColor(0xFFDCE8F6);
        brand.setTextSize(12);
        headerDot = new View(getContext());
        headerDot.setBackground(rounded(0xFF5B6675, 0, 999));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.setMargins(dp(8), 0, 0, 0);
        header.addView(brand, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(headerDot, dotLp);
        root.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 上留白
        root.addView(spacer(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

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
        pfLp.setMargins(dp(8), 0, dp(8), 0);
        root.addView(previewFrame, pfLp);

        // 状态信息
        status = new TextView(getContext());
        status.setText("正在启动…");
        status.setTextColor(0xFFA8B8CC);
        status.setTextSize(11);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(8), dp(8), dp(8), dp(2));
        root.addView(status, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 下留白
        root.addView(spacer(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底部控制按钮
        LinearLayout bar = new LinearLayout(getContext());
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(dp(8), dp(4), dp(8), dp(8));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(dp(72), dp(44));
        btnLp.setMargins(dp(8), 0, dp(8), 0);

        streamBtn = new Button(getContext());
        streamBtn.setText("\u25B6 推流");
        streamBtn.setTextSize(12);
        streamBtn.setAllCaps(false);
        streamBtn.setOnClickListener(v -> { if (cb != null) cb.onToggleStream(); });
        bar.addView(streamBtn, btnLp);

        flashBtn = new Button(getContext());
        flashBtn.setText("\uD83D\uDD26 闪光");
        flashBtn.setTextSize(12);
        flashBtn.setAllCaps(false);
        flashBtn.setOnClickListener(v -> { if (cb != null) cb.onToggleFlash(); });
        bar.addView(flashBtn, btnLp);
        root.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    private View spacer() {
        return new View(getContext());
    }

    /** 状态同步：推流中绿灯、闪光灯高亮、信息文本。 */
    public void updateState(boolean streaming, boolean torchOn, boolean hasFlash, String info) {
        if (status == null) return;
        status.setText(info);
        headerDot.setBackground(rounded(streaming ? 0xFF2BE08A : 0xFF5B6675, 0, 999));
        streamBtn.setText(streaming ? "\u23F9 停止" : "\u25B6 推流");
        streamBtn.setTextColor(0xFFFFFFFF);
        streamBtn.setBackground(rounded(streaming ? 0xFFE14B5E : 0xFF1FA98A, 0, dp(12)));
        flashBtn.setTextColor(hasFlash ? (torchOn ? 0xFF2A1B02 : 0xFFFFFFFF) : 0xFF8A94A3);
        flashBtn.setBackground(rounded(
                !hasFlash ? 0xFF2A303B : (torchOn ? 0xFFFFB84D : 0xFF1B2533), 0, dp(12)));
        flashBtn.setEnabled(hasFlash);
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
