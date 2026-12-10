package com.zflip.lancam;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * 网页实时画面源：Camera2 的第三路输出（ImageReader, YUV_420_888）→ 转成 JPEG，
 * 供 WebServer 的 /stream.mjpg 以 MJPEG 流推给浏览器。降频到约 12fps 控制带宽/CPU。
 */
public class MjpegSource implements ImageReader.OnImageAvailableListener {
    private static final String TAG = "MjpegSource";
    private static final int JPEG_QUALITY = 80;
    private static final long MIN_INTERVAL_MS = 80; // ~12.5fps

    private final ImageReader reader;
    private final int rotation; // 传感器方向（后置摄像头输出需顺时针旋转该角度才正立）
    private HandlerThread thread;
    private Handler handler;

    private volatile byte[] latestJpeg;
    private volatile long seq;

    public MjpegSource(Size size, int rotation) {
        int w = size.getWidth();
        int h = size.getHeight();
        this.rotation = rotation;
        reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 3);
        thread = new HandlerThread("mjpeg-src");
        thread.start();
        handler = new Handler(thread.getLooper());
        reader.setOnImageAvailableListener(this, handler);
        Log.i(TAG, "init " + w + "x" + h);
    }

    /** 作为相机采集会话的输出 Surface。 */
    public Surface getSurface() {
        return reader.getSurface();
    }

    public byte[] getLatestJpeg() {
        return latestJpeg;
    }

    public long getSeq() {
        return seq;
    }

    public void release() {
        try {
            if (reader != null) reader.close();
        } catch (Exception ignored) {
        }
        if (thread != null) thread.quitSafely();
        latestJpeg = null;
    }

    @Override
    public void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;
            long now = System.currentTimeMillis();
            if (latestJpeg != null && now - lastConvertMs() < MIN_INTERVAL_MS) {
                return; // 降频丢帧
            }
            byte[] jpeg = toJpeg(image);
            if (jpeg != null) {
                latestJpeg = jpeg;
                seq++;
                lastConvertMs = now;
            }
        } catch (Exception e) {
            Log.e(TAG, "onImageAvailable", e);
        } finally {
            if (image != null) image.close();
        }
    }

    private volatile long lastConvertMs;

    private long lastConvertMs() {
        return lastConvertMs;
    }

    /** YUV_420_888 → NV21 → JPEG。 */
    private byte[] toJpeg(Image image) {
        Image.Plane[] planes = image.getPlanes();
        if (planes.length < 3) return null;
        int w = image.getWidth();
        int h = image.getHeight();
        ByteBuffer y = planes[0].getBuffer();
        ByteBuffer u = planes[1].getBuffer();
        ByteBuffer v = planes[2].getBuffer();
        int yRowStride = planes[0].getRowStride();
        int yPixelStride = planes[0].getPixelStride();
        int uvRowStride = planes[1].getRowStride();
        int uvPixelStride = planes[1].getPixelStride();

        byte[] nv21 = new byte[w * h * 3 / 2];

        // Y 平面
        if (yPixelStride == 1) {
            if (yRowStride == w) {
                y.get(nv21, 0, w * h);
            } else {
                for (int r = 0; r < h; r++) {
                    y.position(r * yRowStride);
                    y.get(nv21, r * w, w);
                }
            }
        } else {
            for (int r = 0; r < h; r++) {
                for (int c = 0; c < w; c++) {
                    nv21[r * w + c] = y.get(r * yRowStride + c * yPixelStride);
                }
            }
        }

        // 色度平面 → 交织 VU（NV21 顺序）
        int uvH = h / 2;
        int uvW = w / 2;
        int chroma = w * h;
        for (int r = 0; r < uvH; r++) {
            for (int c = 0; c < uvW; c++) {
                int idx = r * uvRowStride + c * uvPixelStride;
                nv21[chroma + r * w + c * 2] = v.get(idx);       // V
                nv21[chroma + r * w + c * 2 + 1] = u.get(idx);   // U
            }
        }

        YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, w, h, null);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        if (!yuv.compressToJpeg(new Rect(0, 0, w, h), JPEG_QUALITY, baos)) return null;
        byte[] jpeg = baos.toByteArray();
        if (rotation != 0) jpeg = rotateJpeg(jpeg, rotation);
        return jpeg;
    }

    private byte[] rotateJpeg(byte[] jpeg, int degrees) {
        try {
            Bitmap bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (bmp == null) return jpeg;
            Matrix m = new Matrix();
            m.postRotate(degrees);
            Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            bmp.recycle();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            rotated.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos);
            rotated.recycle();
            return baos.toByteArray();
        } catch (Exception e) {
            return jpeg;
        }
    }
}
