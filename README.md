# LanCam · 局域网摄像头

基于 Android Camera2 + MediaCodec 的局域网实时摄像头应用。手机作为摄像头服务端，电脑/手机浏览器通过网页控制台实时查看、控制闪光灯、录像回放，并可通过 RTSP 地址接入 VLC 等播放器。

## 功能

- **实时预览**：浏览器 H.264 硬解码（MSE，约 30fps），失败时回退 MJPEG
- **多档位**：720P / 1080P / 4K / 1080P 60fps / 1080P 120fps
- **网页控制台**：推流开关、闪光灯、录像/暂停/停止、9 宫格回放与删除、手动调焦、缩放/全屏
- **设备控制**：锁屏、点亮、解锁并打开 App、退到后台
- **后台运行**：前台服务 + WakeLock，锁屏/合盖后仍可推流与开闪光灯
- **RTSP 推流**：`rtsp://<手机IP>:8554/cam`
- **悬浮窗**：Android 悬浮权限下，在主界面显示可拖动/缩放的实时预览

## 目录结构

```
.
├── app/
│   ├── build.gradle
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/index.html          # 网页控制台
│       ├── java/com/zflip/lancam/
│       │   ├── MainActivity.java      # UI 与相机控制
│       │   ├── CamService.java        # 前台服务
│       │   ├── FrameGate.java         # 双路预览分发
│       │   ├── FloatWindow.java       # 悬浮窗
│       │   ├── Fmp4Muxer.java         # H.264 → fMP4
│       │   ├── WebServer.java         # HTTP 控制台与 API
│       │   ├── RtspServer.java        # RTSP/RTP 服务
│       │   ├── MjpegSource.java
│       │   ├── Recorder.java / RecordingStore.java
│       │   └── AdminReceiver.java
│       └── res/xml/device_admin.xml
├── build.gradle
├── settings.gradle
└── gradle.properties
```

## 构建

需要 Android Studio / JDK 17+ 与 Android SDK（compileSdk 36）：

```bash
gradle assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

## 使用

1. 手机与观看端连接同一 WiFi
2. 安装 APK，打开 App 并授权相机、悬浮窗、设备管理器（锁屏功能需要）
3. 浏览器访问 App 显示的 `http://<手机IP>:8080`
4. 录像保存于手机公共目录 `Movies/LanCam`

## 说明

本项目为局域网工具，所有数据仅在本地网络传输，不经过任何外部服务器。
