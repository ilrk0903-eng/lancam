package com.zflip.lancam;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 帧率门控：相机写入的离屏 SurfaceTexture 帧，经 OpenGL 渲染到编码器输入 Surface（可选）与本地预览 Surface（可选）。
 *
 * 关键点：inputSurface 是独立于窗口的持久 SurfaceTexture，锁屏/后台时窗口 Surface 被销毁也不影响相机采集与推流。
 * - encoderSurface 非空：由本类渲染到编码器（60fps 档），divisor 实现编码前隔帧丢弃。
 * - encoderSurface 为空：编码器由相机直接输出（30/120fps 档），本类只负责把画面渲染到本地预览。
 * - previewSurface 可动态更换（锁屏销毁 → setPreviewSurface(null)；解锁重建 → setPreviewSurface(s)）。
 *   预览渲染失败（锁屏销毁）会自动跳过，不影响编码器渲染，从而推流不断。
 */
public class FrameGate implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "FrameGate";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private final int divisor;
    private final int width;
    private final int height;

    private HandlerThread thread;
    private Handler handler;

    private EGLDisplay display;
    private EGLContext context;
    private EGLConfig config;
    private static final int TARGET_PREVIEW = 0;
    private static final int TARGET_FLOAT = 1;
    private static final int TARGET_COVER = 2;

    private EGLSurface encoderEglSurface;
    private EGLSurface previewEglSurface;   // 主界面预览
    private EGLSurface floatEglSurface;     // 悬浮窗预览
    private EGLSurface coverEglSurface;     // Z Flip3 外屏预览
    private EGLSurface pbufferSurface;
    private int program;
    private int textureId;

    private SurfaceTexture inputTexture;
    private Surface inputSurface;

    private long frameCounter;
    private long encoderTsNs;
    private volatile boolean running = true;
    private volatile boolean ready;

    private final FloatBuffer quad;
    private final FloatBuffer quadRot90;   // 外屏竖持时顺时针旋转画面的顶点
    private volatile int coverRotation = 0; // 外屏画面旋转角度：0/90/180/270

    public FrameGate(Surface encoderInputSurface, Surface previewSurface,
                     int width, int height, int divisor) {
        this.width = width;
        this.height = height;
        this.divisor = Math.max(1, divisor);
        float[] v = {
                -1f, -1f, 0f, 1f,
                1f, -1f, 1f, 1f,
                -1f, 1f, 0f, 0f,
                1f, 1f, 1f, 0f,
        };
        quad = ByteBuffer.allocateDirect(v.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(v).position(0);
        // 顶点顺时针旋转 90°：pos(x,y)->(y,-x)，纹理坐标不变 → 画面顺时针转 90°
        float[] vr = {
                -1f, 1f, 0f, 1f,
                -1f, -1f, 1f, 1f,
                1f, 1f, 0f, 0f,
                1f, -1f, 1f, 0f,
        };
        quadRot90 = ByteBuffer.allocateDirect(vr.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        quadRot90.put(vr).position(0);
        thread = new HandlerThread("frame-gate");
        thread.start();
        handler = new Handler(thread.getLooper());
        final CountDownLatch latch = new CountDownLatch(1);
        handler.post(() -> {
            try {
                init(encoderInputSurface, previewSurface);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
    }

    /** 相机写入的目标 Surface（离屏持久）。 */
    public Surface getInputSurface() {
        return inputSurface;
    }

    /** 动态更新本地预览渲染目标（主界面）；传 null 表示停止预览（锁屏/后台）。 */
    public void setPreviewSurface(Surface s) {
        setTargetSurface(s, TARGET_PREVIEW);
    }

    /** 悬浮窗预览渲染目标；传 null 表示停止。 */
    public void setFloatSurface(Surface s) {
        setTargetSurface(s, TARGET_FLOAT);
    }

    /** Z Flip3 外屏预览渲染目标；传 null 表示停止。 */
    public void setCoverSurface(Surface s) {
        setTargetSurface(s, TARGET_COVER);
    }

    /** 外屏画面旋转角度（0/90/180/270），随设备重力方向变化。 */
    public void setCoverRotation(int degrees) {
        coverRotation = ((degrees % 360) + 360) % 360;
    }

    private void setTargetSurface(Surface s, int target) {
        if (handler == null) return;
        handler.post(() -> {
            try {
                EGLSurface old = getTargetEgl(target);
                if (old != null && display != null) {
                    EGL14.eglDestroySurface(display, old);
                }
                setTargetEgl(target, null);
                if (s != null && s.isValid() && display != null && config != null) {
                    EGLSurface es = EGL14.eglCreateWindowSurface(display, config, s,
                            new int[]{EGL14.EGL_NONE}, 0);
                    if (es != EGL14.EGL_NO_SURFACE) {
                        setTargetEgl(target, es);
                        Log.i(TAG, targetName(target) + " surface attached");
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "setTargetSurface target=" + target, e);
            }
        });
    }

    private EGLSurface getTargetEgl(int target) {
        if (target == TARGET_FLOAT) return floatEglSurface;
        if (target == TARGET_COVER) return coverEglSurface;
        return previewEglSurface;
    }

    private void setTargetEgl(int target, EGLSurface es) {
        if (target == TARGET_FLOAT) floatEglSurface = es;
        else if (target == TARGET_COVER) coverEglSurface = es;
        else previewEglSurface = es;
    }

    private String targetName(int target) {
        if (target == TARGET_FLOAT) return "float";
        if (target == TARGET_COVER) return "cover";
        return "preview";
    }

    public void release() {
        running = false;
        if (handler != null) {
            handler.post(() -> {
                try {
                    if (inputTexture != null) {
                        inputTexture.setOnFrameAvailableListener(null);
                        inputTexture.release();
                    }
                    if (inputSurface != null) inputSurface.release();
                    if (textureId != 0) GLES20.glDeleteTextures(1, new int[]{textureId}, 0);
                    if (program != 0) GLES20.glDeleteProgram(program);
                    if (encoderEglSurface != null) EGL14.eglDestroySurface(display, encoderEglSurface);
                    if (previewEglSurface != null) EGL14.eglDestroySurface(display, previewEglSurface);
                    if (floatEglSurface != null) EGL14.eglDestroySurface(display, floatEglSurface);
                    if (coverEglSurface != null) EGL14.eglDestroySurface(display, coverEglSurface);
                    if (pbufferSurface != null) EGL14.eglDestroySurface(display, pbufferSurface);
                    if (context != null) EGL14.eglDestroyContext(display, context);
                    if (display != null) EGL14.eglTerminate(display);
                } catch (Exception e) {
                    Log.e(TAG, "release", e);
                }
                if (thread != null) thread.quitSafely();
            });
        }
    }

    private void init(Surface encoderInputSurface, Surface previewSurface) {
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("eglGetDisplay fail");
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) {
                throw new RuntimeException("eglInitialize fail");
            }
            int[] attrs = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, num, 0)
                    || num[0] == 0) {
                throw new RuntimeException("eglChooseConfig fail");
            }
            config = configs[0];
            int[] ctxAttrs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0);
            if (context == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext fail");

            // 离屏 PBuffer 作为常驻 current，保证窗口 Surface 都为空时 GL 上下文仍有效
            pbufferSurface = EGL14.eglCreatePbufferSurface(display, config,
                    new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
            if (pbufferSurface == EGL14.EGL_NO_SURFACE) pbufferSurface = null;
            EGLSurface bind = pbufferSurface != null ? pbufferSurface : EGL14.EGL_NO_SURFACE;
            if (!EGL14.eglMakeCurrent(display, bind, bind, context)) {
                throw new RuntimeException("eglMakeCurrent fail");
            }

            if (encoderInputSurface != null) {
                encoderEglSurface = EGL14.eglCreateWindowSurface(display, config, encoderInputSurface,
                        new int[]{EGL14.EGL_NONE}, 0);
                if (encoderEglSurface == EGL14.EGL_NO_SURFACE) encoderEglSurface = null;
            }
            if (previewSurface != null) {
                previewEglSurface = EGL14.eglCreateWindowSurface(display, config, previewSurface,
                        new int[]{EGL14.EGL_NONE}, 0);
                if (previewEglSurface == EGL14.EGL_NO_SURFACE) previewEglSurface = null;
            }

            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            textureId = tex[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            inputTexture = new SurfaceTexture(textureId);
            inputTexture.setDefaultBufferSize(width, height);
            inputTexture.setOnFrameAvailableListener(this, handler);
            inputSurface = new Surface(inputTexture);

            program = buildProgram();
            ready = true;
            Log.i(TAG, "init ok divisor=" + divisor + " " + width + "x" + height
                    + " encoder=" + (encoderEglSurface != null)
                    + " preview=" + (previewEglSurface != null));
        } catch (Exception e) {
            Log.e(TAG, "init fail", e);
        }
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        if (!ready || !running) return;
        try {
            st.updateTexImage();
            frameCounter++;
            boolean keep = (frameCounter % divisor == 0);
            // 预览渲染失败（锁屏销毁窗口 Surface）时自动跳过，绝不阻断编码器渲染
            if (previewEglSurface != null) {
                if (!renderTo(previewEglSurface, false)) {
                    if (display != null) EGL14.eglDestroySurface(display, previewEglSurface);
                    previewEglSurface = null;
                    Log.w(TAG, "preview surface lost, continue encoding only");
                }
            }
            if (floatEglSurface != null) {
                if (!renderTo(floatEglSurface, false)) {
                    if (display != null) EGL14.eglDestroySurface(display, floatEglSurface);
                    floatEglSurface = null;
                    Log.w(TAG, "float surface lost, continue encoding only");
                }
            }
            if (coverEglSurface != null) {
                // 外屏按 Surface 实际尺寸 FIT 渲染：完整显示画面，不裁剪、不变形
                if (!renderTo(coverEglSurface, false, true)) {
                    if (display != null) EGL14.eglDestroySurface(display, coverEglSurface);
                    coverEglSurface = null;
                    Log.w(TAG, "cover surface lost, continue encoding only");
                }
            }
            if (keep && encoderEglSurface != null) {
                renderTo(encoderEglSurface, true);
            }
            st.releaseTexImage();
        } catch (Exception e) {
            Log.e(TAG, "onFrameAvailable", e);
        }
    }

    private boolean renderTo(EGLSurface target, boolean setTimestamp) {
        return renderTo(target, setTimestamp, false);
    }

    /**
     * @param fit true=按目标 Surface 实际尺寸等比缩放完整显示（letterbox），用于外屏；
     *            false=按相机分辨率铺满（保持原有行为）。
     */
    private boolean renderTo(EGLSurface target, boolean setTimestamp, boolean fit) {
        if (target == null || target == EGL14.EGL_NO_SURFACE) return false;
        if (display == null || context == null) return false;
        if (!EGL14.eglMakeCurrent(display, target, target, context)) {
            return false;
        }
        int sw = width, sh = height;
        int ox = 0, oy = 0, vw = width, vh = height;
        boolean rot90 = false;
        if (fit) {
            int[] dims = new int[2];
            EGL14.eglQuerySurface(display, target, EGL14.EGL_WIDTH, dims, 0);
            EGL14.eglQuerySurface(display, target, EGL14.EGL_HEIGHT, dims, 1);
            sw = dims[0] > 0 ? dims[0] : width;
            sh = dims[1] > 0 ? dims[1] : height;
            rot90 = (coverRotation == 90 || coverRotation == 270);
            // 画面旋转 90° 后宽高互换，按互换后的比例做 FIT，铺满竖向 Surface
            int srcW = rot90 ? height : width;
            int srcH = rot90 ? width : height;
            float scale = Math.min((float) sw / srcW, (float) sh / srcH);
            vw = Math.max(1, Math.round(srcW * scale));
            vh = Math.max(1, Math.round(srcH * scale));
            ox = (sw - vw) / 2;
            oy = (sh - vh) / 2;
        }
        GLES20.glViewport(ox, oy, vw, vh);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "sTexture"), 0);
        drawQuad(rot90 ? quadRot90 : quad);
        if (setTimestamp) {
            // 相对时间戳：从 0 开始按 60fps 间隔递增，避免绝对值过大导致编码器拒绝
            EGLExt.eglPresentationTimeANDROID(display, target, encoderTsNs);
            encoderTsNs += 16_666_667L; // 约 16.67ms = 60fps
        }
        boolean ok = EGL14.eglSwapBuffers(display, target);
        if (!ok) {
            Log.w(TAG, "eglSwapBuffers fail err=" + EGL14.eglGetError());
            return false;
        }
        return true;
    }

    private void drawQuad() {
        drawQuad(quad);
    }

    private void drawQuad(FloatBuffer q) {
        q.position(0);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, q);
        q.position(2);
        GLES20.glEnableVertexAttribArray(1);
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 16, q);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(0);
        GLES20.glDisableVertexAttribArray(1);
    }

    private int buildProgram() {
        String vs = "attribute vec4 aPosition;\n"
                + "attribute vec2 aTexCoord;\n"
                + "varying vec2 vTexCoord;\n"
                + "void main() {\n"
                + "  gl_Position = aPosition;\n"
                + "  vTexCoord = aTexCoord;\n"
                + "}\n";
        String fs = "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "varying vec2 vTexCoord;\n"
                + "uniform samplerExternalOES sTexture;\n"
                + "void main() {\n"
                + "  gl_FragColor = texture2D(sTexture, vTexCoord);\n"
                + "}\n";
        int v = compile(GLES20.GL_VERTEX_SHADER, vs);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glBindAttribLocation(p, 0, "aPosition");
        GLES20.glBindAttribLocation(p, 1, "aTexCoord");
        GLES20.glLinkProgram(p);
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        int[] status = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0);
        if (status[0] == 0) {
            Log.e(TAG, "link fail: " + GLES20.glGetProgramInfoLog(p));
            GLES20.glDeleteProgram(p);
            return 0;
        }
        return p;
    }

    private int compile(int type, String src) {
        int sh = GLES20.glCreateShader(type);
        GLES20.glShaderSource(sh, src);
        GLES20.glCompileShader(sh);
        int[] status = new int[1];
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            Log.e(TAG, "compile fail: " + GLES20.glGetShaderInfoLog(sh));
            GLES20.glDeleteShader(sh);
            return 0;
        }
        return sh;
    }
}
