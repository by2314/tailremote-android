package com.by2314.tailremote;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public class ScreenEncoder {
    public static final int CODEC_H264 = 0;
    public static final int CODEC_H265 = 1;
    private static final String TAG = "ScreenEncoder";
    private volatile long rtcPtr;
    private final int width;
    private final int height;
    private final int codecType;
    private volatile MediaCodec codec;
    private VirtualDisplay virtualDisplay;
    private Surface surface;
    private volatile boolean running;
    private Thread drainThread;
    private volatile byte[] vps;
    private volatile byte[] sps;
    private volatile byte[] pps;
    private byte[] frameBuffer = new byte[512 * 1024];
    private final AtomicLong frameCount = new AtomicLong();
    private volatile int targetBitrateBps = 20_000_000;
    private volatile boolean keyframeRequested = false;
    private int appliedBitrateBps = 0;
    private long lastFramePtsUs = 0;
    private boolean motionReduced = false;

    public ScreenEncoder(long rtcPtr, int width, int height, int codecType) {
        this.rtcPtr = rtcPtr;
        this.width = width;
        this.height = height;
        this.codecType = codecType;
    }

    public int getCodecType() { return codecType; }
    public void setRtcPtr(long ptr) { this.rtcPtr = ptr; }

    public static boolean isHevcSupported() {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (type.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_HEVC)) {
                        MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                        for (int cf : caps.colorFormats) {
                            if (cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) return true;
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "HEVC probe failed", e);
        }
        return false;
    }

    public void start(MediaProjection projection) throws Exception {
        String mime = codecType == CODEC_H265 ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 20_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
        format.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 1.0f);
        format.setInteger(MediaFormat.KEY_CAPTURE_RATE, 60);
        try { format.setInteger(MediaFormat.KEY_LATENCY, 0); } catch (Exception ignored) {}
        try { format.setInteger("low-latency", 1); } catch (Exception ignored) {}
        try { format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0); } catch (Exception ignored) {}
        try { format.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Exception ignored) {}

        codec = MediaCodec.createEncoderByType(mime);
        try {
            MediaCodecInfo.CodecCapabilities caps = codec.getCodecInfo()
                    .getCapabilitiesForType(mime);
            if (caps.getEncoderCapabilities().isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            }
        } catch (Exception ignored) {}
        codec.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        surface = codec.createInputSurface();
        virtualDisplay = projection.createVirtualDisplay("RemoteScreen", width, height, 1,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
        codec.start();
        appliedBitrateBps = 0;
        running = true;
        drainThread = new Thread(this::drainLoop, "tr-encoder-drain");
        drainThread.start();
        Log.i(TAG, "encoder started " + width + "x" + height + " codec=" + (codecType == CODEC_H265 ? "H265" : "H264"));
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                applyPendingControl();
                MediaCodec c = codec;
                if (c == null) break;
                int index = c.dequeueOutputBuffer(info, 10_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    readParameterSets(c.getOutputFormat());
                    continue;
                }
                if (index < 0) continue;
                ByteBuffer buf = c.getOutputBuffer(index);
                if (buf != null && info.size > 0) {
                    buf.position(info.offset);
                    buf.limit(info.offset + info.size);
                    if (frameBuffer.length < info.size) {
                        frameBuffer = new byte[Math.max(info.size, frameBuffer.length * 2)];
                    }
                    buf.get(frameBuffer, 0, info.size);
                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    long ptsNs = info.presentationTimeUs * 1000L;
                    updateMotionBudget(info.presentationTimeUs, key, config);
                    // Return the output buffer to MediaCodec before sending over the network.
                    c.releaseOutputBuffer(index, false);
                    index = -1;
                    if (config) {
                        readParameterSetsFromBytes(frameBuffer, info.size);
                    } else if (running) {
                        long ptr = rtcPtr;
                        if (ptr != 0) {
                            byte[] svps = key ? vps : null;
                            byte[] ssps = key ? sps : null;
                            byte[] spps = key ? pps : null;
                            NativeBridge.nativeSendVideoFrame(ptr, frameBuffer, info.size, key, ptsNs, codecType, svps, ssps, spps);
                            frameCount.incrementAndGet();
                        }
                    }
                }
                if (index >= 0) c.releaseOutputBuffer(index, false);
            } catch (Exception e) {
                if (running) Log.e(TAG, "drain error", e);
            }
        }
    }

    private void readParameterSets(MediaFormat fmt) {
        byte[] c0 = readCsdRaw(fmt.getByteBuffer("csd-0"));
        byte[] c1 = readCsdRaw(fmt.getByteBuffer("csd-1"));
        List<byte[]> nals = new ArrayList<>();
        if (c0 != null) splitNals(c0, nals);
        if (c1 != null) splitNals(c1, nals);
        assignParameterNals(nals);
    }

    private void readParameterSetsFromBytes(byte[] data, int len) {
        byte[] copy = new byte[len];
        System.arraycopy(data, 0, copy, 0, len);
        List<byte[]> nals = new ArrayList<>();
        splitNals(copy, nals);
        assignParameterNals(nals);
    }

    private void assignParameterNals(List<byte[]> nals) {
        for (byte[] n : nals) {
            if (n.length == 0) continue;
            if (codecType == CODEC_H265) {
                int nalType = (n[0] >>> 1) & 0x3f;
                if (nalType == 32) vps = n;
                else if (nalType == 33) sps = n;
                else if (nalType == 34) pps = n;
            } else {
                int nalType = n[0] & 0x1f;
                if (nalType == 7) sps = n;
                else if (nalType == 8) pps = n;
            }
        }
    }

    private static void splitNals(byte[] raw, List<byte[]> out) {
        int n = raw.length;
        int i = 0;
        // Annex B start-code delimited
        boolean annexB = false;
        for (int k = 0; k + 3 <= n; k++) {
            if (raw[k] == 0 && raw[k + 1] == 0 && (raw[k + 2] == 1 || (k + 4 <= n && raw[k + 2] == 0 && raw[k + 3] == 1))) {
                annexB = true; break;
            }
        }
        if (annexB) {
            while (i < n) {
                while (i + 2 < n && !(raw[i] == 0 && raw[i + 1] == 0)) i++;
                int start = -1;
                if (i + 3 <= n && raw[i] == 0 && raw[i + 1] == 0 && raw[i + 2] == 1) start = i + 3;
                else if (i + 4 <= n && raw[i] == 0 && raw[i + 1] == 0 && raw[i + 2] == 0 && raw[i + 3] == 1) start = i + 4;
                else break;
                int end = start;
                while (end < n) {
                    if (end + 3 <= n && raw[end] == 0 && raw[end + 1] == 0 && raw[end + 2] == 1) break;
                    if (end + 4 <= n && raw[end] == 0 && raw[end + 1] == 0 && raw[end + 2] == 0 && raw[end + 3] == 1) break;
                    end++;
                }
                while (end > start && raw[end - 1] == 0) end--;
                if (end > start) {
                    byte[] nal = new byte[end - start];
                    System.arraycopy(raw, start, nal, 0, nal.length);
                    out.add(nal);
                }
                i = end;
            }
            return;
        }
        // AVCC length-prefixed
        while (i + 4 <= n) {
            int len = ((raw[i] & 0xff) << 24) | ((raw[i + 1] & 0xff) << 16) | ((raw[i + 2] & 0xff) << 8) | (raw[i + 3] & 0xff);
            i += 4;
            if (len <= 0 || i + len > n) break;
            byte[] nal = new byte[len];
            System.arraycopy(raw, i, nal, 0, len);
            out.add(nal);
            i += len;
        }
        if (out.isEmpty() && n > 0) out.add(raw);
    }

    private static byte[] readCsdRaw(ByteBuffer buffer) {
        if (buffer == null) return null;
        ByteBuffer dup = buffer.duplicate();
        byte[] raw = new byte[dup.remaining()];
        dup.get(raw);
        return raw;
    }

    public void requestKeyframe() {
        keyframeRequested = true;
    }

    public void setBitrate(int bps) {
        if (bps > 0) targetBitrateBps = bps;
    }

    private void updateMotionBudget(long ptsUs, boolean key, boolean config) {
        if (config) return;
        boolean motion = false;
        if (!key && lastFramePtsUs > 0 && ptsUs > lastFramePtsUs) {
            long deltaUs = ptsUs - lastFramePtsUs;
            // Official tr_video_frame_rate cadence check: intervals <= 2/fps indicate sustained motion.
            motion = deltaUs <= (2_000_000L / 60);
        }
        lastFramePtsUs = ptsUs;
        motionReduced = motion;
    }

    private void applyPendingControl() {
        MediaCodec c = codec;
        if (c == null || !running) return;
        int target = targetBitrateBps;
        if (motionReduced && target > 1_200_000) {
            target = (int) ((target * 4L) / 5L); // tr_video_motion_limit: 4/5 cap for non-key motion frames
        }
        if (target > 0 && target != appliedBitrateBps) {
            try {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target);
                c.setParameters(params);
                appliedBitrateBps = target;
            } catch (Exception e) {
                Log.w(TAG, "set bitrate failed", e);
            }
        }
        if (keyframeRequested) {
            keyframeRequested = false;
            try {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                c.setParameters(params);
            } catch (Exception e) {
                Log.w(TAG, "request keyframe failed", e);
            }
        }
    }

    public long framesSent() { return frameCount.get(); }

    public void stop() {
        running = false;
        if (drainThread != null) drainThread.interrupt();
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) {}
        try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) {}
        try { if (surface != null) surface.release(); } catch (Exception ignored) {}
        virtualDisplay = null;
        codec = null;
        surface = null;
    }
}