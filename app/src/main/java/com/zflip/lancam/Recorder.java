package com.zflip.lancam;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 录像器：复用编码器的 H.264 输出，经 MediaMuxer 封装成 MP4。
 * 视频通过 MediaStore 写入公共 Movies/LanCam 目录（相册/文件管理器可见）。
 * 支持开始 / 暂停 / 继续 / 停止。暂停时跳过写入（时间戳会跳变，播放器表现为停顿后继续）。
 * 所有 muxer 写操作都在编码 drain 线程上执行，用 synchronized 保证并发安全。
 */
public class Recorder {
    private static final String TAG = "Recorder";

    private final Context context;
    private final RecordingStore store;
    private MediaMuxer muxer;
    private MediaFormat format;
    private int trackIndex = -1;
    private Uri currentUri;
    private ParcelFileDescriptor currentFd;
    private String currentName;

    private boolean active;
    private boolean paused;
    private boolean startRequested;
    private boolean stopRequested;

    public Recorder(Context context, RecordingStore store) {
        this.context = context.getApplicationContext();
        this.store = store;
    }

    // ---------- 主线程控制 ----------

    public synchronized void start() {
        if (active || startRequested) return;
        paused = false;
        stopRequested = false;
        startRequested = true;
    }

    public synchronized void pause() {
        if (active) paused = true;
    }

    public synchronized void resume() {
        paused = false;
    }

    public synchronized void stop() {
        if (active) stopRequested = true;
    }

    public synchronized boolean isActive() {
        return active;
    }

    public synchronized boolean isPaused() {
        return paused;
    }

    /** 喂入编码器输出格式（drain 线程在 INFO_OUTPUT_FORMAT_CHANGED 时调用）。 */
    public synchronized void onFormat(MediaFormat f) {
        this.format = cleanFormat(f);
    }

    /** 喂入一帧（drain 线程调用）。data 为含起始码的 Annex-B 完整访问单元。 */
    public synchronized void onFrame(byte[] data, long ptsUs, int flags) {
        if (startRequested && !active) openNow();
        if (!active) return;
        if (paused) return;
        if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return;
        try {
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            bi.set(0, data.length, ptsUs, flags);
            muxer.writeSampleData(trackIndex, ByteBuffer.wrap(data), bi);
        } catch (Exception e) {
            Log.e(TAG, "writeSampleData", e);
        }
        if (stopRequested) finishNow();
    }

    /** 强制结束（drain 线程退出 / stopAll 时调用，幂等）。 */
    public synchronized void forceFinish() {
        if (active) finishNow();
        startRequested = false;
    }

    // ---------- 内部 ----------

    private void openNow() {
        if (format == null) return; // 等待编码器格式
        try {
            String name = "rec_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .format(new Date()) + ".mp4";
            Uri uri = store.createVideo(name);
            ParcelFileDescriptor fd = store.openWrite(uri);
            muxer = new MediaMuxer(fd.getFileDescriptor(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            trackIndex = muxer.addTrack(format);
            muxer.start();
            currentUri = uri;
            currentFd = fd;
            currentName = name;
            active = true;
            startRequested = false;
            Log.i(TAG, "recording started: " + name);
        } catch (Exception e) {
            Log.e(TAG, "openNow fail", e);
            try {
                if (muxer != null) muxer.release();
            } catch (Exception ignored) {
            }
            muxer = null;
            active = false;
            startRequested = false;
            // 删除失败残留的 MediaStore 空记录
            store.discardVideo(currentUri);
            currentUri = null;
            currentFd = null;
            currentName = null;
        }
    }

    private void finishNow() {
        Uri savedUri = null;
        String savedName = null;
        try {
            if (muxer != null) {
                muxer.stop();
                muxer.release();
            }
        } catch (Exception e) {
            Log.e(TAG, "muxer stop", e);
        } finally {
            try {
                if (currentFd != null) currentFd.close();
            } catch (Exception e) {
                Log.e(TAG, "fd close", e);
            }
            muxer = null;
            trackIndex = -1;
            active = false;
            startRequested = false;
            stopRequested = false;
            savedUri = currentUri;
            savedName = currentName;
            currentUri = null;
            currentFd = null;
            currentName = null;
        }
        // 标记写入完成，视频对相册可见
        store.finishVideo(savedUri);
        if (savedName != null) {
            Log.i(TAG, "recording saved: " + savedName);
            generateThumbnail(savedUri, savedName);
        }
    }

    /** 生成缩略图（后台线程），存到私有目录，文件名与视频同名前缀 .jpg。 */
    private void generateThumbnail(final Uri videoUri, final String name) {
        new Thread(() -> {
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(context, videoUri);
                Bitmap bmp = mmr.getFrameAtTime(1_000_000,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (bmp != null) {
                    String base = name.substring(0, name.lastIndexOf('.'));
                    Bitmap scaled = Bitmap.createScaledBitmap(bmp, 320, 180, true);
                    File thumb = new File(store.getThumbDir(), base + ".jpg");
                    FileOutputStream fos = new FileOutputStream(thumb);
                    scaled.compress(Bitmap.CompressFormat.JPEG, 80, fos);
                    fos.close();
                    if (scaled != bmp) scaled.recycle();
                    bmp.recycle();
                }
            } catch (Exception e) {
                Log.e(TAG, "thumbnail", e);
            } finally {
                try {
                    mmr.release();
                } catch (Exception ignored) {
                }
            }
        }, "thumb-gen").start();
    }

    /** 从编码器输出格式提取干净的 muxer 轨道格式（mime + csd + 尺寸），避免 addTrack 兼容性问题。 */
    private MediaFormat cleanFormat(MediaFormat f) {
        int w = 1920, h = 1080;
        if (f.containsKey(MediaFormat.KEY_WIDTH)) w = f.getInteger(MediaFormat.KEY_WIDTH);
        if (f.containsKey(MediaFormat.KEY_HEIGHT)) h = f.getInteger(MediaFormat.KEY_HEIGHT);
        MediaFormat mf = MediaFormat.createVideoFormat("video/avc", w, h);
        try {
            ByteBuffer csd0 = f.getByteBuffer("csd-0");
            if (csd0 != null) {
                byte[] b = new byte[csd0.remaining()];
                csd0.duplicate().get(b);
                mf.setByteBuffer("csd-0", ByteBuffer.wrap(b));
            }
            ByteBuffer csd1 = f.getByteBuffer("csd-1");
            if (csd1 != null) {
                byte[] b = new byte[csd1.remaining()];
                csd1.duplicate().get(b);
                mf.setByteBuffer("csd-1", ByteBuffer.wrap(b));
            }
        } catch (Exception ignored) {
        }
        return mf;
    }
}
