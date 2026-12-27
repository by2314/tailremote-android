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

public class HostService extends Service implements NativeBridge.Callback {
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    private static final String TAG = "HostService";
    private MediaProjection projection;
    private ScreenEncoder encoder;
    private HostHttpServer httpServer;
    private long rtcPtr;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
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
            int maxDim = 1280;
            if (Math.max(w, h) > maxDim) {
                float scale = (float) maxDim / Math.max(w, h);
                w = Math.round(w * scale) & ~1;
                h = Math.round(h * scale) & ~1;
            }
            rtcPtr = NativeBridge.nativeCreate(this);
            if (rtcPtr == 0) throw new IllegalStateException("tailrtc_create failed");
            NativeBridge.nativeSetPreferredCodec(rtcPtr, "H264");
            encoder = new ScreenEncoder(rtcPtr, w, h);
            encoder.start(projection);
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
        NativeBridge.nativeSetBitrateLimits(rtcPtr, 500_000, Math.max(2, mbps) * 1_000_000);
        String[] ips = getHostIps();
        String answer = NativeBridge.nativeHandleOffer(rtcPtr, sdp, ips);
        if (answer == null) throw new IllegalStateException("SDP negotiation failed");
        return new JSONObject().put("sessionID", java.util.UUID.randomUUID().toString()).put("sdp", answer);
    }

    private static String[] getHostIps() {
        try {
            java.lang.reflect.Method m = HostHttpServer.class.getDeclaredMethod("localIps");
            m.setAccessible(true);
            @SuppressWarnings("unchecked") java.util.List<String> list = (java.util.List<String>) m.invoke(null);
            if (!list.isEmpty()) return list.toArray(new String[0]);
        } catch (Exception ignored) {}
        return new String[]{"127.0.0.1"};
    }

    @Override public void onRequestKeyframe() {
        if (encoder != null) encoder.requestKeyframe();
    }

    @Override public void onInputData(byte[] data) {
        TouchService ts = TouchService.instance;
        if (ts == null) return;
        if (data.length >= 6 && (data[0] & 0xff) <= 8) ts.handleBinary(data);
        else if (new String(data).contains("request-keyframe")) onRequestKeyframe();
    }

    private void stopCapture() {
        if (encoder != null) { encoder.stop(); encoder = null; }
        if (rtcPtr != 0) { NativeBridge.nativeDestroy(rtcPtr); rtcPtr = 0; }
    }

    @Override public void onDestroy() {
        stopCapture();
        if (projection != null) projection.stop();
        if (httpServer != null) httpServer.stop();
        super.onDestroy();
    }
}
