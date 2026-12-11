package com.zflip.lancam;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.app.Presentation;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 局域网摄像头：Camera2 采集 -> MediaCodec H.264 硬编码 -> 内置 RTSP 服务器。
 * 同一 WiFi 下用 VLC 打开 rtsp://<手机IP>:8554/cam 实时查看。
 * 档位：720P / 1080P / 4K（30 帧），以及 1080P@60fps / 1080P@120fps（高速会话）。
 */
public class MainActivity extends Activity {
    private static final String TAG = "LanCam";
    private static final int REQ_CAMERA = 100;
    private static final int REQ_NOTIF = 101;
    private static final int REQ_OVERLAY = 102;
    private static final int RTSP_PORT = 8554;

    // 档位定义
    private static final String[] MODE_LABEL = {"720P", "1080P", "4K", "1080P 60帧", "1080P 120帧"};
    private static final int[] MODE_W = {1280, 1920, 3840, 1920, 1920};
    private static final int[] MODE_H = {720, 1080, 2160, 1080, 1080};
    private static final int[] MODE_FPS = {30, 30, 30, 60, 120};
    private static final boolean[] MODE_HIGHSPEED = {false, false, false, true, true};

    private int modeIndex = 1; // 默认 1080P@30

    private TextureView preview;
    private SurfaceTexture previewTexture;
    private TextView status;
    private Button toggleBtn;
    private Button flashBtn;
    private Button floatBtn;
    private FloatWindow floatWindow;
    private LinearLayout infoPanel;
    private CoverPresentation cover;             // Z Flip3 外屏界面
    private DisplayManager displayManager;
    private Display coverDisplay;
    private volatile int coverRotation = 0;     // 外屏当前画面旋转角度
    private final Button[] modeBtns = new Button[MODE_LABEL.length];

