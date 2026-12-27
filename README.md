# TailRemote Android

仅支持 Android 的远程控制分支：两台 Android 设备之间通过 WebRTC / UDP P2P 直连远程查看与触控。

## 特点

- Android 宿主端：使用 `MediaProjection` + `MediaCodec` 低延迟 H.264 抓屏编码。
- P2P 传输：复用 `tailrtc`（ICE / DTLS-SRTP / SCTP DataChannel，Mbed TLS 加密）。
- 低延迟：优先局域网或 Tailscale 直连，支持码率自适应与关键帧请求。
- 远程触控：通过无障碍服务注入点击、滑动与基础按键操作。
- 内置网页查看端：另一台 Android 设备用浏览器即可连接，也可部署为原生查看端入口。

## 构建

需要 JDK 21、Android SDK 34（Build Tools 37.0.0）、NDK 27.0.12077973 与 CMake 3.22.1。

```bash
cd android
./gradlew :app:assembleDebug
```

产物位于 `android/app/build/outputs/apk/debug/app-debug.apk`。

## 使用

1. 在被控 Android 设备安装并打开应用，点击“开始共享屏幕”并授权。
2. 如需对方远程触控，点击“开启远程触控权限（无障碍）”并启用对应服务。
3. 另一台 Android 设备连接同一局域网（或同一 Tailscale 网络），浏览器打开应用界面显示的 `http://<设备IP>:8080`。

## 许可证

本项目基于 AGPL-3.0 开源。第三方组件许可证见 `THIRD_PARTY_LICENSES.md`。
