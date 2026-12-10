package com.zflip.lancam;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 把 MediaCodec 输出的 Annex-B H.264 帧封装成 fragmented MP4（fMP4），
 * 供浏览器 MediaSource / SourceBuffer 直接播放（硬件解码，30fps，带宽远低于 MJPEG）。
 *
 * 输出：
 *  - getInitSegment(): ftyp + moov（含 avcC / stsd，timescale=90000）
 *  - onFrame(nals, ptsUs): 生成 moof + mdat；通过 listener 推给 HTTP 客户端
 */
public class Fmp4Muxer {
    private static final String TAG = "Fmp4Muxer";
    private static final int TIMESCALE = 90000;
    private static final int TRACK_ID = 1;

    /** 客户端订阅：收到 init 或媒体片段字节。 */
    public static class SegmentListener {
        final SegmentSink sink;
        boolean needKeyframe = true; // 新客户端从下一个 IDR 关键帧开始，保证可解码
        SegmentListener(SegmentSink sink) {
            this.sink = sink;
        }
    }

    public interface SegmentSink {
        void onSegment(byte[] data);
    }

    private final int width;
    private final int height;
    private final int fps;
    private final List<SegmentListener> listeners = new CopyOnWriteArrayList<>();

    private volatile byte[] sps;
    private volatile byte[] pps;
    private volatile byte[] initSegment;   // 拿到 SPS/PPS 后生成
    private long nextDts;                   // 以 timescale 为单位的 DTS
    private long baseDecodeTime;            // 当前 fragment 的 tfdt
    private long lastPtsUs = -1;
    private boolean started;

    public Fmp4Muxer(int width, int height, int fps) {
        this.width = width;
        this.height = height;
        this.fps = fps;
    }

    public synchronized SegmentListener addListener(SegmentSink sink) {
        if (sink == null) return null;
        SegmentListener l = new SegmentListener(sink);
        listeners.add(l);
        // 新客户端连接：重置时间轴，让第一个 fragment 从 dts=0 开始（MSE 要求）
        started = false;
        nextDts = 0;
        // 新客户端先补发 init segment，否则 SourceBuffer 无法识别
        byte[] init = initSegment;
        if (init != null) sink.onSegment(init);
        return l;
    }

    public void removeListener(SegmentListener l) {
        listeners.remove(l);
    }

    public int listenerCount() {
        return listeners.size();
    }

    public byte[] getInitSegment() {
        return initSegment;
    }

    /** 更新 SPS/PPS（来自编码器的 codec-config 帧）；变化时重建 init segment 并推给客户端。 */
    public synchronized void updateCodecConfig(byte[] sps, byte[] pps) {
        if (sps == null || pps == null) return;
        if (java.util.Arrays.equals(this.sps, sps) && java.util.Arrays.equals(this.pps, pps)) return;
        this.sps = sps;
        this.pps = pps;
        try {
            initSegment = buildInitSegment(sps, pps);
            started = false; // 分辨率/参数变化，重置时间戳基线
            pushInit(initSegment);
            Log.i(TAG, "init segment ready " + width + "x" + height + " (" + initSegment.length + "B)");
        } catch (Exception e) {
            Log.e(TAG, "build init", e);
        }
    }

    /**
     * 输入一帧的 NAL 列表（Annex-B 已去起始码）。生成 moof+mdat。
     * ptsUs 为该帧显示时间戳（微秒）。
     */
    public synchronized void onFrame(List<byte[]> nals, long ptsUs) {
        try {
            onFrameInternal(nals, ptsUs);
        } catch (Exception e) {
            Log.e(TAG, "onFrame", e);
        }
    }

