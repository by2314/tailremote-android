# TailRemote Android

仅支持 Android 的远程控制分支：两台 Android 设备之间通过 WebRTC / UDP P2P 直连远程查看与触控。

## 特点

- Android 宿主端：使用 `MediaProjection` + `MediaCodec` 低延迟抓屏编码，**优先 H.265（HEVC）硬编**（同带宽画质更高），不支持时自动回退 H.264。
- P2P 传输：复用 `tailrtc`（ICE / DTLS-SRTP / SCTP DataChannel，Mbed TLS 加密）。
- 低延迟：优先局域网或 Tailscale 直连；采用官方 TailVision 式“降码率立即生效、升码率需持续 250ms 证据并按 250 kbps 步进”策略与 video_budget.h 运动期 80% 码率预算；TailRTC playout-delay 内建生效。
- 实时模式切换：支持 /api/sessions/<id>/stream 不中断连接切换省流/自动码率上限。
- 远程触控：通过无障碍服务注入点击、**连续实时拖动**（分段 `continueStroke` 衔接）、滑动滚轮、返回/主页/回车/退格，以及查看端输入法文字输入（`ACTION_SET_TEXT`）。
- 断线重连：每次连接建立独立 `tailrtc` 会话，查看端刷新页面或自动重连不会报 500。
- 内置网页查看端：另一台 Android 设备用浏览器即可连接，也可部署为原生查看端入口。
- 访问码鉴权：每次启动应用随机生成 6 位访问码，所有 API 需通过 `/api/auth` 换取 HttpOnly Cookie 后才能访问。

## 构建

需要 JDK 21、Android SDK 34（Build Tools 37.0.0）、NDK 27.0.12077973 与 CMake 3.22.1。

```bash
cd android
./gradlew :app:assembleDebug
```

产物位于 `android/app/build/outputs/apk/debug/app-debug.apk`。

## 使用

1. 在被控 Android 设备安装并打开应用，点击“开始共享屏幕”并授权（Android 13+ 会请求通知权限）。
2. 如需对方远程触控，点击“开启远程触控权限（无障碍）”并启用对应服务。
3. 应用界面会显示当前局域网地址与 6 位访问码；另一台 Android 设备连接同一局域网（或同一 Tailscale 网络），浏览器打开 `http://<设备IP>:8080`，在 6 格输入框中输入访问码即可连接。
4. 停止共享可点击“停止共享”，访问码会在下次打开应用时重新生成。连续输错访问码会触发 1 分钟限流（429）。

## 许可证

本项目基于 AGPL-3.0 开源。第三方组件许可证见 `THIRD_PARTY_LICENSES.md`。