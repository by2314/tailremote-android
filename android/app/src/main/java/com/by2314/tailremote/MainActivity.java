package com.by2314.tailremote;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {
    private TextView status;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1002);
        }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(48, 120, 48, 48);
        root.setBackgroundColor(Color.rgb(9, 9, 11));

        TextView title = new TextView(this);
        title.setText("TailRemote Android");
        title.setTextSize(28);
        title.setTextColor(Color.WHITE);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(16);
        status.setTextColor(Color.rgb(200, 200, 210));
        status.setText("等待启动共享...\n另一台安卓设备浏览器打开后输入访问码即可连接");
        status.setPadding(0, 32, 0, 32);
        root.addView(status);

        Button start = new Button(this);
        start.setText("开始共享屏幕");
        start.setOnClickListener(v -> {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            startActivityForResult(mpm.createScreenCaptureIntent(), 1001);
        });
        root.addView(start);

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
            status.setText("共享已停止，点击“开始共享屏幕”重新启动");
        });
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(-2, -2);
        stopLp.setMargins(0, 24, 0, 0);
        stop.setLayoutParams(stopLp);
        root.addView(stop);

        TextView tip = new TextView(this);
        tip.setTextColor(Color.GRAY);
        tip.setTextSize(13);
        tip.setText("提示：两台设备处于同一局域网或 Tailscale 网络时延迟最低。\n触控注入需要开启上面的无障碍服务。\n访问码每次启动应用都会重新生成。");
        tip.setPadding(0, 40, 0, 0);
        root.addView(tip);
        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        if (HostService.isCapturing()) {
            showConnected();
        }
    }

    private void showConnected() {
        String code = HostService.accessCode();
        if (code == null) code = "------";
        String res = HostService.streamWidth() > 0
                ? HostService.streamWidth() + "x" + HostService.streamHeight()
                : "启动中";
        status.setText("共享已开始！分辨率：" + res + "\n"
                + "另一台安卓设备浏览器打开：\nhttp://" + HostHttpServer.localIp() + ":8080\n"
                + "访问码：" + code);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 1001 && resultCode == RESULT_OK && data != null) {
            Intent svc = new Intent(this, HostService.class);
            svc.putExtra(HostService.EXTRA_RESULT_CODE, resultCode);
            svc.putExtra(HostService.EXTRA_RESULT_DATA, data);
            startForegroundService(svc);
            status.postDelayed(this::showConnected, 500);
        }
    }
}