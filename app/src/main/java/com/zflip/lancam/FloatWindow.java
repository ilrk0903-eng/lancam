package com.zflip.lancam;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 悬浮预览窗：以 TYPE_APPLICATION_OVERLAY 覆盖在主界面之上，TextureView 实时显示相机画面。
 * - 顶部标题栏拖动位置，右下角手柄等比缩放（16:9），点击 × 关闭。
 * - Surface 就绪/销毁通过回调交给 FrameGate 挂载/卸载，退到桌面也能看到实时画面。
 */
public class FloatWindow {
    public interface Callback {
        void onSurfaceReady(Surface surface);
        void onSurfaceDestroyed();
        void onClose();
    }

    private static final float ASPECT = 9f / 16f;

    private final Context ctx;
    private final WindowManager wm;
    private final Callback callback;
    private final WindowManager.LayoutParams params;
    private final FrameLayout rootView;
    private final TextureView textureView;
    private final float density;

    private Surface surface;
    private boolean showing = false;
    private boolean receiverRegistered = false;
    private final BroadcastReceiver configReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            // 方向/配置变化：把窗口重新夹回当前屏幕内，避免横竖屏切换后跑到屏幕外
            if (!showing) return;
            int[] b = screenBounds();
            int edge = Math.min(b[0], b[1]);
            params.width = clamp(params.width, dp(140), (int) (edge * 0.92f));
            params.height = Math.round(params.width * ASPECT);
            if (params.height > edge) {
                params.height = edge;
                params.width = Math.round(params.height * 16f / 9f);
            }
            params.x = clamp(params.x, 0, Math.max(0, edge - params.width));
            params.y = clamp(params.y, 0, Math.max(0, edge - params.height));
            update();
        }
    };

    public static boolean hasPermission(Context c) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(c);
    }

    public static void requestPermission(Activity activity, int requestCode) {
        Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + activity.getPackageName()));
        activity.startActivityForResult(intent, requestCode);
    }

    public FloatWindow(Context context, Callback callback) {
        this.ctx = context;
        this.callback = callback;
        this.wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        density = dm.density;

        // 用当前方向的真实窗口尺寸（Activity 有 configChanges，resources 不会随旋转更新）
        int[] bounds = screenBounds();
        int screenW = bounds[0], screenH = bounds[1];
        int shortSide = Math.min(screenW, screenH);
        int minW = dp(140);
        int maxW = (int) (shortSide * 0.92f);

        // 默认宽度取短边的 ~42%，保证横竖屏都能舒适放下
        int w = clamp(Math.round(shortSide * 0.42f), minW, maxW);
        int h = Math.round(w * ASPECT);

        rootView = new FrameLayout(ctx);
        rootView.setBackground(rounded(0xF20C121C, 0x33FFFFFF, dp(16)));
        textureView = new TextureView(ctx);
        textureView.setAlpha(0.98f);
        rootView.addView(textureView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
                surface = new Surface(st);
                if (callback != null) callback.onSurfaceReady(surface);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                if (callback != null) callback.onSurfaceDestroyed();
                if (surface != null) {
                    surface.release();
                    surface = null;
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });

        // 顶部拖动栏 + 关闭按钮
        LinearLayout titleBar = new LinearLayout(ctx);
        titleBar.setOrientation(LinearLayout.HORIZONTAL);
        titleBar.setGravity(Gravity.CENTER_VERTICAL);
        titleBar.setBackground(topRounded(0xE6111927, 0x26FFFFFF, dp(14)));
        titleBar.setPadding(dp(8), dp(4), dp(6), dp(4));
        TextView label = new TextView(ctx);
        label.setText("  \u22EE   LanCam  ·  实时预览");
        label.setTextColor(0xFFDCE8F6);
        label.setTextSize(11);
        titleBar.addView(label, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        TextView close = new TextView(ctx);
        close.setText("\u00D7");
        close.setTextColor(0xFFFFFFFF);
        close.setTextSize(17);
        close.setGravity(Gravity.CENTER);
        close.setBackground(rounded(0xFFE14B5E, 0, dp(10)));
        close.setOnClickListener(v -> close());
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(dp(30), dp(30));
        closeLp.setMargins(0, dp(2), 0, dp(2));
        titleBar.addView(close, closeLp);
        rootView.addView(titleBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(40), Gravity.TOP));

        // 右下角缩放手柄
        TextView handle = new TextView(ctx);
        handle.setText("\u25F8"); // ◢
        handle.setTextColor(0xBFFFFFFF);
        handle.setTextSize(16);
        handle.setGravity(Gravity.CENTER);
        handle.setBackground(rounded(0x99101924, 0x2EFFFFFF, dp(10)));
        FrameLayout.LayoutParams handleLp = new FrameLayout.LayoutParams(dp(32), dp(32),
                Gravity.BOTTOM | Gravity.RIGHT);
        handleLp.setMargins(0, 0, dp(6), dp(6));
        rootView.addView(handle, handleLp);

        // 拖动位置：限制整个窗口留在屏幕内（手柄始终可见）
        titleBar.setOnTouchListener(new View.OnTouchListener() {
            float dx, dy;
            int sx, sy;
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                // 用短边作为边界基准，横竖屏切换都不会跑出可视区
                int[] b = screenBounds();
                int edge = Math.min(b[0], b[1]);
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        dx = e.getRawX(); dy = e.getRawY();
                        sx = params.x; sy = params.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        params.x = clamp(sx + (int) (e.getRawX() - dx),
                                0, Math.max(0, edge - params.width));
                        params.y = clamp(sy + (int) (e.getRawY() - dy),
                                0, Math.max(0, edge - params.height));
                        update();
                        return true;
                }
                return false;
            }
        });

        // 等比缩放（始终 16:9），限制缩放后窗口不超出屏幕剩余空间
        handle.setOnTouchListener(new View.OnTouchListener() {
            float sx;
            int sw;
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                int[] b = screenBounds();
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        sx = e.getRawX(); sw = params.width;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int edge = Math.min(b[0], b[1]);
                        int upperByW = Math.max(0, edge - params.x);
                        int upperByH = (int) ((edge - params.y) * 16f / 9f);
                        int upper = Math.max(dp(140),
                                Math.min((int) (edge * 0.92f), Math.min(upperByW, upperByH)));
                        int nw = clamp(sw + (int) (e.getRawX() - sx), dp(140), upper);
                        params.width = nw;
                        params.height = Math.round(nw * ASPECT);
                        update();
                        return true;
                }
                return false;
            }
        });

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        params = new WindowManager.LayoutParams(w, h, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        // 以屏幕短边为定位基准：应用横屏、桌面竖屏切换时坐标都落在可视范围内
        params.x = Math.max(0, shortSide - w - dp(16));
        params.y = dp(72);
        params.x = clamp(params.x, 0, Math.max(0, shortSide - w));
    }

    /** 当前方向的真实窗口尺寸（宽, 高）。 */
    private int[] screenBounds() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Rect b = wm.getCurrentWindowMetrics().getBounds();
            return new int[]{b.width(), b.height()};
        }
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        return new int[]{dm.widthPixels, dm.heightPixels};
    }

    private int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** 圆角矩形背景（带细描边）。 */
    private GradientDrawable rounded(int fill, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(radius);
        d.setColor(fill);
        if (stroke != 0) d.setStroke(1, stroke);
        return d;
    }

    /** 仅上方两角圆角，用于悬浮窗标题栏。 */
    private GradientDrawable topRounded(int fill, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadii(new float[]{radius, radius, radius, radius, 0, 0, 0, 0});
        d.setColor(fill);
        if (stroke != 0) d.setStroke(1, stroke);
        return d;
    }

    private int dp(int v) {
        return (int) (v * density + 0.5f);
    }

    private void update() {
        if (showing) {
            try { wm.updateViewLayout(rootView, params); } catch (Exception ignored) {}
        }
    }

    public void show() {
        if (showing) return;
        try {
            wm.addView(rootView, params);
            showing = true;
            if (!receiverRegistered) {
                ctx.registerReceiver(configReceiver,
                        new IntentFilter(Intent.ACTION_CONFIGURATION_CHANGED));
                receiverRegistered = true;
            }
        } catch (Exception e) {
            showing = false;
        }
    }

    public void close() {
        hide();
        if (callback != null) callback.onClose();
    }

    public void hide() {
        if (!showing) return;
        try { wm.removeViewImmediate(rootView); } catch (Exception ignored) {}
        if (receiverRegistered) {
            try { ctx.unregisterReceiver(configReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        showing = false;
    }

    public boolean isShowing() {
        return showing;
    }

    /** 当前 Surface（档位切换重建 gate 后重新挂载用）。 */
    public Surface getSurface() {
        return surface;
    }
}
