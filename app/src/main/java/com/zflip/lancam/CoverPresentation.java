package com.zflip.lancam;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Point;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
 * - 实时画面占满整块外屏（FrameGate 以 FIT 方式渲染，完整不裁剪）。
 * - 控制栏叠加在画面上：轻触显示，5 秒无操作自动隐藏。
 * - 方向传感器：随重力旋转界面（0/90/180/270），横竖持握都正立。
 */
public class CoverPresentation extends Presentation implements SensorEventListener {
    private static final String TAG = "CoverPresentation";
    private static final long AUTO_HIDE_MS = 5000L;

    public interface Callback {
        void onSurfaceReady(Surface surface);
        void onSurfaceDestroyed();
        void onCoverRotation(int degrees);
        void onToggleStream();
        void onToggleFlash();
        void onToggleRecord();
        void onTogglePause();
        void onToggleScreen();
    }

    private final Callback cb;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private FrameLayout root;
    private FrameLayout stage;          // 随重力旋转的内容容器
    private TextureView preview;        // 占满 stage 的实时画面
    private LinearLayout overlay;       // 叠加控制栏（顶部状态 + 底部按钮）
    private LinearLayout header;
    private View headerDot;
    private TextView status;
    private Button streamBtn, recordBtn, pauseBtn, flashBtn, screenBtn;

    private SensorManager sensorManager;
    private int baseW, baseH;           // 外屏物理基准尺寸（长,宽）
    private int rotation = -1;
    private int lastOrientation = -1;

    private final Runnable hideControls = () -> setControlsVisible(false);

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
        baseW = Math.max(sw, sh);   // 512
        baseH = Math.min(sw, sh);   // 260
        Log.i(TAG, "cover display " + sw + "x" + sh + " base " + baseW + "x" + baseH);

        // 根容器铺满外屏，轻触空白处显示控制栏（按钮自身的点击会单独处理）
        root = new FrameLayout(getContext());
        root.setBackgroundColor(0xFF05080D);
        root.setClickable(true);
        root.setOnClickListener(v -> showControls());

        // stage 承载画面 + 叠加层，按重力旋转，居中适配外屏
        stage = new FrameLayout(getContext());