    private void onFrameInternal(List<byte[]> nals, long ptsUs) throws Exception {
        if (initSegment == null || nals == null || nals.isEmpty()) return;
        // 只处理 IDR / 非 IDR 视频帧，跳过 SPS/PPS/SEI/AUD
        byte[][] vcl = new byte[nals.size()][];
        int cnt = 0;
        boolean keyframe = false;
        for (byte[] nal : nals) {
            if (nal == null || nal.length < 1) continue;
            int type = nal[0] & 0x1F;
            if (type == 1 || type == 5) {
                vcl[cnt++] = nal;
                if (type == 5) keyframe = true;
            }
        }
        if (cnt == 0) return;

        if (!started) {
            started = true;
            nextDts = 0;
            baseDecodeTime = 0;
            lastPtsUs = ptsUs;
        }
        // 用帧率推算 DTS 步长，避免 PTS 抖动；首帧 DTS 从 0 开始
        long dtsDelta = (lastPtsUs > 0 && ptsUs > lastPtsUs)
                ? ptsUs - lastPtsUs : (long) 1_000_000 / Math.max(1, fps);
        lastPtsUs = ptsUs;
        long dtsTimescale = dtsDelta * TIMESCALE / 1_000_000;
        if (dtsTimescale <= 0) dtsTimescale = TIMESCALE / Math.max(1, fps);

        long decodeTime = nextDts;
        nextDts += dtsTimescale;

        // 组装 mdat：每个 NAL 前加 4 字节大端长度（AVCC 格式）
        ByteArrayOutputStream mdatPayload = new ByteArrayOutputStream();
        for (int i = 0; i < cnt; i++) {
            byte[] nal = vcl[i];
            mdatPayload.write((nal.length >>> 24) & 0xFF);
            mdatPayload.write((nal.length >>> 16) & 0xFF);
            mdatPayload.write((nal.length >>> 8) & 0xFF);
            mdatPayload.write(nal.length & 0xFF);
            mdatPayload.write(nal, 0, nal.length);
        }
        byte[] mdatBody = mdatPayload.toByteArray();

        byte[] moof = buildMoof(decodeTime, dtsTimescale, mdatBody.length, keyframe);
        byte[] mdat = box("mdat", mdatBody);

        byte[] frag = new byte[moof.length + mdat.length];
        System.arraycopy(moof, 0, frag, 0, moof.length);
        System.arraycopy(mdat, 0, frag, moof.length, mdat.length);
        pushFrag(frag, keyframe);
    }

    /** 推 init segment 给所有客户端，并让它们从下一个关键帧开始解码。 */
    private void pushInit(byte[] data) {
        if (data == null) return;
        for (SegmentListener l : listeners) {
            l.needKeyframe = true;
            try {
                l.sink.onSegment(data);
            } catch (Exception e) {
                Log.w(TAG, "push init", e);
            }
        }
    }

    /** 推媒体片段：等待关键帧的客户端只接收 IDR 帧起的片段。 */
    private void pushFrag(byte[] data, boolean keyframe) {
        if (data == null || listeners.isEmpty()) return;
        for (SegmentListener l : listeners) {
            if (l.needKeyframe) {
                if (!keyframe) continue; // 跳过非关键帧，直到下一个 IDR
                l.needKeyframe = false;
            }
            try {
                l.sink.onSegment(data);
            } catch (Exception e) {
                Log.w(TAG, "push frag", e);
            }
        }
    }

    // ---------- MP4 box 构造 ----------

    private byte[] buildMoof(long decodeTime, long dtsDelta, int mdatBodyLen,
                             boolean keyframe) throws Exception {
        // 一帧的所有 NAL 拼成一个 sample 放进 mdat，故 sampleCount 固定为 1
        int sampleCount = 1;
        byte[] tfhd = fullBox("tfhd", 0x020000, // default-base-is-moof
                be32(TRACK_ID));
        byte[] tfdt = fullBox("tfdt", 0x01000000, be64(decodeTime)); // version=1 (64-bit)
        // trun flags: data-offset(0x1) + duration(0x100) + size(0x200) + first-flags(0x400)
        int flags = 0x1 | 0x100 | 0x200 | 0x400;
        int sampleFlags = keyframe
                ? 0x02000000 // sample_depends_on=2 → 关键帧
                : 0x01010000; // sample_depends_on=1 + non-sync

        // mfhd (movie fragment header)
        byte[] mfhd = fullBox("mfhd", 0, be32(1));

        // 两阶段：先用 data_offset=0 构造，得到含 mfhd 的 moof 大小，再回填 data_offset = moofSize + mdatHeader(8)
        byte[] trun = buildTrun(flags, sampleCount, 0, (int) dtsDelta, mdatBodyLen, sampleFlags);
        byte[] traf0 = box("traf", concat(tfhd, tfdt, trun));
        byte[] moof0 = box("moof", concat(mfhd, traf0));
        int dataOffset = moof0.length + 8; // moof 起始到 mdat payload 起点

        trun = buildTrun(flags, sampleCount, dataOffset, (int) dtsDelta, mdatBodyLen, sampleFlags);
        byte[] traf = box("traf", concat(tfhd, tfdt, trun));
        return box("moof", concat(mfhd, traf));
    }

