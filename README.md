# AirLookClean

WiFi 内窥镜（原版包名 `com.air.airlook`，AIR-Look 5.3，深圳市模联科技）的**去广告重写版**。

原版真功能只有一件事：BLE 找到设备 → 连上设备热点 → 从设备取 MJPEG 画面 → 拍照/录像/改分辨率/重启。剩下 80% 的代码是广告 SDK（穿山甲、优量汇、快手、百度、爱奇艺、TopOn、AdMob、Facebook……），还带 `REQUEST_INSTALL_PACKAGES` 静默下广告安装包。

这个工程把界面和连接逻辑重写成干净的 Java，**取流直接复用原厂 `libmlcamera-2.5.so`**，不猜协议、不重写解码。没有任何广告、统计、上报、下载安装逻辑。

- 包名：`com.airlookclean.ys`
- minSdk 24 / targetSdk 34
- 只打 arm64-v8a + armeabi-v7a
- 不依赖 Gradle、AndroidX，`build.sh` 一把梭

## 授权 / Licensing

本仓库**只包含我自己写的代码**，按 [MIT](LICENSE) 授权，可以随便用、改、商用，保留版权声明即可。

原厂 `libmlcamera-2.5.so` **不在本仓库内，也不在 MIT 授权范围内**。它的版权归深圳市模联科技有限公司所有，仓库里只留了一个从你自己的原版 APK 里提取它的脚本（`tools/extract-libs.sh`），仅为在你自己的设备上做互操作与学习研究使用，请勿商用或二次分发。原版 APK、图标、界面设计同样归原厂所有。

## 功能

| 功能 | 说明 |
| --- | --- |
| 设备发现 | BLE 扫描，照原版解析广播里的热点 BSSID（`hex.split("ff")[1].substring(8,20)` 插冒号） |
| 连接 | `WifiNetworkSpecifier(SSID + BSSID)`，失败自动降级「仅 BSSID → 仅 SSID」 |
| 取流 | 原厂 so：`nativeCreateCamera` → `nativeStartPreviewOpcom(7060, 8032)` → `nativeGetVideoFormat` → `nativeGetFrameBuffer` |
| 显示 | ImageView + CENTER_CROP，只提交最新帧 |
| 拍照 | 原始 JPEG 落盘到 `Pictures/AirLookClean` |
| 录像 | Bitmap 送 MediaCodec 编 H.264 写 MP4，存 `Movies/AirLookClean` |
| 设备控制 | UDP 50000 私有协议：改分辨率 / 重启 / 读电量 |
| 保活 | 每 200ms `nativeCmdGetRemoteKey(ip)`，照原版 `startRunKeyThread1()` |

## 设备控制协议（反汇编 `sendReboot` / `sendChangeResolution` 得到）

原版控制**不是 TCP**，是 UDP 到 `设备IP:50000`，一包固定 1024 字节：

```
[0..5]   "SETCMD"
[6..9]   seq，小端
[10]     cmd
[11]     0x00
[12..13] payload 长度，小端
[14..]   payload
其余补 0
```

回包同样 1024 字节，前 6 字节 `"RETCMD"`，`[10]` 回显 cmd，`[12..13]` 是长度（小端），`[14..]` 是 payload。

| cmd | 含义 | payload |
| --- | --- | --- |
| 2 | 改密码 | ASCII 明文 |
| 4 | 重启 | 无 |
| 8 | 改分辨率 | `width(u16 LE) + height(u16 LE) + fmt(u8)`，MJPEG = 1 |

电量也可以直接 `nativeCmdGetBattery2(ip)`，返回 `[状态, 百分比]`。

## 目录

```
app/src/main/
├── AndroidManifest.xml
├── java/
│   ├── com/airlookclean/ys/          # 重写部分（MIT）
│   │   ├── MainActivity.java         # 主界面、状态机、日志
│   │   ├── DeviceFinder.java         # BLE 扫描 + 前置检查
│   │   ├── WifiConnector.java        # requestNetwork 三档重试
│   │   ├── NativePreview.java        # 原厂 so 取流循环
│   │   ├── MjpegView.java            # 画面显示
│   │   ├── DeviceControl.java        # UDP 50000 控制通道
│   │   ├── PhotoSaver.java           # 存照片
│   │   ├── Mp4Recorder.java          # 录 MP4
│   │   ├── RtspMjpegClient.java      # 兜底
│   │   ├── TcpJpegClient.java        # 兜底
│   │   └── MjpegStream.java          # 兜底调度
│   └── com/wifiview/nativelibs/      # 原厂 so 的 Java 声明（包名/类名不能改！）
│       ├── NativeLibs.java
│       ├── StreamSelf.java
│       ├── YUVHead.java
│       ├── SSIDInfo.java
│       └── ToothCleanLed.java
├── jniLibs/                          # 构建时生成，仓库不含 so
└── res/                              # 布局、颜色、drawable、图标
```

`com.wifiview.nativelibs` 这个包名、类名、方法名必须和原版完全一致：so 用的是静态 JNI 注册（导出符号 `Java_com_wifiview_nativelibs_NativeLibs_xxx`），改一个字就 `UnsatisfiedLinkError`。

## 编译

需要 JDK 17 + Android SDK（platform 34、build-tools 34.0.0），以及一份原版 AIR-Look 的 APK（用来提取 so）：

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk

# 方式一：放到默认位置，build.sh 自动提取
mkdir -p .local && cp /path/to/base.apk .local/base.apk
./build.sh

# 方式二：手动指定
./tools/extract-libs.sh /path/to/base.apk
./build.sh

# 方式三：环境变量
AIRLOOK_APK=/path/to/base.apk ./build.sh
```

产物 `AirLookClean.apk`。第一次构建会自动生成 `debug.keystore` 并签名。

## 踩过的坑

- `nativeStartPreviewOpcom` 端口参数是 `(7060, 8032)`，顺序别反。
- 设备 IP 不一定是 `192.168.0.10`。连上热点后先 `nativeCmdSendBroadcastGetIp()` 广播探测，再退到网关、网段扫描。
- 取流全是 UDP，8032/7060 不监听 TCP，别用 TCP 去试。
- 画面千万别用 SurfaceView + `lockCanvas()`：在 ScrollView 里部分机型拿不到有效 Surface，症状是「帧收到了、录像能录、屏幕全黑」。
- `nativeGetYUVHead` 在 arm64 的 so 里没有导出，别调。

## 免责

仅供个人学习、研究与自用设备维护。因使用本工程造成的任何设备问题自行承担。
