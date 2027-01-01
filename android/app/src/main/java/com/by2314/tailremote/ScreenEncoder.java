package com.by2314.tailremote;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;

public class ScreenEncoder {
    private static final String TAG = "ScreenEncoder";
    private final long rtcPtr;
    private final int width;
    private final int height;
    private volatile MediaCodec codec;
    private VirtualDisplay virtualDisplay;
    private Surface surface;
    private volatile boolean running;
    private Thread drainThread;
    private byte[] csd0;
    private byte[] csd1;
    private byte[] frameBuffer = new byte[256 * 1024];
    private byte[] keyBuffer = new byte[256 * 1024 + 512];
    private final AtomicLong frameCount = new AtomicLong();
    private volatile int targetBitrateBps = 20_000_000;
    private volatile boolean keyframeRequested = false;
    private int appliedBitrateBps = 0;

    public ScreenEncoder(long rtcPtr, int width, int height) {
        this.rtcPtr = rtcPtr;
        this.width = width;
        this.height = height;
    }

    public void start(MediaProjection projection) throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 20_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
        format.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 1.0f);
        format.setInteger(MediaFormat.KEY_CAPTURE_RATE, 60);
        try { format.setInteger(MediaFormat.KEY_LATENCY, 0); } catch (Exception ignored) {}
        try { format.setInteger("low-latency", 1); } catch (Exception ignored) {}
        try { format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0); } catch (Exception ignored) {}
        try { format.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Exception ignored) {}

        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            MediaCodecInfo.CodecCapabilities caps = codec.getCodecInfo()
                    .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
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
        Log.i(TAG, "encoder started " + width + "x" + height);
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                applyPendingControl();
                int index = codec.dequeueOutputBuffer(info, 10_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat fmt = codec.getOutputFormat();
                    csd0 = readCsd(fmt.getByteBuffer("csd-0"));
                    csd1 = readCsd(fmt.getByteBuffer("csd-1"));
                    continue;
                }
                if (index < 0) continue;
                ByteBuffer buf = codec.getOutputBuffer(index);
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
                    // Return the output buffer to MediaCodec before sending over the network.
                    codec.releaseOutputBuffer(index, false);
                    index = -1;
                    if (!config) {
                        if (key && (csd0 != null || csd1 != null)) {
                            int off = 0;
                            off = writeAvcc(keyBuffer, off, csd0);
                            off = writeAvcc(keyBuffer, off, csd1);
                            if (keyBuffer.length < off + info.size) {
                                keyBuffer = new byte[off + info.size];
                                off = 0;
                                off = writeAvcc(keyBuffer, off, csd0);
                                off = writeAvcc(keyBuffer, off, csd1);
                            }
                            System.arraycopy(frameBuffer, 0, keyBuffer, off, info.size);
                            NativeBridge.nativeSendVideoFrame(rtcPtr, keyBuffer, off + info.size, true, ptsNs);
                        } else {
                            NativeBridge.nativeSendVideoFrame(rtcPtr, frameBuffer, info.size, key, ptsNs);
                        }
                        frameCount.incrementAndGet();
                    }
                }
                if (index >= 0) codec.releaseOutputBuffer(index, false);
            } catch (Exception e) {
                if (running) Log.e(TAG, "drain error", e);
            }
        }
    }

    private static int writeAvcc(byte[] out, int off, byte[] nal) {
        if (nal == null || nal.length == 0) return off;
        out[off] = (byte) ((nal.length >>> 24) & 0xff);
        out[off + 1] = (byte) ((nal.length >>> 16) & 0xff);
        out[off + 2] = (byte) ((nal.length >>> 8) & 0xff);
        out[off + 3] = (byte) (nal.length & 0xff);
        System.arraycopy(nal, 0, out, off + 4, nal.length);
        return off + 4 + nal.length;
    }

    private static byte[] readCsd(ByteBuffer buffer) {
        if (buffer == null) return null;
        ByteBuffer dup = buffer.duplicate();
        byte[] raw = new byte[dup.remaining()];
        dup.get(raw);
        if (raw.length > 4 && raw[0] == 0 && raw[1] == 0 && raw[2] == 0 && raw[3] == 1) {
            return java.util.Arrays.copyOfRange(raw, 4, raw.length);
        }
        if (raw.length > 3 && raw[0] == 0 && raw[1] == 0 && raw[2] == 1) {
            return java.util.Arrays.copyOfRange(raw, 3, raw.length);
        }
        if (raw.length > 4 && raw[0] == 0 && raw[1] == 0 && (raw[4] & 0x1f) != 0) {
            return java.util.Arrays.copyOfRange(raw, 4, raw.length);
        }
        return raw;
    }

    public void requestKeyframe() {
        keyframeRequested = true;
    }

    public void setBitrate(int bps) {
        if (bps > 0) targetBitrateBps = bps;
    }

    private void applyPendingControl() {
        MediaCodec c = codec;
        if (c == null || !running) return;
        int target = targetBitrateBps;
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