    private byte[] buildTrun(int flags, int sampleCount, int dataOffset,
                             int duration, int size, int sampleFlags) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(be32(sampleCount));
        body.write(be32(dataOffset));
        body.write(be32(duration));
        body.write(be32(size));
        body.write(be32(sampleFlags));
        return fullBox("trun", flags, body.toByteArray());
    }

    private byte[] buildInitSegment(byte[] sps, byte[] pps) {
        byte[] avcC = box("avcC", buildAvcC(sps, pps)); // 必须包装成 box（size+type+payload）
        // stsd -> avc1 -> avcC
        byte[] avc1Body = new byte[78 + avcC.length];
        // 前 6 字节 reserved = 0（数组默认 0）
        int p = 6;
        p = put16(avc1Body, p, 1); // data_reference_index
        p += 16; // pre_defined(2) + reserved(2) + pre_defined(12)
        p = put16(avc1Body, p, width);
        p = put16(avc1Body, p, height);
        // horizresolution 0x00480000, vertresolution 同样
        p = put32(avc1Body, p, 0x00480000);
        p = put32(avc1Body, p, 0x00480000);
        p += 4; // reserved
        p = put16(avc1Body, p, 1); // frame_count
        p += 32; // compressorname
        p = put16(avc1Body, p, 0x0018); // depth
        p += 2; // pre_defined = -1
        System.arraycopy(avcC, 0, avc1Body, 78, avcC.length);
        byte[] avc1 = box("avc1", avc1Body);

        byte[] stsdBody = new byte[4 + avc1.length];
        System.arraycopy(be32(1), 0, stsdBody, 0, 4); // entry count
        System.arraycopy(avc1, 0, stsdBody, 4, avc1.length);
        byte[] stsd = fullBox("stsd", 0, stsdBody);

        byte[] stts = fullBox("stts", 0, be32(0)); // 空（fragment 用 trun 的 duration）
        byte[] stsc = fullBox("stsc", 0, be32(0));
        byte[] stsz = fullBox("stsz", 0, new byte[]{0,0,0,0,0,0,0,0}); // sample_size=0, count=0
        byte[] stco = fullBox("stco", 0, be32(0));
        byte[] stbl = box("stbl", concat(stsd, stts, stsc, stsz, stco));

        // vmhd (video media header, fullBox flags=1) + minf 包装 stbl
        byte[] vmhdBody = new byte[8];
        put16(vmhdBody, 0, 0);       // graphicsmode
        put16(vmhdBody, 2, 0);       // opcolor[0]
        put16(vmhdBody, 4, 0);
        put16(vmhdBody, 6, 0);
        byte[] vmhd = fullBox("vmhd", 1, vmhdBody);
        byte[] minf = box("minf", concat(vmhd, stbl));

        byte[] mdhdBody = new byte[24];
        int m = 0;
        m = put32(mdhdBody, m, 0);            // creation time
        m = put32(mdhdBody, m, 0);            // modification time
        m = put32(mdhdBody, m, TIMESCALE);    // timescale
        m = put32(mdhdBody, m, 0);            // duration (unknown for fragment)
        mdhdBody[m++] = 0x55;                 // language 'und'
        mdhdBody[m++] = (byte) 0xC4;
        mdhdBody[m++] = 0x00;
        m = put16(mdhdBody, m, 0);            // pre_defined
        byte[] mdhd = fullBox("mdhd", 0, mdhdBody);
        byte[] hdlr = fullBox("hdlr", 0, concat(
                be32(0),                       // pre_defined
                "vide".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                new byte[12],                  // reserved
                "LanCamVideo\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));

        byte[] mdia = box("mdia", concat(mdhd, hdlr, minf));

        byte[] tkhdBody = new byte[84];
        int t = 0;
        t = put32(tkhdBody, t, 0);   // creation
        t = put32(tkhdBody, t, 0);   // modification
        t = put32(tkhdBody, t, TRACK_ID);
        t = put32(tkhdBody, t, 0);   // reserved
        t = put32(tkhdBody, t, 0);   // duration
        t += 8;                       // reserved
        t = put16(tkhdBody, t, 0);   // layer
        t = put16(tkhdBody, t, 0);   // alternate group
        t = put16(tkhdBody, t, 0x0100); // volume (video=0 但写 1.0 亦可)
        t += 2;                       // reserved
        // matrix (36 bytes): unity matrix
        byte[] matrix = {
                0x00,0x01,0x00,0x00, 0,0,0,0, 0,0,0,0,
                0,0,0,0, 0x00,0x01,0x00,0x00, 0,0,0,0,
                0,0,0,0, 0,0,0,0, 0x40,0x00,0x00,0x00
        };
        System.arraycopy(matrix, 0, tkhdBody, t, 36); t += 36;
        t = put32(tkhdBody, t, width << 16);
        t = put32(tkhdBody, t, height << 16);
        byte[] tkhd = fullBox("tkhd", 0x000007, tkhdBody); // enabled|inMovie|inPreview

        byte[] trak = box("trak", concat(tkhd, mdia));

        byte[] mvhdBody = new byte[100];
        int v = 0;
        v = put32(mvhdBody, v, 0);
        v = put32(mvhdBody, v, 0);
        v = put32(mvhdBody, v, TIMESCALE);
        v = put32(mvhdBody, v, 0); // duration
        v = put32(mvhdBody, v, 0x00010000); // rate 1.0
        v = put16(mvhdBody, v, 0x0100); // volume 1.0
        v += 2; // reserved
        v += 8; // reserved
        System.arraycopy(matrix, 0, mvhdBody, v, 36); v += 36;
        v += 24; // pre_defined (6 * 4)
        v = put32(mvhdBody, v, 2); // next_track_ID
        byte[] mvhd = fullBox("mvhd", 0, mvhdBody);

        // mvex/trex：声明 fragment track 默认参数，缺失会导致解析器认不出 tfhd/trun
        byte[] trexBody = concat(
                be32(TRACK_ID),        // track_ID
                be32(1),               // default_sample_description_index
                be32(0),               // default_sample_duration（由 trun 提供）
                be32(0),               // default_sample_size
                be32(0));              // default_sample_flags
        byte[] trex = fullBox("trex", 0, trexBody);
        byte[] mvex = box("mvex", trex);

        byte[] moov = box("moov", concat(mvhd, trak, mvex));

        byte[] ftyp = box("ftyp", concat(
                "isom".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                be32(0),
                "isom".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                "iso2".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                "avc1".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                "mp41".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));

        return concat(ftyp, moov);
    }

    /** AVCDecoderConfigurationRecord。 */
    private byte[] buildAvcC(byte[] sps, byte[] pps) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(1);                       // configurationVersion
        b.write(sps[1] & 0xFF);           // AVCProfileIndication
        b.write(sps[2] & 0xFF);           // profile_compatibility
        b.write(sps[3] & 0xFF);           // AVCLevelIndication
        b.write(0xFF);                    // lengthSizeMinusOne=3 (4 bytes) + reserved
        b.write(0xE1);                    // numOfSPS=1 + reserved
        b.write((sps.length >>> 8) & 0xFF);
        b.write(sps.length & 0xFF);
        b.write(sps, 0, sps.length);
        b.write(1);                       // numOfPPS=1
        b.write((pps.length >>> 8) & 0xFF);
        b.write(pps.length & 0xFF);
        b.write(pps, 0, pps.length);
        return b.toByteArray();
    }

    // ---------- box 工具 ----------

    private static byte[] box(String type, byte[] body) {
        byte[] out = new byte[8 + body.length];
        int size = out.length;
        out[0] = (byte) (size >>> 24);
        out[1] = (byte) (size >>> 16);
        out[2] = (byte) (size >>> 8);
        out[3] = (byte) size;
        byte[] t = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(t, 0, out, 4, 4);
        System.arraycopy(body, 0, out, 8, body.length);
        return out;
    }

    private static byte[] fullBox(String type, int flags, byte[] body) {
        byte[] fb = new byte[4 + body.length];
        fb[0] = (byte) ((flags >>> 24) & 0xFF);
        fb[1] = (byte) ((flags >>> 16) & 0xFF);
        fb[2] = (byte) ((flags >>> 8) & 0xFF);
        fb[3] = (byte) (flags & 0xFF);
        System.arraycopy(body, 0, fb, 4, body.length);
        return box(type, fb);
    }

    private static byte[] concat(byte[]... arrays) {
        int len = 0;
        for (byte[] a : arrays) len += a.length;
        byte[] out = new byte[len];
        int p = 0;
        for (byte[] a : arrays) {
            System.arraycopy(a, 0, out, p, a.length);
            p += a.length;
        }
        return out;
    }

    private static byte[] be16(int v) {
        return new byte[]{(byte) (v >>> 8), (byte) v};
    }

    private static byte[] be32(int v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private static byte[] be32long(long v) {
        return be32((int) v);
    }

    private static byte[] be64(long v) {
        return new byte[]{
                (byte) (v >>> 56), (byte) (v >>> 48), (byte) (v >>> 40), (byte) (v >>> 32),
                (byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private static int put16(byte[] dst, int p, int v) {
        dst[p] = (byte) (v >>> 8);
        dst[p + 1] = (byte) v;
        return p + 2;
    }

    private static int put32(byte[] dst, int p, int v) {
        dst[p] = (byte) (v >>> 24);
        dst[p + 1] = (byte) (v >>> 16);
        dst[p + 2] = (byte) (v >>> 8);
        dst[p + 3] = (byte) v;
        return p + 4;
    }
}
