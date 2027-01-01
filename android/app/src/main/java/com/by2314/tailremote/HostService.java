package com.by2314.tailremote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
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
    private MediaProjection projection;
    private volatile ScreenEncoder encoder;
    private HostHttpServer httpServer;
    private volatile long rtcPtr;
    private volatile int maxBitrateBps = 20_000_000;
    private volatile int lastBitrateBps = 0;
    private final ExecutorService inputExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tr-input");
        t.setDaemon(true);
        return t;
    });
    private static volatile int displayWidth = 0;
    private static volatile int displayHeight = 0;
    private static volatile int streamWidth = 0;
    private static volatile int streamHeight = 0;
    private static volatile boolean capturing = false;

    public static int displayWidth() { return displayWidth; }
    public static int displayHeight() { return displayHeight; }
    public static int streamWidth() { return streamWidth; }
    public static int streamHeight() { return streamHeight; }
    public static boolean isCapturing() { return capturing; }
    public static String accessCode() {
        HostService self = instance;
        return self == null || self.httpServer == null ? null : self.httpServer.accessCode();
    }
    private static volatile HostService instance;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("host", "Remote Host", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "host")
                .setContentTitle("TailRemote Android")
                .setContentText("Remote host running on port 8080")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build();
        startForeground(1, n);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (httpServer == null) {
            httpServer = new HostHttpServer(getAssets(), this::createOffer);
            httpServer.start();
        }
        if (intent != null && projection == null) {
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            if (resultCode != 0 && data != null) startProjection(resultCode, data);
        }
        return START_STICKY;
    }

    private void startProjection(int resultCode, Intent data) {
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(resultCode, data);
            if (projection == null) return;
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { stopCapture(); }
            }, null);
            Point size = new Point();
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            wm.getDefaultDisplay().getRealSize(size);
            int w = size.x, h = size.y;
            displayWidth = w;
            displayHeight = h;
            int maxDim = 1920;
            if (Math.max(w, h) > maxDim) {
                float scale = (float) maxDim / Math.max(w, h);
                w = Math.round(w * scale) & ~1;
                h = Math.round(h * scale) & ~1;
            }
            streamWidth = w;
            streamHeight = h;
            rtcPtr = NativeBridge.nativeCreate(this);
            if (rtcPtr == 0) throw new IllegalStateException("tailrtc_create failed");
            NativeBridge.nativeSetPreferredCodec(rtcPtr, "H264");
            encoder = new ScreenEncoder(rtcPtr, w, h);
            encoder.start(projection);
            capturing = true;
            Log.i(TAG, "projection started " + w + "x" + h);
        } catch (Exception e) {
            Log.e(TAG, "startProjection failed", e);
        }
    }

    private synchronized JSONObject createOffer(String sdp, String codec, int mbps) throws Exception {
        if (rtcPtr == 0) {
            rtcPtr = NativeBridge.nativeCreate(this);
            NativeBridge.nativeSetPreferredCodec(rtcPtr, "H264");
        }
        int requested = Math.max(1, Math.min(20, mbps)) * 1_000_000;
        maxBitrateBps = requested;
        lastBitrateBps = requested;
        NativeBridge.nativeSetBitrateLimits(rtcPtr, 300_000, requested);
        if (encoder != null) {
            encoder.setBitrate(requested);
        }
        String[] ips = HostHttpServer.localIps().toArray(new String[0]);
        String answer = NativeBridge.nativeHandleOffer(rtcPtr, sdp, ips);
        if (answer == null) throw new IllegalStateException("SDP negotiation failed");
        return new JSONObject().put("sessionID", java.util.UUID.randomUUID().toString()).put("sdp", answer);
    }

    @Override public void onRequestKeyframe() {
        if (encoder != null) encoder.requestKeyframe();
    }

    @Override public void onTargetBitrate(int bitrateBps) {
        int clamped = Math.max(300_000, Math.min(maxBitrateBps, bitrateBps));
        if (lastBitrateBps > 0 && Math.abs(clamped - lastBitrateBps) < 50_000) return;
        lastBitrateBps = clamped;
        ScreenEncoder e = encoder;
        if (e != null) e.setBitrate(clamped);
    }

    @Override public void onInputData(byte[] data) {
        if (data == null || data.length == 0) return;
        inputExecutor.execute(() -> {
            if (data.length >= 6 && (data[0] & 0xff) <= 8) {
                TouchService ts = TouchService.instance;
                if (ts != null) ts.handleBinary(data);
            } else if (new String(data, StandardCharsets.UTF_8).contains("request-keyframe")) {
                onRequestKeyframe();
            }
        });
    }

    private void stopCapture() {
        capturing = false;
        if (encoder != null) { encoder.stop(); encoder = null; }
        if (rtcPtr != 0) { NativeBridge.nativeDestroy(rtcPtr); rtcPtr = 0; }
    }

    @Override public void onDestroy() {
        stopCapture();
        if (projection != null) projection.stop();
        if (httpServer != null) httpServer.stop();
        inputExecutor.shutdownNow();
        instance = null;
        super.onDestroy();
    }
}