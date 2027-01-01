package com.by2314.tailremote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Point;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.IBinder;
import android.util.Log;
import android.view.WindowManager;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class HostService extends Service implements NativeBridge.Callback {
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    private static final String TAG = "HostService";
    private static volatile int maxStreamDim = 1280;
    private MediaProjection projection;
    private volatile ScreenEncoder encoder;
    private HostHttpServer httpServer;
    private volatile long rtcPtr;
    public static volatile boolean hdMode = false;
    public static void setHdMode(boolean hd) { hdMode = hd; maxStreamDim = hd ? 1920 : 1280; }
    private volatile int maxBitrateBps = 12_000_000;
    private volatile int lastBitrateBps = 0;
    private static volatile int displayWidth = 0;
    private static volatile int displayHeight = 0;
    private static volatile int streamWidth = 0;
    private static volatile int streamHeight = 0;
    private static volatile boolean capturing = false;
    private static volatile boolean httpRunning = false;
    public static boolean isHttpRunning() { return httpRunning; }
    private static volatile HostService instance;

    private final ExecutorService inputExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tr-input");
        t.setDaemon(true);
        return t;
    });

    public static int displayWidth() { return displayWidth; }
    public static int displayHeight() { return displayHeight; }
    public static int streamWidth() { return streamWidth > 0 ? streamWidth : displayWidth; }
    public static int streamHeight() { return streamHeight > 0 ? streamHeight : displayHeight; }
    public static boolean isCapturing() { return capturing; }
    public static String[] getStats() {
        HostService self = instance;
        if (self == null || self.rtcPtr == 0) return null;
        try { return NativeBridge.nativeGetStats(self.rtcPtr); } catch (Exception e) { return null; }
    }
    public static String accessCode() {
        HostService self = instance;
        return self == null || self.httpServer == null ? null : self.httpServer.accessCode();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        updateDisplayMetrics();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("host", "Remote Host", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "host")
                .setContentTitle("TailRemote Android")
                .setContentText("Remote host running on port 8080")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build();
        startForeground(1, n);
    }

    private void updateDisplayMetrics() {
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) return;
        Point size = new Point();
        wm.getDefaultDisplay().getRealSize(size);
        if (size.x > 0 && size.y > 0) {
            displayWidth = size.x;
            displayHeight = size.y;
            if (streamWidth == 0 || streamHeight == 0) {
                int[] dims = scaledStreamSize(size.x, size.y);
                streamWidth = dims[0];
                streamHeight = dims[1];
            }
        }
    }

    private static int[] scaledStreamSize(int w, int h) {
        if (Math.max(w, h) > maxStreamDim) {
            float scale = (float) maxStreamDim / Math.max(w, h);
            w = Math.max(2, Math.round(w * scale) & ~1);
            h = Math.max(2, Math.round(h * scale) & ~1);
        }
        return new int[]{w, h};
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (httpServer == null) {
            httpServer = new HostHttpServer(getAssets(), this::createOffer);
            httpServer.start();
            httpRunning = true;
        }
        if (intent != null && projection == null) {
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            @SuppressWarnings("deprecation")
            Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            if (resultCode != 0 && data != null) startProjection(resultCode, data);
        }
        return START_STICKY;
    }

    private void startProjection(int resultCode, Intent data) {
        synchronized (this) {
            try {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                MediaProjection mp = mpm.getMediaProjection(resultCode, data);
                if (mp == null) return;
                projection = mp;
                mp.registerCallback(new MediaProjection.Callback() {
                    @Override public void onStop() { stopCapture(); }
                }, null);
                updateDisplayMetrics();
                ensureRtcSession();
                int preferred = ScreenEncoder.isHevcSupported() ? ScreenEncoder.CODEC_H265 : ScreenEncoder.CODEC_H264;
                startEncoder(preferred);
                Log.i(TAG, "projection started " + streamWidth + "x" + streamHeight + " codec=" + preferred);
            } catch (Exception e) {
                Log.e(TAG, "startProjection failed", e);
            }
        }
    }

    private void ensureRtcSession() {
        if (rtcPtr == 0) {
            rtcPtr = NativeBridge.nativeCreate(this);
            if (rtcPtr != 0) {
                NativeBridge.nativeSetPreferredCodec(rtcPtr, ScreenEncoder.isHevcSupported() ? "H265" : "H264");
                NativeBridge.nativeSetBitrateLimits(rtcPtr, 1_500_000, maxBitrateBps);
            }
        }
    }

    private void startEncoder(int codecType) throws Exception {
        startEncoderOnSession(rtcPtr, codecType);
    }

    private void startEncoderOnSession(long sessionPtr, int codecType) throws Exception {
        if (encoder != null) { encoder.stop(); encoder = null; }
        if (projection == null) return;
        int[] dims = scaledStreamSize(displayWidth, displayHeight);
        streamWidth = dims[0];
        streamHeight = dims[1];
        ScreenEncoder e = new ScreenEncoder(sessionPtr, streamWidth, streamHeight, codecType);
        e.setBitrate(Math.min(maxBitrateBps, 8_000_000));
        e.start(projection);
        encoder = e;
        capturing = true;
    }

    private synchronized JSONObject createOffer(String sdp, String codec, int mbps) throws Exception {
        if (projection == null) {
            throw new IllegalStateException("Screen sharing is not started on the host");
        }
        updateDisplayMetrics();
        int requestedBps = Math.max(2, Math.min(30, mbps)) * 1_000_000;
        maxBitrateBps = requestedBps;
        lastBitrateBps = requestedBps;
        boolean wantH264 = codec != null && codec.equalsIgnoreCase("H264");
        boolean preferH265 = ScreenEncoder.isHevcSupported() && !wantH264;

        // TailRTC rejects a second handle_offer on the same instance; recreate per new viewer/reconnect.
        ScreenEncoder oldEnc = encoder;
        if (oldEnc != null) oldEnc.setRtcPtr(0);
        if (rtcPtr != 0) {
            NativeBridge.nativeDestroy(rtcPtr);
            rtcPtr = 0;
        }

        String answer = null;
        String[] ips = HostHttpServer.localIps().toArray(new String[0]);

        String[] prefsToTry = preferH265 ? new String[]{"H265", "H264"} : new String[]{"H264"};
        Exception lastError = null;
        for (String pref : prefsToTry) {
            long newRtc = NativeBridge.nativeCreate(this);
            if (newRtc == 0) break;
            NativeBridge.nativeSetPreferredCodec(newRtc, pref);
            NativeBridge.nativeSetBitrateLimits(newRtc, 1_500_000, requestedBps);
            String candidateAnswer = NativeBridge.nativeHandleOffer(newRtc, sdp, ips);
            if (candidateAnswer == null) {
                NativeBridge.nativeDestroy(newRtc);
                continue;
            }
            int negotiated = NativeBridge.nativeGetNegotiatedCodec(newRtc);
            try {
                ScreenEncoder current = encoder;
                if (current == null || current.getCodecType() != negotiated) {
                    if (current != null) { current.stop(); encoder = null; }
                    startEncoderOnSession(newRtc, negotiated);
                } else {
                    current.setRtcPtr(newRtc);
                    current.setBitrate(requestedBps);
                    current.requestKeyframe();
                }
                rtcPtr = newRtc;
                answer = candidateAnswer;
                break;
            } catch (Exception ex) {
                Log.w(TAG, "session setup failed for codec " + pref, ex);
                lastError = ex;
                if (encoder != null) { encoder.stop(); encoder = null; }
                NativeBridge.nativeDestroy(newRtc);
            }
        }
        if (answer == null) {
            throw new IllegalStateException(lastError != null
                    ? ("Encoder/session error: " + lastError.getMessage())
                    : "SDP negotiation failed");
        }

        return new JSONObject().put("sessionID", java.util.UUID.randomUUID().toString()).put("sdp", answer);
    }

    @Override public void onRequestKeyframe() {
        ScreenEncoder e = encoder;
        if (e != null) e.requestKeyframe();
    }

    @Override public void onTargetBitrate(int bitrateBps) {
        int clamped = Math.max(1_500_000, Math.min(maxBitrateBps, bitrateBps));
        if (Math.abs(clamped - lastBitrateBps) < 150_000) return;
        lastBitrateBps = clamped;
        ScreenEncoder e = encoder;
        if (e != null) e.setBitrate(clamped);
    }

    public static void applyResolutionMode() {
        HostService self = instance;
        if (self != null) {
            synchronized (self) {
                if (self.projection != null) {
                    try {
                        int preferred = self.encoder != null ? self.encoder.getCodecType() : (ScreenEncoder.isHevcSupported() ? ScreenEncoder.CODEC_H265 : ScreenEncoder.CODEC_H264);
                        self.startEncoder(preferred);
                    } catch (Exception e) {
                        Log.e(TAG, "applyResolutionMode failed", e);
                    }
                }
            }
        }
    }

    public static void applyStreamBitrate(Integer mbpsNullable) {
        HostService self = instance;
        if (self != null) self.applyStreamBitrateInternal(mbpsNullable);
    }

    private synchronized void applyStreamBitrateInternal(Integer mbpsNullable) {
        int mbps = mbpsNullable == null ? 12 : Math.max(2, Math.min(30, mbpsNullable));
        maxBitrateBps = mbps * 1_000_000;
        lastBitrateBps = maxBitrateBps;
        ScreenEncoder e = encoder;
        if (e != null) e.setBitrate(maxBitrateBps);
        if (rtcPtr != 0) NativeBridge.nativeSetBitrateLimits(rtcPtr, 1_500_000, maxBitrateBps);
    }

    @Override public void onInputData(byte[] data) {
        if (data == null || data.length == 0) return;
        int type = data[0] & 0xff;
        if (data.length >= 6 && type >= 1 && type <= 4) {
            // Pointer and wheel updates have no queue hop so position latency stays minimal.
            TouchService ts = TouchService.instance;
            if (ts != null) ts.handleBinary(data);
            return;
        }
        inputExecutor.execute(() -> {
            if (data.length >= 4 && type >= 5 && type <= 7) {
                TouchService ts = TouchService.instance;
                if (ts != null) ts.handleBinary(data);
            } else if (new String(data, StandardCharsets.UTF_8).contains("request-keyframe")) {
                onRequestKeyframe();
            }
        });
    }

    private void stopCapture() {
        synchronized (this) {
            capturing = false;
            if (encoder != null) { encoder.stop(); encoder = null; }
            if (rtcPtr != 0) { NativeBridge.nativeDestroy(rtcPtr); rtcPtr = 0; }
        }
    }

    @Override public void onDestroy() {
        stopCapture();
        if (projection != null) { try { projection.stop(); } catch (Exception ignored) {} projection = null; }
        if (httpServer != null) { httpServer.stop(); httpServer = null; }
        httpRunning = false;
        inputExecutor.shutdownNow();
        instance = null;
        super.onDestroy();
    }
}