        // 实时画面占满 stage
        preview = new TextureView(getContext());
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                Log.i(TAG, "cover surface available " + w + "x" + h);
                if (cb != null) cb.onSurfaceReady(new Surface(st));
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                Log.i(TAG, "cover surface resized " + w + "x" + h);
                if (cb != null) cb.onSurfaceReady(new Surface(st));
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                Log.i(TAG, "cover surface destroyed");
                if (cb != null) cb.onSurfaceDestroyed();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
        stage.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 叠加层：顶部状态 + 底部按钮
        overlay = new LinearLayout(getContext());
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> showControls());

        header = new LinearLayout(getContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(10), dp(6), dp(10), dp(2));
        TextView brand = new TextView(getContext());
        brand.setText("LanCam");
        brand.setTextColor(0xFFDCE8F6);
        brand.setTextSize(12);
        brand.setShadowLayer(dp(3), 0, 0, 0xFF000000);
        headerDot = new View(getContext());
        headerDot.setBackground(rounded(0xFF5B6675, 0, 999));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.setMargins(dp(8), 0, 0, 0);
        header.addView(brand, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(headerDot, dotLp);

        status = new TextView(getContext());
        status.setText("正在启动…");
        status.setTextColor(0xFFE4ECF6);
        status.setTextSize(10);
        status.setGravity(Gravity.CENTER);
        status.setMaxLines(2);
        status.setShadowLayer(dp(3), 0, 0, 0xFF000000);
        status.setPadding(dp(8), dp(2), dp(8), dp(2));

        LinearLayout bar = new LinearLayout(getContext());
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(4), dp(8), dp(8));
        bar.setBackground(rounded(0x9903060C, 0x28FFFFFF, dp(12)));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        btnLp.setMargins(dp(2), 0, dp(2), 0);

        streamBtn  = mkBtn("\u25B6 推流", () -> { if (cb != null) cb.onToggleStream(); });
        recordBtn  = mkBtn("\u25CF 录像", () -> { if (cb != null) cb.onToggleRecord(); });
        pauseBtn   = mkBtn("\u23F8 暂停", () -> { if (cb != null) cb.onTogglePause(); });
        flashBtn   = mkBtn("\uD83D\uDD26 闪光", () -> { if (cb != null) cb.onToggleFlash(); });
        screenBtn  = mkBtn("\uD83D\uDD12 锁屏", () -> { if (cb != null) cb.onToggleScreen(); });
        bar.addView(streamBtn, btnLp);
        bar.addView(recordBtn, btnLp);
        bar.addView(pauseBtn, btnLp);
        bar.addView(flashBtn, btnLp);
        bar.addView(screenBtn, btnLp);

        overlay.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        overlay.addView(spacer(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        overlay.addView(status, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        overlay.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        stage.addView(overlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(stage, new FrameLayout.LayoutParams(
                baseW, baseH, Gravity.CENTER));

        setContentView(root);
        applyRotation(0);           // 默认横屏布局，传感器就绪后自动纠正
        showControls();             // 首次显示控制栏，5 秒后隐藏
    }

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        try {
            sensorManager = (SensorManager) getContext().getSystemService(Context.SENSOR_SERVICE);
            Sensor accel = sensorManager != null
                    ? sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) : null;
            if (sensorManager != null && accel != null) {
                sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_UI);
            }
        } catch (Exception e) {
            Log.w(TAG, "register sensor", e);
        }
    }

    @Override
    public void onDetachedFromWindow() {
        if (sensorManager != null) {
            try { sensorManager.unregisterListener(this); } catch (Exception ignored) { }
        }
        ui.removeCallbacks(hideControls);
        super.onDetachedFromWindow();
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_ACCELEROMETER) return;
        float ax = event.values[0], ay = event.values[1];
        float angle = (float) Math.toDegrees(Math.atan2(ay, ax)); // -180..180
        int ori = ((Math.round(angle / 90f) * 90) + 360) % 360;   // 0/90/180/270
        if (ori == lastOrientation) return;
        lastOrientation = ori;
        int rot = (90 - ori + 360) % 360;
        // 调试覆盖：adb shell setprop debug.lancam.rot 90
        String dbg = System.getProperty("debug.lancam.rot");
        if (dbg != null && !dbg.isEmpty()) {
            try { rot = ((Integer.parseInt(dbg) % 360) + 360) % 360; } catch (Exception ignored) { }
        }
        applyRotation(rot);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    /** 旋转 stage 并交换其尺寸，使旋转后仍铺满外屏物理区域。 */
    private void applyRotation(int rot) {
        if (rot == rotation) return;
        rotation = rot;
        boolean portrait = (rot == 90 || rot == 270);
        int cw = portrait ? baseH : baseW;   // 交换宽高
        int ch = portrait ? baseW : baseH;
        stage.setLayoutParams(new FrameLayout.LayoutParams(cw, ch, Gravity.CENTER));
        stage.setRotation(rot);
        if (cb != null) cb.onCoverRotation(rot);
        Log.i(TAG, "cover rotation=" + rot + " stage " + cw + "x" + ch);
    }

    private void showControls() {
        setControlsVisible(true);
        ui.removeCallbacks(hideControls);
        ui.postDelayed(hideControls, AUTO_HIDE_MS);
    }

    private void setControlsVisible(boolean visible) {
        if (overlay == null) return;
        overlay.setAlpha(visible ? 1f : 0f);
        overlay.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
    }

    private Button mkBtn(String text, Runnable onClick) {
        Button b = new Button(getContext());
        b.setText(text);
        b.setTextSize(9.5f);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setPadding(0, 0, 0, 0);
        b.setTextColor(0xFFFFFFFF);
        b.setBackground(rounded(0xFF1B2533, 0x2EFFFFFF, dp(9)));
        b.setOnClickListener(v -> {
            onClick.run();
            showControls(); // 操作按钮时重置隐藏计时
        });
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

    private View spacer() {
        return new View(getContext());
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
