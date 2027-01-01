package com.by2314.tailremote;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public class MainActivity extends Activity {
    private TextView status;
    private Button toggleAuthBtn;
    private Button toggleHdBtn;
    private long lastFrames = -1;
    private long lastStatsTime = 0;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private String lastCopyText = "";
    private final Runnable refreshTask = new Runnable() {
        @Override public void run() {
            renderStatus();
            uiHandler.postDelayed(this, 2000);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1002);
        }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(48, 64, 48, 48);
        root.setBackgroundColor(Color.rgb(9, 9, 11));

        TextView title = new TextView(this);
        title.setText("TailRemote Android");
        title.setTextSize(28);
        title.setTextColor(Color.WHITE);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(16);
        status.setTextColor(Color.rgb(220, 220, 230));
        status.setPadding(0, 32, 0, 24);
        status.setTextIsSelectable(true);
        root.addView(status);

        Button start = new Button(this);
        start.setText("开始共享屏幕");
        start.setOnClickListener(v -> {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            startActivityForResult(mpm.createScreenCaptureIntent(), 1001);
        });
        root.addView(start);

        Button copyBtn = new Button(this);
        copyBtn.setText("复制连接地址");
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && !lastCopyText.isEmpty()) {
                cm.setPrimaryClip(ClipData.newPlainText("TailRemote", lastCopyText));
                Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(-2, -2);
        copyLp.setMargins(0, 20, 0, 0);
        copyBtn.setLayoutParams(copyLp);
        root.addView(copyBtn);

        toggleAuthBtn = new Button(this);
        toggleAuthBtn.setOnClickListener(v -> {
            HostHttpServer.authEnabled = !HostHttpServer.authEnabled;
            renderStatus();
        });
        LinearLayout.LayoutParams authLp = new LinearLayout.LayoutParams(-2, -2);
        authLp.setMargins(0, 20, 0, 0);
        toggleAuthBtn.setLayoutParams(authLp);
        root.addView(toggleAuthBtn);

        toggleHdBtn = new Button(this);
        toggleHdBtn.setOnClickListener(v -> {
            boolean nextHd = !HostService.hdMode;
            HostService.setHdMode(nextHd);
            // Restart encoder with new resolution if currently sharing
            HostService.applyResolutionMode();
            renderStatus();
        });
        LinearLayout.LayoutParams hdLp = new LinearLayout.LayoutParams(-2, -2);
        hdLp.setMargins(0, 20, 0, 0);
        toggleHdBtn.setLayoutParams(hdLp);
        root.addView(toggleHdBtn);

        Button a11y = new Button(this);
        a11y.setText("开启远程触控权限（无障碍）");
        a11y.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(0, 24, 0, 0);
        a11y.setLayoutParams(lp);
        root.addView(a11y);

        Button stop = new Button(this);
        stop.setText("停止共享");
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, HostService.class));
            status.postDelayed(this::renderStatus, 300);
        });
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(-2, -2);
        stopLp.setMargins(0, 24, 0, 0);
        stop.setLayoutParams(stopLp);
        root.addView(stop);

        TextView tip = new TextView(this);
        tip.setTextColor(Color.GRAY);
        tip.setTextSize(13);
        tip.setText("默认免输访问码，另一台设备浏览器打开上面任一地址即可连接。\n地址每 2 秒自动刷新：开启 Tailscale 后稍等 2 秒就会出现 100.x 开头的 Tailscale 地址。\n同一 Wi-Fi 优先用局域网地址，跨网络用 Tailscale 地址。\n远程触控需在无障碍设置里开启本应用服务。");
        tip.setPadding(0, 36, 0, 0);
        root.addView(tip);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
        renderStatus();
    }

    @Override protected void onResume() {
        super.onResume();
        renderStatus();
        uiHandler.removeCallbacks(refreshTask);
        uiHandler.postDelayed(refreshTask, 2000);
    }

    @Override protected void onPause() {
        uiHandler.removeCallbacks(refreshTask);
        super.onPause();
    }

    private String buildUrl(String ip, boolean withCode) {
        String base = "http://" + ip + ":8080/";
        String code = HostService.accessCode();
        if (withCode && code != null) return base + "?code=" + code;
        return base;
    }

    private void renderStatus() {
        if (status == null) return;
        boolean auth = HostHttpServer.authEnabled;
        toggleAuthBtn.setText(auth ? "访问码保护：已开启（点击关闭）" : "访问码保护：已关闭（点击开启）");
        toggleHdBtn.setText(HostService.hdMode ? "画质模式：高清 1080p（点击切到流畅 720p）" : "画质模式：流畅 720p（点击切到高清 1080p）");

        List<String> tsIps = HostHttpServer.tailscaleIps();
        List<String> lanIps = HostHttpServer.lanIps();
        String code = HostService.accessCode();

        StringBuilder sb = new StringBuilder();
        sb.append(HostService.isHttpRunning() ? "服务状态：8080 端口运行中" : "服务状态：未启动（请先点“开始共享屏幕”）");
        sb.append('\n');
        if (HostService.isCapturing() && HostService.streamWidth() > 0) {
            sb.append("推流分辨率：").append(HostService.streamWidth()).append('x').append(HostService.streamHeight()).append('\n');
        }
        String[] st = HostService.getStats();
        if (st != null && st.length >= 5) {
            try {
                int connected = Integer.parseInt(st[0]);
                long frames = Long.parseLong(st[3]);
                long now = System.currentTimeMillis();
                double fps = 0;
                if (lastFrames >= 0 && now > lastStatsTime && frames >= lastFrames) {
                    fps = (frames - lastFrames) * 1000.0 / (now - lastStatsTime);
                }
                lastFrames = frames;
                lastStatsTime = now;
                String rtt = st[1];
                double targetMbps = Long.parseLong(st[2]) / 1_000_000.0;
                sb.append("实时链路：").append(connected != 0 ? "已连接" : "未连接")
                  .append("  FPS: ").append(String.format(java.util.Locale.ROOT, "%.1f", fps))
                  .append("  延迟: ").append(rtt).append("ms")
                  .append("  码率: ").append(String.format(java.util.Locale.ROOT, "%.1f", targetMbps)).append("Mbps\n");
            } catch (Exception ignored) {}
        }

        if (!tsIps.isEmpty()) {
            sb.append("\nTailscale 地址（外网/异地用这条）：\n");
            for (String ip : tsIps) sb.append(buildUrl(ip, auth)).append('\n');
        } else {
            sb.append("\nTailscale 地址：未检测到（请确认本机 Tailscale 显示已连接）\n");
        }

        if (!lanIps.isEmpty()) {
            sb.append("\nWi-Fi 局域网地址（同一 Wi-Fi 更快）：\n");
            for (String ip : lanIps) sb.append(buildUrl(ip, auth)).append('\n');
        }

        if (auth && code != null) {
            sb.append("\n访问码（手动输码时用）：").append(code).append('\n');
        } else if (!auth) {
            sb.append("\n当前免输访问码，直接打开链接即可（注意网址要是 http:// 开头，不要变成 https://）。\n");
        }

        if (!tsIps.isEmpty()) lastCopyText = buildUrl(tsIps.get(0), auth);
        else if (!lanIps.isEmpty()) lastCopyText = buildUrl(lanIps.get(0), auth);
        else lastCopyText = "";

        status.setText(sb.toString());
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 1001 && resultCode == RESULT_OK && data != null) {
            Intent svc = new Intent(this, HostService.class);
            svc.putExtra(HostService.EXTRA_RESULT_CODE, resultCode);
            svc.putExtra(HostService.EXTRA_RESULT_DATA, data);
            startForegroundService(svc);
            status.postDelayed(this::renderStatus, 600);
        }
    }
}