    private CameraManager manager;
    private CameraDevice camera;
    private CameraCaptureSession captureSession;
    private Surface previewSurface;
    private MediaCodec encoder;
    private Surface encoderSurface;
    private FrameGate gate;
    private Range<Integer> highSpeedRange;
    private RtspServer rtsp;
    private Fmp4Muxer fmp4;
    private Thread drainThread;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    /** 外屏插拔/状态监听：折叠机外屏点亮时挂上 Presentation，熄灭/移除时释放。 */
    private final DisplayManager.DisplayListener displayListener =
            new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int displayId) { findAndShowCover(); }
                @Override public void onDisplayRemoved(int displayId) {
                    if (coverDisplay != null && coverDisplay.getDisplayId() == displayId) {
                        dismissCover();
                    }
                }
                @Override public void onDisplayChanged(int displayId) {
                    if (coverDisplay == null || displayId != coverDisplay.getDisplayId()) return;
                    Display d = displayManager.getDisplay(displayId);
                    if (d != null && d.getState() == Display.STATE_OFF) {
                        // 外屏熄灭：释放渲染目标，省电；Presentation 保留以便点亮后恢复
                        if (gate != null) gate.setCoverSurface(null);
                    } else if (d != null && d.getState() == Display.STATE_ON) {
                        if (cover != null && cover.getSurface() != null && gate != null) {
                            gate.setCoverRotation(coverRotation);
                            gate.setCoverSurface(cover.getSurface());
                        }
                        syncCoverState();
                    }
                }
            };

    private volatile boolean surfaceReady = false;
    private volatile boolean permGranted = false;
    private volatile boolean encoding = false;
    private volatile boolean streaming = false;
    private volatile boolean manualStop = false;
    private volatile boolean destroyed = false;
    private volatile boolean opening = false;
    private int restartCount = 0;

    /** 看门狗：周期性兜底重连，防止相机意外断开后停死。 */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            boolean want = !manualStop && permGranted && !opening;
            if (want) {
                if (camera == null) {
                    // 相机丢失（合盖/系统断开等）：完整重启
                    Log.w(TAG, "watchdog: camera lost, auto restart");
                    startCamera();
                } else if (!streaming) {
                    // 相机在但 RTSP 未起：只重试启动推流，不重启相机（避免打断采集与闪光灯状态）
                    Log.w(TAG, "watchdog: streaming not started, retry rtsp");
                    startStreaming();
                }
            }
            // 外屏兜底：折叠合盖后 DisplayListener 可能不触发，主动探测一次
            if (cover == null && displayManager != null) {
                findAndShowCover();
            }
            uiHandler.postDelayed(this, 3000);
        }
    };

    // ---- 网页控制台 ----
    private static final int WEB_PORT = 8080;
    private MjpegSource mjpeg;
    private WebServer web;
    private Recorder recorder;
    private MediaFormat encoderFormat;
    private volatile boolean torchOn = false;
    /** 闪光灯是否由 CameraManager.setTorchMode 独立通道控制（相机断开/未推流时）。 */
    private volatile boolean torchViaManager = false;
    private volatile boolean afAuto = true;
    private volatile float focusValue = 0f;
    private float minFocusDistance = 0f;
    private boolean hasFlash = false;
    private String currentCamId;
    private int sensorOrientation = 0;

    private DevicePolicyManager dpm;
    private ComponentName adminComponent;
    private volatile boolean pendingUnlock = false;
    private volatile boolean activityForeground = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // 锁屏/息屏时仍可访问相机：标记为「锁屏时显示」，系统才不会以「camera disabled by policy」拒绝采集
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        buildUi();
        manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        rtsp = new RtspServer(RTSP_PORT);
        dpm = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
        adminComponent = new ComponentName(this, AdminReceiver.class);

        // 视频通过 MediaStore 写入公共 Movies/LanCam（相册可见），缩略图保留在私有目录
        File thumbDir = new File(getFilesDir(), "recordings");
        RecordingStore recordingStore = new RecordingStore(getApplicationContext(), thumbDir);
        recorder = new Recorder(getApplicationContext(), recordingStore);
        web = new WebServer(WEB_PORT, getApplicationContext(), recordingStore,
                new WebServer.Controller() {
                    @Override public String statusJson() { return MainActivity.this.buildStatusJson(); }
                    @Override public boolean setFlashlight(boolean on) { return MainActivity.this.setFlashlight(on); }
                    @Override public boolean setMode(int mode) { return MainActivity.this.setMode(mode); }
                    @Override public boolean setFocus(boolean auto, float value) { return MainActivity.this.setFocus(auto, value); }
                    @Override public boolean record(String action) { return MainActivity.this.doRecord(action); }
                    @Override public boolean start() { return MainActivity.this.startStreamingFromWeb(); }
                    @Override public boolean stop() { return MainActivity.this.stopStreamingFromWeb(); }
                    @Override public boolean screen(String action) { return MainActivity.this.screenAction(action); }
                    @Override public boolean back() { return MainActivity.this.moveToBackground(); }
                });
        web.start();
        // 让应用常驻前台服务，锁屏/后台时也能把自己拉回前台（后台启动 Activity 豁免），否则相机会被禁用
        startCamService();
        uiHandler.postDelayed(watchdog, 3000);

        // Z Flip3 外屏：找到带 FLAG_PRESENTATION 的副屏并展示专用界面
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, uiHandler);
            findAndShowCover();
        }

        requestNotificationPermission();

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        } else {
            permGranted = true;
            maybeStart();
        }
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF05080D);

        TextureView tv = new TextureView(this);
        preview = tv;
        tv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                previewTexture = st;
                previewSurface = new Surface(st);
                surfaceReady = true;
                if (gate != null) gate.setPreviewSurface(previewSurface);
                maybeStart();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                surfaceReady = false;
                previewTexture = null;
                // 锁屏/后台时窗口 Surface 被销毁：只停本地预览渲染，相机与推流继续
                if (gate != null) gate.setPreviewSurface(null);
                if (previewSurface != null) {
                    previewSurface.release();
                    previewSurface = null;
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
        root.addView(tv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 左上角品牌标记，保持画面干净
        TextView brand = new TextView(this);
        brand.setText("  LanCam  ·  LAN CAMERA  ");
        brand.setTextColor(0xFFDCE8F6);
        brand.setTextSize(11);
        brand.setBackground(rounded(0x99101924, 0x26FFFFFF, dp(12)));
        brand.setPadding(dp(10), dp(6), dp(10), dp(6));
        FrameLayout.LayoutParams brandLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        brandLp.setMargins(dp(16), dp(16), 0, 0);
        root.addView(brand, brandLp);

        // 底部容器：图标工具栏 + 可下拉的信息面板（悬浮毛玻璃卡片）
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);

        // 图标工具栏
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(dp(10), dp(8), dp(10), dp(8));
        bar.setBackground(rounded(0xE6121A28, 0x2EFFFFFF, dp(20)));
        bar.setElevation(dp(12));

        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(48), dp(48));
        iconLp.setMargins(dp(7), 0, dp(7), 0);

        Button infoBtn = makeIconBtn("\u24D8"); // ⓘ 信息
        infoBtn.setOnClickListener(v -> toggleInfoPanel());
        bar.addView(infoBtn, iconLp);

        flashBtn = makeIconBtn("\uD83D\uDD26"); // 🔦 闪光灯
        flashBtn.setOnClickListener(v -> toggleFlashlight());
        bar.addView(flashBtn, iconLp);

        floatBtn = makeIconBtn("\u25A4"); // ▤ 悬浮窗
        floatBtn.setOnClickListener(v -> toggleFloatWindow());
        bar.addView(floatBtn, iconLp);

        toggleBtn = makeIconBtn("\u25B6"); // ▶ 推流开关
        toggleBtn.setOnClickListener(v -> toggleStreaming());
        bar.addView(toggleBtn, iconLp);

        // 信息面板（默认隐藏，点击 ⓘ 展开）
        infoPanel = new LinearLayout(this);
        infoPanel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(14);
        infoPanel.setPadding(pad, pad, pad, pad);
        infoPanel.setBackground(rounded(0xF2121A28, 0x2EFFFFFF, dp(18)));
        infoPanel.setElevation(dp(12));
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        infoLp.setMargins(0, 0, 0, dp(10));
        infoPanel.setLayoutParams(infoLp);
        infoPanel.setVisibility(View.GONE);

        TextView url = new TextView(this);
        url.setTextColor(0xFFE9EFF8);
        url.setTextSize(13);
        url.setText("正在启动…");
        url.setPadding(0, 0, 0, dp(10));
        status = url;
        infoPanel.addView(url);

        // 分辨率行（30 帧）
        infoPanel.addView(buildRow(new int[]{0, 1, 2}, "分辨率"));
        // 高帧率行
        infoPanel.addView(buildRow(new int[]{3, 4}, "高帧率"));

        bottom.addView(infoPanel);
        bottom.addView(bar);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        lp.setMargins(dp(14), 0, dp(14), dp(14));
        root.addView(bottom, lp);

        setContentView(root);
        updateModeButtons();
        updateToggleBtn();
        updateFlashBtn();
        updateFloatBtn();
    }

    /** 圆角矩形背景（带细描边），用于玻璃质感卡片与按钮。 */
    private GradientDrawable rounded(int fill, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(radius);
        d.setColor(fill);
        if (stroke != 0) d.setStroke(1, stroke);
        return d;
    }

    /** 图标按钮。 */
    private Button makeIconBtn(String icon) {
        Button b = new Button(this);
        b.setText(icon);
        b.setTextSize(20);
        b.setAllCaps(false);
        b.setTextColor(0xFFE9EFF8);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setBackground(rounded(0xFF1B2533, 0x2EFFFFFF, dp(14)));
        b.setElevation(dp(4));
        return b;
    }

    /** 更新推流开关图标：▶ 开始（绿）/ ⏹ 停止（红）。 */
    private void updateToggleBtn() {
        if (toggleBtn == null) return;
        toggleBtn.setText(streaming ? "\u23F9" : "\u25B6");
        toggleBtn.setBackground(rounded(streaming ? 0xFFE14B5E : 0xFF1FA98A, 0, dp(14)));
        toggleBtn.setTextColor(0xFFFFFFFF);
        toggleBtn.setElevation(dp(8));
        syncCoverState();
    }

    /** 更新闪光灯图标：开（琥珀高亮）/ 关（灰）。 */
    private void updateFlashBtn() {
        if (flashBtn == null) return;
        flashBtn.setBackground(rounded(torchOn ? 0xFFFFB84D : 0xFF1B2533,
                torchOn ? 0 : 0x2EFFFFFF, dp(14)));
        flashBtn.setTextColor(torchOn ? 0xFF2A1B02 : 0xFFE9EFF8);
        syncCoverState();
    }

    private void toggleFlashlight() {
        if (!hasFlash) {
            Toast.makeText(this, "该设备无闪光灯", Toast.LENGTH_SHORT).show();
            return;
        }
        setFlashlight(!torchOn);
    }

    /** 悬浮窗开关：需要 SYSTEM_ALERT_WINDOW 权限，授权后显示/隐藏。 */
    private void toggleFloatWindow() {
        if (floatWindow != null && floatWindow.isShowing()) {
            // 卸载预览 Surface 再关闭窗口
            if (gate != null) gate.setFloatSurface(null);
            floatWindow.hide();
            updateFloatBtn();
            return;
        }
        if (!FloatWindow.hasPermission(this)) {
            Toast.makeText(this, "请授予「显示在其他应用上层」权限", Toast.LENGTH_LONG).show();
            try {
                FloatWindow.requestPermission(this, REQ_OVERLAY);
            } catch (Exception e) {
                Log.e(TAG, "request overlay permission", e);
            }
            return;
        }
        showFloatWindow();
    }

    private void showFloatWindow() {
        if (floatWindow == null) {
            floatWindow = new FloatWindow(this, new FloatWindow.Callback() {
                @Override
                public void onSurfaceReady(Surface surface) {
                    if (gate != null) gate.setFloatSurface(surface);
                }

                @Override
                public void onSurfaceDestroyed() {
                    if (gate != null) gate.setFloatSurface(null);
                }

                @Override
                public void onClose() {
                    if (gate != null) gate.setFloatSurface(null);
                    updateFloatBtn();
                }
            });
        }
        floatWindow.show();
        updateFloatBtn();
        // 若 Surface 已存在（复用实例），主动挂一次
        if (gate != null && floatWindow.getSurface() != null) {
            gate.setFloatSurface(floatWindow.getSurface());
        }
    }

    private void updateFloatBtn() {
        if (floatBtn == null) return;
        boolean on = floatWindow != null && floatWindow.isShowing();
        floatBtn.setBackground(rounded(on ? 0xFF4A9DFF : 0xFF1B2533,
                on ? 0 : 0x2EFFFFFF, dp(14)));
        floatBtn.setTextColor(0xFFFFFFFF);
    }

    // ============ Z Flip3 外屏 ============

    /** 找到封面屏（带 FLAG_PRESENTATION 且非默认屏），展示专用 Presentation。 */
    private void findAndShowCover() {
        if (displayManager == null || destroyed) return;
        // 封面屏带 FLAG_OWN_CONTENT_ONLY，不在默认 getDisplays() 列表里；必须用 PRESENTATION 类别查询
        Display[] presentations = displayManager.getDisplays(
                DisplayManager.DISPLAY_CATEGORY_PRESENTATION);
        Display found = null;
        if (presentations != null) {
            for (Display d : presentations) {
                if (d.getDisplayId() != Display.DEFAULT_DISPLAY) { found = d; break; }
            }
        }
        if (found == null) {
            // 兜底：遍历所有屏找非默认屏（部分机型封面屏不带 PRESENTATION 类别）
            for (Display d : displayManager.getDisplays()) {
                if (d.getDisplayId() != Display.DEFAULT_DISPLAY) { found = d; break; }
            }
        }
        if (found == null) {
            // 最后兜底：Z Flip 封面屏固定 id=1，直接按 id 取
            try {
                Display d1 = displayManager.getDisplay(1);
                if (d1 != null && d1.isValid()) found = d1;
            } catch (Exception ignored) { }
        }
        if (found == null) {
            return; // 外屏未激活（展开状态），等折叠后 DisplayListener/看门狗再试
        }
        Log.i(TAG, "cover display FOUND id=" + found.getDisplayId()
                + " flags=" + found.getFlags() + " state=" + found.getState());
        // 已在同一块屏展示则跳过，避免重复创建
        if (cover != null && coverDisplay != null
                && coverDisplay.getDisplayId() == found.getDisplayId()) return;
        dismissCover();
        coverDisplay = found;
        try {
            cover = new CoverPresentation(this, found, new CoverPresentation.Callback() {
                @Override public void onSurfaceReady(Surface surface) {
                    if (gate != null) gate.setCoverSurface(surface);
                }
                @Override public void onSurfaceDestroyed() {
                    if (gate != null) gate.setCoverSurface(null);
                }
                @Override public void onCoverRotation(int degrees) {
                    coverRotation = degrees;
                    if (gate != null) gate.setCoverRotation(degrees);
                }
                @Override public void onToggleStream() { toggleStreaming(); }
                @Override public void onToggleFlash() { toggleFlashlight(); }
                @Override public void onToggleRecord() { coverToggleRecord(); }
                @Override public void onTogglePause() { coverTogglePause(); }
                @Override public void onToggleScreen() { coverToggleScreen(); }
            });
            cover.show();
            Log.i(TAG, "cover presentation shown on display " + found.getDisplayId());
            uiHandler.postDelayed(this::syncCoverState, 200);
        } catch (Exception e) {
            Log.e(TAG, "show cover presentation", e);
            cover = null;
            coverDisplay = null;
        }
    }

    private void dismissCover() {
        if (cover != null) {
            if (gate != null) gate.setCoverSurface(null);
            try { cover.dismiss(); } catch (Exception ignored) { }
            cover = null;
        }
        coverDisplay = null;
    }

    /** 把推流/闪光灯/录像/分辨率状态同步到外屏界面。 */
    private void syncCoverState() {
        if (cover == null) return;
        int recState = (recorder != null && recorder.isActive())
                ? (recorder.isPaused() ? 2 : 1) : 0;
        String info;
        if (streaming) {
            info = MODE_LABEL[modeIndex] + " @ " + MODE_FPS[modeIndex] + "帧"
                    + (recState == 1 ? " · 录像中" : (recState == 2 ? " · 已暂停" : "")) + "\n"
                    + "rtsp://" + getLocalIp() + ":" + RTSP_PORT + "/cam";
        } else {
            info = "已停止 · " + MODE_LABEL[modeIndex] + "\n点▶开始推流";
        }
        cover.updateState(streaming, torchOn, hasFlash, recState, isScreenOn(), info);
    }

    /** 外屏录像按钮：未录像→开始，录像中→停止。 */
    private void coverToggleRecord() {
        int rec = (recorder != null && recorder.isActive())
                ? (recorder.isPaused() ? 2 : 1) : 0;
        if (rec == 0 && !streaming) {
            uiHandler.post(this::syncCoverState);
            return;
        }
        doRecord(rec == 0 ? "start" : "stop");
        // 录像落盘需要一点时间，延迟刷新按钮与状态
        uiHandler.postDelayed(this::syncCoverState, 250);
    }

    /** 外屏暂停按钮：录像中→暂停，已暂停→继续。 */
    private void coverTogglePause() {
        int rec = (recorder != null && recorder.isActive())
                ? (recorder.isPaused() ? 2 : 1) : 0;
        if (rec == 1) doRecord("pause");
        else if (rec == 2) doRecord("resume");
        uiHandler.postDelayed(this::syncCoverState, 150);
    }

    /** 外屏锁屏/点亮按钮：屏幕亮→锁屏，屏幕灭→点亮。 */
    private void coverToggleScreen() {
        if (isScreenOn()) screenAction("lock");
        else screenAction("wake");
        // 屏幕状态切换有延迟，稍后刷新按钮文字
        uiHandler.postDelayed(this::syncCoverState, 600);
    }

    /** 当前屏幕是否点亮/交互。 */
    private boolean isScreenOn() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Exception e) {
            return true;
        }
    }

    private void toggleInfoPanel() {
        if (infoPanel == null) return;
        boolean visible = infoPanel.getVisibility() == View.VISIBLE;
        infoPanel.setVisibility(visible ? View.GONE : View.VISIBLE);
    }

    private LinearLayout buildRow(int[] indexes, String title) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, 0, 0, dp(8));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFF93A4B8);
        t.setTextSize(11);
        t.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                dp(48), LinearLayout.LayoutParams.WRAP_CONTENT);
        row.addView(t, tlp);

        for (int idx : indexes) {
            Button b = new Button(this);
            b.setText(MODE_LABEL[idx]);
            b.setTextSize(11);
            b.setAllCaps(false);
            b.setMinWidth(0);
            b.setMinHeight(0);
            b.setPadding(dp(6), dp(8), dp(6), dp(8));
            final int m = idx;
            b.setOnClickListener(v -> onModeSelected(m));
            modeBtns[idx] = b;
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            blp.setMargins(0, 0, dp(6), 0);
            row.addView(b, blp);
        }
        return row;
    }

    private void updateModeButtons() {
        for (int i = 0; i < modeBtns.length; i++) {
            if (modeBtns[i] == null) continue;
            boolean sel = (i == modeIndex);
            modeBtns[i].setTextColor(sel ? 0xFFFFFFFF : 0xFFB7C4D4);
            modeBtns[i].setBackground(rounded(sel ? 0xFF1FA98A : 0xFF1B2533,
                    sel ? 0 : 0x2EFFFFFF, dp(10)));
        }
        syncCoverState();
    }

    private void onModeSelected(int idx) {
        if (modeIndex == idx) return;
        modeIndex = idx;
        updateModeButtons();
        if (streaming) restart();
    }

    private void restart() {
        stopAll();
        if (permGranted) startCamera();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == REQ_CAMERA) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                permGranted = true;
                maybeStart();
            } else {
                status.setText("需要相机权限才能使用，请重新打开并授权。");
            }
        } else if (code == REQ_NOTIF) {
            // 通知权限结果无需处理
        } else if (code == REQ_OVERLAY) {
            if (FloatWindow.hasPermission(this)) {
                showFloatWindow();
                Toast.makeText(this, "悬浮窗已开启", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "未获得悬浮窗权限，无法开启", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    private void startCamService() {
        startCamService(false);
    }

    private void startCamService(boolean cameraType) {
        try {
            Intent i = new Intent(this, CamService.class);
            i.putExtra("camera", cameraType);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(i);
            } else {
                startService(i);
            }
        } catch (Exception e) {
            Log.e(TAG, "startCamService", e);
        }
    }

    private void stopCamService() {
        try {
            stopService(new Intent(this, CamService.class));
        } catch (Exception e) {
            Log.e(TAG, "stopCamService", e);
        }
    }

    private void maybeStart() {
        if (permGranted && camera == null && !manualStop) {
            startCamera();
        }
    }

    private int bitrate() {
        switch (modeIndex) {
            case 2: return 15_000_000; // 4K
            case 0: return 2_000_000;  // 720P
            case 3: return 12_000_000; // 1080P60
            case 4: return 20_000_000; // 1080P120
            default: return 4_000_000; // 1080P30
        }
    }

    private void startCamera() {
        if (opening) return;
        opening = true;
        try {
            if (encoder != null || camera != null) {
                stopAll();
            }
            manualStop = false;
            String camId = pickBackCamera();
            if (camId == null) {
                status.setText("未找到后置摄像头");
                return;
            }
            CameraCharacteristics cc = manager.getCameraCharacteristics(camId);
            StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            boolean hs = MODE_HIGHSPEED[modeIndex];
            Float mfd = cc.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            minFocusDistance = (mfd != null) ? mfd : 0f;
            Boolean flashAvail = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            hasFlash = (flashAvail != null) && flashAvail;
            currentCamId = camId;
            Size size;
            if (hs) {
                size = chooseHighSpeedSize(map);
            } else {
                size = chooseSize(map == null ? null : map.getOutputSizes(SurfaceTexture.class));
            }

            // 网页实时画面源：仅在 30fps 档位（非高速会话）挂一路 ImageReader
            if (mjpeg != null) {
                mjpeg.release();
                mjpeg = null;
            }
            if (!hs) {
                Size[] yuv = map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
                int sensorRot = 0;
                Integer so = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
                if (so != null) sensorRot = so;
                sensorOrientation = sensorRot;
                // 实测：ImageReader 输出需在 sensorOrientation 基础上再顺时针 90° 才正立
                mjpeg = new MjpegSource(pickMjpegSize(yuv, size), (sensorRot + 90) % 360);
            } else {
                sensorOrientation = 0;
            }
            if (web != null) web.setMjpeg(mjpeg);

            // 网页 H.264 硬解码播放源（fMP4 over MSE）：复用编码器输出，30fps、低带宽
            fmp4 = new Fmp4Muxer(size.getWidth(), size.getHeight(), MODE_FPS[modeIndex]);
            if (web != null) web.setFmp4(fmp4);

            int fps = MODE_FPS[modeIndex];
            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc",
                    size.getWidth(), size.getHeight());
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate());
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            encoder = MediaCodec.createEncoderByType("video/avc");
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderSurface = encoder.createInputSurface();
            encoder.start();
            startDrainThread();

            manager.openCamera(camId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice cd) {
                    opening = false;
                    camera = cd;
                    restartCount = 0;
                    // 打开相机会使系统自动回收 setTorchMode 的 torch（CameraService 强制互斥），
                    // 这里只需重置标记；之后 onConfigured 的 submitRepeating 会用 FLASH_MODE 重新应用 torchOn。
                    torchViaManager = false;
                    createSession(size);
                }

                @Override
                public void onDisconnected(CameraDevice cd) {
                    opening = false;
                    cd.close();
                    camera = null;
                    syncTorchAfterCameraLost();
                    scheduleRestart();
                }

                @Override
                public void onError(CameraDevice cd, int error) {
                    opening = false;
                    cd.close();
                    camera = null;
                    syncTorchAfterCameraLost();
                    scheduleRestart();
                }
            }, null);
        } catch (Exception e) {
            opening = false;
            Log.e(TAG, "startCamera", e);
            status.setText("相机启动失败：" + e.getMessage());
            scheduleRestart();
        }
    }

    private void scheduleRestart() {
        if (manualStop || destroyed) return;
        // 指数退避：1s,2s,4s,...,上限 10s，无限重试（由看门狗最终兜底，不再永久停死）
        long delay = Math.min(1000L << Math.min(restartCount, 4), 10_000L);
        restartCount++;
        uiHandler.postDelayed(() -> {
            if (!manualStop && !destroyed && permGranted) {
                startCamera();
            }
        }, delay);
    }

    private String pickBackCamera() throws Exception {
        String back = null;
        String first = null;
        for (String id : manager.getCameraIdList()) {
            if (first == null) first = id;
            CameraCharacteristics c = manager.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                back = id;
                break;
            }
        }
        return back != null ? back : first;
    }

    private Size chooseSize(Size[] sizes) {
        int w = MODE_W[modeIndex];
        int h = MODE_H[modeIndex];
        if (sizes != null) {
            for (Size s : sizes) {
                if ((s.getWidth() == w && s.getHeight() == h)
                        || (s.getWidth() == h && s.getHeight() == w)) {
                    return s;
                }
            }
            Size best = null;
            for (Size s : sizes) {
                if (Math.max(s.getWidth(), s.getHeight()) <= Math.max(w, h)
                        && Math.min(s.getWidth(), s.getHeight()) <= Math.min(w, h)) {
                    if (best == null
                            || s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight()) {
                        best = s;
                    }
                }
            }
            if (best != null) return best;
            return sizes[0];
        }
        return new Size(w, h);
    }

    /** 从高速视频尺寸里选 1920x1080 且支持 120fps 的档位，记录对应 fps 范围。 */
    private Size chooseHighSpeedSize(StreamConfigurationMap map) {
        highSpeedRange = new Range<>(120, 120);
        if (map != null) {
            Size[] hs = map.getHighSpeedVideoSizes();
            if (hs != null) {
                // 优先 1920x1080 精确 [120,120]
                for (Size s : hs) {
                    if (s.getWidth() == 1920 && s.getHeight() == 1080) {
                        for (Range<Integer> r : map.getHighSpeedVideoFpsRangesFor(s)) {
                            if (r.getLower() == 120 && r.getUpper() == 120) {
                                highSpeedRange = r;
                                return s;
                            }
                        }
                    }
                }
                // 其次任意尺寸含 [120,120]
                for (Size s : hs) {
                    for (Range<Integer> r : map.getHighSpeedVideoFpsRangesFor(s)) {
                        if (r.getLower() == 120 && r.getUpper() == 120) {
                            highSpeedRange = r;
                            return s;
                        }
                    }
                }
                // 兜底：任意 upper>=120
                for (Size s : hs) {
                    for (Range<Integer> r : map.getHighSpeedVideoFpsRangesFor(s)) {
                        if (r.getUpper() >= 120) {
                            highSpeedRange = r;
                            return s;
                        }
                    }
                }
            }
        }
        return new Size(1920, 1080);
    }

    private void createSession(final Size size) {
        createSessionInternal(size, mjpeg != null && !MODE_HIGHSPEED[modeIndex]);
    }

    private void createSessionInternal(final Size size, final boolean withMjpeg) {
        try {
            boolean hs = MODE_HIGHSPEED[modeIndex];
            int fps = MODE_FPS[modeIndex];

            // 释放旧的 gate（降级重试/切换档位时避免泄漏）
            if (gate != null) {
                gate.release();
                gate = null;
            }

            // gate.input 是离屏持久 SurfaceTexture，不依赖窗口，锁屏不会断流。
            // 60fps：由 gate 转接到编码器（相机只写 gate.input）；其余档位编码器由相机直接输出，gate 只负责本地预览。
            if (hs && fps < 120) {
                gate = new FrameGate(encoderSurface, previewSurface,
                        size.getWidth(), size.getHeight(), 1);
            } else {
                gate = new FrameGate(null, previewSurface,
                        size.getWidth(), size.getHeight(), 1);
            }
            // 悬浮窗若已开启，把它的 Surface 挂到新 gate（切档位重建 gate 后保持画面）
            if (floatWindow != null && floatWindow.isShowing() && floatWindow.getSurface() != null) {
                gate.setFloatSurface(floatWindow.getSurface());
            }
            // 外屏若已展示，把它的 Surface 挂到新 gate（含当前旋转角度）
            if (cover != null && cover.getSurface() != null) {
                gate.setCoverRotation(coverRotation);
                gate.setCoverSurface(cover.getSurface());
            }

            List<Surface> targets = new ArrayList<>();
            if (hs) {
                if (fps >= 120) {
                    targets.add(gate.getInputSurface());
                    targets.add(encoderSurface);
                } else {
                    targets.add(gate.getInputSurface());
                }
            } else {
                targets.add(gate.getInputSurface());
                targets.add(encoderSurface);
                if (withMjpeg && mjpeg != null) targets.add(mjpeg.getSurface());
            }

            CameraCaptureSession.StateCallback cb = new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    captureSession = s;
                    submitRepeating();
                    startStreaming();
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    Log.e(TAG, "capture session configure failed");
                    if (withMjpeg && mjpeg != null) {
                        // 三路输出不受支持，降级为两路（去掉网页 MJPEG 预览）
                        Log.w(TAG, "3-surface unsupported, fallback without mjpeg");
                        mjpeg.release();
                        mjpeg = null;
                        if (web != null) web.setMjpeg(null);
                        createSessionInternal(size, false);
                    } else {
                        status.setText("相机会话配置失败");
                    }
                }
            };

            if (hs) {
                camera.createConstrainedHighSpeedCaptureSession(targets, cb, null);
            } else {
                camera.createCaptureSession(targets, cb, null);
            }
        } catch (Exception e) {
            Log.e(TAG, "createSession", e);
            if (withMjpeg && mjpeg != null) {
                mjpeg.release();
                mjpeg = null;
                if (web != null) web.setMjpeg(null);
                createSessionInternal(size, false);
            } else {
                status.setText("会话创建失败：" + e.getMessage());
            }
        }
    }

    /** 重建并提交采集请求（闪光灯 / 对焦 / 帧率 / 输出目标）。 */
    private void submitRepeating() {
        if (camera == null || captureSession == null) return;
        try {
            boolean hs = MODE_HIGHSPEED[modeIndex];
            int fps = MODE_FPS[modeIndex];
            CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            if (hs && fps < 120) {
                if (gate != null) b.addTarget(gate.getInputSurface());
            } else {
                if (gate != null) b.addTarget(gate.getInputSurface());
                if (encoderSurface != null) b.addTarget(encoderSurface);
                if (!hs && mjpeg != null) b.addTarget(mjpeg.getSurface());
            }
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            if (afAuto) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            } else {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDistance());
            }
            if (hasFlash) {
                b.set(CaptureRequest.FLASH_MODE, torchOn
                        ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
            }
            if (hs) {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, highSpeedRange);
            } else {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps, fps));
            }
            if (hs) {
                CameraConstrainedHighSpeedCaptureSession hss =
                        (CameraConstrainedHighSpeedCaptureSession) captureSession;
                List<CaptureRequest> reqList = hss.createHighSpeedRequestList(b.build());
                hss.setRepeatingBurst(reqList, null, null);
            } else {
                captureSession.setRepeatingRequest(b.build(), null, null);
            }
        } catch (Exception e) {
            Log.e(TAG, "submitRepeating", e);
        }
    }

    private float focusDistance() {
        if (minFocusDistance <= 0) return 0f;
        return focusValue * minFocusDistance;
    }

    /**
     * 网页实时预览尺寸：跟随当前档位的真实分辨率（720P/1080P/4K 原画）。
     * 优先精确匹配档位尺寸；否则取面积最接近的可用 YUV 尺寸。
     */
    private Size pickMjpegSize(Size[] sizes, Size target) {
        int tw = (target != null) ? target.getWidth() : 1280;
        int th = (target != null) ? target.getHeight() : 720;
        if (sizes == null || sizes.length == 0) return new Size(tw, th);
        // 1) 精确匹配档位分辨率
        for (Size s : sizes) {
            if (s.getWidth() == tw && s.getHeight() == th) return s;
        }
        // 2) 取面积最接近目标的尺寸（原画优先，避免再退回 720p）
        Size best = null;
        long targetArea = (long) tw * th;
        long bestDiff = Long.MAX_VALUE;
        for (Size s : sizes) {
            long area = (long) s.getWidth() * s.getHeight();
            long diff = Math.abs(area - targetArea);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best != null ? best : new Size(tw, th);
    }

    private void startDrainThread() {
        encoding = true;
        drainThread = new Thread(() -> {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (encoding) {
                try {
                    int idx = encoder.dequeueOutputBuffer(info, 10_000);
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        encoderFormat = encoder.getOutputFormat();
                        if (recorder != null) recorder.onFormat(encoderFormat);
                        continue;
                    }
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        continue;
                    }
                    if (idx < 0) continue;
                    ByteBuffer buf = encoder.getOutputBuffer(idx);
                    if (buf != null && info.size > 0) {
                        byte[] data = new byte[info.size];
                        buf.position(info.offset);
                        buf.get(data, 0, info.size);
                        List<byte[]> nals = RtspServer.splitNals(data);
                        byte[] curSps = null, curPps = null;
                        for (byte[] nal : nals) {
                            int t = nal[0] & 0x1F;
                            if (t == 7) { rtsp.updateSps(nal); curSps = nal; }
                            else if (t == 8) { rtsp.updatePps(nal); curPps = nal; }
                        }
                        boolean codecConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        Fmp4Muxer fx = fmp4;
                        if (fx != null && curSps != null && curPps != null) {
                            fx.updateCodecConfig(curSps, curPps);
                        }
                        if (!codecConfig && streaming) {
                            rtsp.onFrame(nals, info.presentationTimeUs);
                            if (fx != null) fx.onFrame(nals, info.presentationTimeUs);
                        }
                        if (recorder != null && !codecConfig) {
                            recorder.onFrame(data, info.presentationTimeUs, info.flags);
                        }
                    }
                    encoder.releaseOutputBuffer(idx, false);
                } catch (IllegalStateException e) {
                    // 编码器已释放（切换档位时），退出
                    break;
                } catch (Exception e) {
                    if (encoding) Log.e(TAG, "drain", e);
                }
            }
            if (recorder != null) recorder.forceFinish();
        }, "enc-drain");
        drainThread.start();
    }

    private void startStreaming() {
        if (streaming) return;
        try {
            rtsp.start();
            streaming = true;
            startCamService(true);
            CamService.acquireWakeLock(this);
            String ip = getLocalIp();
            String url = "rtsp://" + ip + ":" + RTSP_PORT + "/cam";
            String webUrl = "http://" + ip + ":" + WEB_PORT;
            status.setText(MODE_LABEL[modeIndex] + " @ " + MODE_FPS[modeIndex] + "帧\n" + url
                    + "\n网页: " + webUrl
                    + "\n\n请保持本页在前台，手机与观看端连同一 WiFi");
            updateToggleBtn();
        } catch (Exception e) {
            Log.e(TAG, "start rtsp", e);
            status.setText("启动失败：" + e.getMessage());
        }
    }

    private void toggleStreaming() {
        if (streaming) {
            manualStop = true;
            stopAll();
            status.setText("已停止，点击 ▶ 重新开始");
            updateToggleBtn();
        } else {
            manualStop = false;
            startCamera();
        }
    }

    private void stopAll() {
        streaming = false;
        encoding = false;
        if (drainThread != null) {
            try {
                drainThread.join(500);
            } catch (InterruptedException ignored) {
            }
            drainThread = null;
        }
        if (gate != null) {
            gate.release();
            gate = null;
        }
        if (captureSession != null) {
            try {
                captureSession.close();
            } catch (Exception ignored) {
            }
            captureSession = null;
        }
        if (camera != null) {
            camera.close();
            camera = null;
        }
        // 主动关闭相机后，FLASH_MODE 控制的闪光灯会随之熄灭，同步状态
        syncTorchAfterCameraLost();
        if (encoder != null) {
            try {
                encoder.stop();
            } catch (Exception ignored) {
            }
            try {
                encoder.release();
            } catch (Exception ignored) {
            }
            encoder = null;
        }
        if (encoderSurface != null) {
            encoderSurface.release();
            encoderSurface = null;
        }
        if (mjpeg != null) {
            mjpeg.release();
            mjpeg = null;
        }
        if (web != null) web.setMjpeg(null);
        encoderFormat = null;
        if (recorder != null) recorder.forceFinish();
        if (rtsp != null) {
            rtsp.stop();
        }
        CamService.releaseWakeLock();
        if (!destroyed) {
            // 降级为普通前台服务（保留后台启动豁免，但不再占用 camera 类型）
            startCamService(false);
        }
    }

    // ---------- 网页控制 ----------

    private String buildStatusJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("streaming", streaming);
            int recState = (recorder != null && recorder.isActive())
                    ? (recorder.isPaused() ? 2 : 1) : 0;
            o.put("recording", recState);
            o.put("mode", modeIndex);
            JSONArray modes = new JSONArray();
            for (String l : MODE_LABEL) modes.put(l);
            o.put("modes", modes);
            o.put("resolution", MODE_W[modeIndex] + "x" + MODE_H[modeIndex]);
            o.put("fps", MODE_FPS[modeIndex]);
            o.put("torch", torchOn);
            o.put("afAuto", afAuto);
            o.put("focus", focusValue);
            o.put("minFocusDistance", minFocusDistance);
            o.put("mjpegAvailable", mjpeg != null);
            o.put("h264Available", fmp4 != null && fmp4.getInitSegment() != null);
            o.put("hasFlash", hasFlash);
            o.put("sensorOrientation", sensorOrientation);
            String localIp = getLocalIp();
            o.put("ip", localIp);
            o.put("rtspUrl", "rtsp://" + localIp + ":" + RTSP_PORT + "/cam");
            o.put("webPort", WEB_PORT);
            o.put("deviceAdmin", isAdminActive());
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private boolean setMode(int m) {
        if (m < 0 || m >= MODE_LABEL.length) return false;
        if (m == modeIndex) return true;
        runOnUiThread(() -> onModeSelected(m));
        return true;
    }

    private boolean setFlashlight(boolean on) {
        if (!hasFlash) return false;
        torchOn = on;
        if (camera != null) {
            // 相机占用：用 FLASH_MODE_TORCH/OFF（推流中 setTorchMode 会报 "camera is in use"）
            if (torchViaManager) {
                // 从独立 torch 通道切回会话内 FLASH_MODE，先关闭独立通道避免冲突
                setTorchDirect(false);
                torchViaManager = false;
            }
            if (captureSession != null) {
                runOnUiThread(() -> {
                    submitRepeating();
                    updateFlashBtn();
                });
            }
            return true;
        }
        // 相机空闲/已断开（合盖、未推流）：用 CameraManager.setTorchMode 独立点亮 LED
        boolean ok = setTorchDirect(on);
        if (ok) {
            torchViaManager = true;
            runOnUiThread(this::updateFlashBtn);
        }
        return ok;
    }

    /** 通过 CameraManager.setTorchMode 独立控制闪光灯 LED（不依赖相机采集会话）。 */
    private boolean setTorchDirect(boolean on) {
        try {
            String camId = resolveTorchCamId();
            if (camId == null) return false;
            manager.setTorchMode(camId, on);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "setTorchMode(" + on + ")", e);
            return false;
        }
    }

    /** 解析用于独立 torch 控制的后置摄像头 id。 */
    private String resolveTorchCamId() {
        if (currentCamId != null) return currentCamId;
        try {
            return pickBackCamera();
        } catch (Exception e) {
            return null;
        }
    }

    /** 相机断开后同步闪光灯状态：FLASH_MODE 控制的灯会随相机熄灭，标记为关闭。 */
    private void syncTorchAfterCameraLost() {
        if (torchOn && !torchViaManager) {
            Log.d(TAG, "syncTorchAfterCameraLost: torch was FLASH_MODE, reset to off");
            torchOn = false;
            runOnUiThread(this::updateFlashBtn);
        }
    }

    private boolean setFocus(boolean auto, float value) {
        afAuto = auto;
        if (!auto) focusValue = Math.max(0f, Math.min(1f, value));
        if (camera != null && captureSession != null) {
            runOnUiThread(this::submitRepeating);
        }
        return true;
    }

    private boolean startStreamingFromWeb() {
        if (streaming && camera != null) return true;
        manualStop = false;
        restartCount = 0;
        if (permGranted) {
            // 锁屏/后台状态下相机会被系统「disabled by policy」禁用，
            // 必须先唤醒屏幕并把应用拉回前台（显示在锁屏之上），再打开相机。
            runOnUiThread(() -> {
                wakeUpScreen();
                bringToFront();
                uiHandler.postDelayed(this::startCamera, 600);
            });
            return true;
        }
        return false;
    }

    private boolean stopStreamingFromWeb() {
        if (!streaming) return true;
        manualStop = true;
        runOnUiThread(() -> {
            stopAll();
            updateToggleBtn();
            status.setText("已停止推流");
        });
        return true;
    }

    private boolean doRecord(String action) {
        if (recorder == null) return false;
        boolean ok;
        switch (action == null ? "" : action) {
            case "start":
                if (!streaming) return false;
                if (encoderFormat != null) recorder.onFormat(encoderFormat);
                recorder.start();
                ok = true;
                break;
            case "pause":
                recorder.pause();
                ok = true;
                break;
            case "resume":
                recorder.resume();
                ok = true;
                break;
            case "stop":
                recorder.stop();
                ok = true;
                break;
            default:
                return false;
        }
        // 网页端/外屏任一处操作录像，都同步刷新外屏按钮
        uiHandler.postDelayed(this::syncCoverState, 200);
        return ok;
    }

    private boolean screenAction(String action) {
        if ("lock".equals(action)) {
            runOnUiThread(this::lockScreen);
            return true;
        }
        if ("wake".equals(action)) {
            runOnUiThread(this::wakeScreen);
            return true;
        }
        if ("unlock".equals(action)) {
            runOnUiThread(this::unlockScreen);
            return true;
        }
        return false;
    }

    private boolean isAdminActive() {
        return dpm != null && adminComponent != null && dpm.isAdminActive(adminComponent);
    }

    /** 锁屏：已激活设备管理器则直接锁；否则引导用户在手机上激活。 */
    private void lockScreen() {
        if (isAdminActive()) {
            dpm.lockNow();
        } else {
            try {
                Intent it = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                it.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent);
                it.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                        "开启后可通过外屏和网页端远程锁定手机屏幕");
                // 折叠状态下主屏熄灭：把授权页启动到当前可见的外屏，否则用户看不到
                int targetDisplay = (coverDisplay != null && coverDisplay.isValid())
                        ? coverDisplay.getDisplayId() : Display.DEFAULT_DISPLAY;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ActivityOptions opts = ActivityOptions.makeBasic();
                    opts.setLaunchDisplayId(targetDisplay);
                    startActivity(it, opts.toBundle());
                } else {
                    startActivity(it);
                }
            } catch (Exception e) {
                Log.e(TAG, "lockScreen", e);
                try { startActivity(new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                        .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent)); }
                catch (Exception ignore) { }
            }
        }
    }

    /** 短暂唤醒锁，点亮屏幕。 */
    private void wakeUpScreen() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "LanCam:wake");
                wl.setReferenceCounted(false);
                wl.acquire(1500);
                wl.release();
            }
        } catch (Exception e) {
            Log.e(TAG, "wakeUpScreen", e);
        }
    }

    /** 把本 Activity 拉到前台（依赖常驻前台服务提供后台启动豁免；setShowWhenLocked 使其显示在锁屏之上）。 */
    private void bringToFront() {
        try {
            Intent it = new Intent(this, MainActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(it);
        } catch (Exception e) {
            Log.e(TAG, "bringToFront", e);
        }
    }

    /** 点亮屏幕：唤醒 + 拉前台。 */
    private void wakeScreen() {
        wakeUpScreen();
        bringToFront();
    }

    /** 解锁：唤醒 + 解除锁屏。前台（锁屏之上显示）时 requestDismissKeyguard 直接生效、无任何提示；
     *  仅当应用已退到后台（无法直接解锁）时才用全屏通知兜底拉起。 */
    private void unlockScreen() {
        try {
            wakeUpScreen();
            pendingUnlock = true;
            dismissKeyguard();
            // 延迟判断：若应用不在前台（退后台了），用全屏通知兜底拉起，否则不弹任何提示
            uiHandler.postDelayed(() -> {
                if (pendingUnlock && !activityForeground) {
                    CamService.sendUnlockFullScreen(this);
                    // 全屏通知完成拉起使命后主动取消，避免残留（合盖时 onResume 可能不触发）
                    uiHandler.postDelayed(() -> CamService.cancelUnlockNotification(this), 2500);
                }
            }, 500);
            uiHandler.postDelayed(() -> pendingUnlock = false, 6000);
        } catch (Exception e) {
            Log.e(TAG, "unlockScreen", e);
        }
    }

    private void dismissKeyguard() {
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            if (km != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                km.requestDismissKeyguard(this, null);
            }
        } catch (Exception e) {
            Log.e(TAG, "dismissKeyguard", e);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityForeground = true;
        if (pendingUnlock) {
            pendingUnlock = false;
            // 全屏通知已完成「拉起本界面」的使命，立即清除，避免残留提示
            CamService.cancelUnlockNotification(this);
            uiHandler.postDelayed(this::dismissKeyguard, 300);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        activityForeground = false;
    }

    /** 将本应用退到后台（相当于按 Home 键），推流由前台服务维持。 */
    private boolean moveToBackground() {
        moveTaskToBack(true);
        return true;
    }

    private String getLocalIp() {
        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            while (en.hasMoreElements()) {
                NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> ia = ni.getInetAddresses();
                while (ia.hasMoreElements()) {
                    InetAddress a = ia.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "getLocalIp", e);
        }
        return "0.0.0.0";
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        manualStop = true;
        if (floatWindow != null) {
            if (gate != null) gate.setFloatSurface(null);
            floatWindow.hide();
            floatWindow = null;
        }
        if (displayManager != null) {
            try { displayManager.unregisterDisplayListener(displayListener); } catch (Exception ignored) { }
        }
        dismissCover();
        stopAll();
        if (web != null) web.stop();
        stopCamService();
        super.onDestroy();
    }
}
