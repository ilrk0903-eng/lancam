package com.zflip.lancam;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 录像存储：视频通过 MediaStore 写入公共 Movies/LanCam 目录，相册和文件管理器均可见；
 * 缩略图（jpg）保留在应用私有目录，避免污染相册。
 * 网页端接口仍按「文件名」访问，本类负责 name <-> MediaStore Uri 的映射。
 */
public class RecordingStore {
    private static final String TAG = "RecordingStore";
    private static final String SUBDIR = "LanCam";

    private final Context ctx;
    private final File thumbDir;

    public RecordingStore(Context ctx, File thumbDir) {
        this.ctx = ctx.getApplicationContext();
        this.thumbDir = thumbDir;
        if (!thumbDir.exists()) thumbDir.mkdirs();
    }

    /** 创建一条待写入的视频记录，返回 Uri（Android 10+ 置 IS_PENDING=1）。 */
    public Uri createVideo(String name) throws Exception {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cv.put(MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + File.separator + SUBDIR);
            cv.put(MediaStore.Video.Media.IS_PENDING, 1);
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES), SUBDIR);
            if (!dir.exists()) dir.mkdirs();
            cv.put(MediaStore.Video.Media.DATA, new File(dir, name).getAbsolutePath());
        }
        Uri uri = ctx.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) throw new IllegalStateException("MediaStore insert returned null");
        Log.i(TAG, "createVideo: " + name + " -> " + uri);
        return uri;
    }

    /** 打开可写 fd（MediaMuxer 用 fd 构造，直接写入 MediaStore 条目）。 */
    public ParcelFileDescriptor openWrite(Uri uri) throws Exception {
        return ctx.getContentResolver().openFileDescriptor(uri, "w");
    }

    /** 标记视频写入完成，使其对相册可见。 */
    public void finishVideo(Uri uri) {
        if (uri == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Video.Media.IS_PENDING, 0);
                ctx.getContentResolver().update(uri, cv, null, null);
            }
            Log.i(TAG, "finishVideo: " + uri);
        } catch (Exception e) {
            Log.e(TAG, "finishVideo", e);
        }
    }

    /** 删除失败残留的空记录。 */
    public void discardVideo(Uri uri) {
        if (uri == null) return;
        try {
            ctx.getContentResolver().delete(uri, null, null);
        } catch (Exception e) {
            Log.e(TAG, "discardVideo", e);
        }
    }

    /** 按文件名找视频 Uri。 */
    public Uri findVideo(String name) {
        if (name == null || name.isEmpty()) return null;
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Video.Media._ID},
                    MediaStore.Video.Media.DISPLAY_NAME + "=?",
                    new String[]{name}, null);
            if (c != null && c.moveToFirst()) {
                long id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Video.Media._ID));
                return Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        String.valueOf(id));
            }
        } catch (Exception e) {
            Log.e(TAG, "findVideo", e);
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    /** 打开视频只读流（供网页在线播放）。 */
    public InputStream openVideo(String name) throws Exception {
        Uri uri = findVideo(name);
        if (uri == null) return null;
        return ctx.getContentResolver().openInputStream(uri);
    }

    /** 只读 fd（供解析 MP4 时长）。 */
    public ParcelFileDescriptor openReadFd(String name) {
        Uri uri = findVideo(name);
        if (uri == null) return null;
        try {
            return ctx.getContentResolver().openFileDescriptor(uri, "r");
        } catch (Exception e) {
            Log.e(TAG, "openReadFd", e);
            return null;
        }
    }

    /** 视频字节大小。 */
    public long sizeOf(String name) {
        Uri uri = findVideo(name);
        if (uri == null) return 0;
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(uri,
                    new String[]{MediaStore.Video.Media.SIZE}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(MediaStore.Video.Media.SIZE);
                return i >= 0 ? c.getLong(i) : 0;
            }
        } catch (Exception e) {
            Log.e(TAG, "sizeOf", e);
        } finally {
            if (c != null) c.close();
        }
        return 0;
    }

    /** 列出 Movies/LanCam 下本应用录制的视频（按添加时间倒序）。 */
    public List<Rec> list() {
        List<Rec> out = new ArrayList<>();
        Cursor c = null;
        try {
            String[] proj = {
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DATE_ADDED,
                    MediaStore.Video.Media.DURATION
            };
            String sel = MediaStore.Video.Media.DISPLAY_NAME + " LIKE ?";
            String[] args = {"rec_%.mp4"};
            c = ctx.getContentResolver().query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj, sel, args,
                    MediaStore.Video.Media.DATE_ADDED + " DESC");
            if (c != null) {
                while (c.moveToNext()) {
                    String name = c.getString(c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME));
                    // 只列出 Movies/LanCam 子目录下的录像（避免混入其它 rec_ 开头的视频）
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        int rp = c.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH);
                        String rel = rp >= 0 ? c.getString(rp) : null;
                        if (rel != null && !rel.contains(SUBDIR)) continue;
                    }
                    Rec r = new Rec();
                    r.name = name;
                    int si = c.getColumnIndex(MediaStore.Video.Media.SIZE);
                    int ti = c.getColumnIndex(MediaStore.Video.Media.DATE_ADDED);
                    int di = c.getColumnIndex(MediaStore.Video.Media.DURATION);
                    r.size = si >= 0 ? c.getLong(si) : 0;
                    r.time = ti >= 0 ? c.getLong(ti) * 1000L : 0;
                    r.durationMs = di >= 0 ? c.getLong(di) : 0;
                    out.add(r);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "list", e);
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    /** 用 MediaMetadataRetriever 从 Uri 读取时长（毫秒），DURATION 列未扫描出时兜底。 */
    public long durationOf(String name) {
        Uri uri = findVideo(name);
        if (uri == null) return 0;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(ctx, uri);
            String s = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return s != null ? Long.parseLong(s) : 0;
        } catch (Exception e) {
            Log.e(TAG, "durationOf", e);
            return 0;
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
    }

    /** 删除视频 + 对应缩略图。 */
    public boolean delete(String name) {
        if (name == null || name.isEmpty() || name.contains("..")
                || name.contains("/") || name.contains("\\")) return false;
        boolean ok = false;
        Uri uri = findVideo(name);
        if (uri != null) {
            try {
                ok = ctx.getContentResolver().delete(uri, null, null) > 0;
            } catch (Exception e) {
                Log.e(TAG, "delete video", e);
            }
        }
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        File thumb = new File(thumbDir, base + ".jpg");
        if (thumb.exists()) thumb.delete();
        return ok;
    }

    public File getThumbDir() {
        return thumbDir;
    }

    public static class Rec {
        public String name;
        public long size;
        public long durationMs;
        public long time;
    }
}
