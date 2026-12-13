# AirLookClean

一款 WiFi 内窥镜 / 可视采耳设备的第三方客户端。

这类设备自带 App 里真正干活的部分其实很少：BLE 找到设备 → 连上设备热点 → 取 MJPEG 画面 → 拍照/录像/改分辨率/重启。剩下的绝大部分是广告 SDK、统计上报和自更新下载。这个工程把界面和连接逻辑重写成干净的 Java，取流复用设备配套的闭源取流库（本仓库不分发），没有任何广告、统计、上报、下载安装逻辑。

- 包名：`com.airlookclean.ys`
- minSdk 24 / targetSdk 34
- 只打 arm64-v8a + armeabi-v7a
- 不依赖 Gradle、AndroidX，`build.sh` 一把梭

## 授权 / Licensing

本仓库**只包含本项目自己写的代码**，按 [MIT](LICENSE) 授权：可以随便用、改、商用，保留版权声明即可。

本仓库**不包含任何第三方二进制**。取流依赖一个闭源的 `libmlcamera-2.5.so`，请在你合法持有、且仅用于自己设备的前提下自行准备，放到 `app/src/main/jniLibs/` 下（见「编译」）。该库不在本仓库内，也不在 MIT 授权范围内，其权利归其各自权利人所有。

## 功能

| 功能 | 说明 |
| --- | --- |
| 设备发现 | BLE 扫描，从广播数据里解析热点 BSSID |
| 连接 | `WifiNetworkSpecifier(SSID + BSSID)`，失败自动降级「仅 BSSID → 仅 SSID」 |
| 取流 | 闭源取流库：`nativeCreateCamera` → `nativeStartPreviewOpcom(7060, 8032)` → `nativeGetVideoFormat` → `nativeGetFrameBuffer` |
| 显示 | ImageView + CENTER_CROP，只提交最新帧 |
| 拍照 | 原始 JPEG 落盘到 `Pictures/AirLookClean` |
| 录像 | Bitmap 送 MediaCodec 编 H.264 写 MP4，存 `Movies/AirLookClean` |
| 设备控制 | UDP 50000 私有协议：改分辨率 / 重启 / 读电量 |
| 保活 | 每 200ms `nativeCmdGetRemoteKey(ip)` 轮询一次 |

## 设备控制协议（从取流库反汇编得到）

控制通道**不是 TCP**，是 UDP 到 `设备IP:50000`，一包固定 1024 字节：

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
│   ├── com/airlookclean/ys/          # 本项目代码（MIT）
│   │   ├── MainActivity.java         # 主界面、状态机、日志
│   │   ├── DeviceFinder.java         # BLE 扫描 + 前置检查
│   │   ├── WifiConnector.java        # requestNetwork 三档重试
│   │   ├── NativePreview.java        # 取流循环
│   │   ├── MjpegView.java            # 画面显示
│   │   ├── DeviceControl.java        # UDP 50000 控制通道
│   │   ├── PhotoSaver.java           # 存照片
│   │   ├── Mp4Recorder.java          # 录 MP4
│   │   ├── RtspMjpegClient.java      # 兜底
│   │   ├── TcpJpegClient.java        # 兜底
│   │   └── MjpegStream.java          # 兜底调度
│   └── com/wifiview/nativelibs/      # 取流库的 JNI 声明（包名/类名不能改）
│       ├── NativeLibs.java
│       ├── StreamSelf.java
│       ├── YUVHead.java
│       ├── SSIDInfo.java
│       └── ToothCleanLed.java
├── jniLibs/                          # 构建时放入，仓库不含二进制
└── res/                              # 布局、颜色、drawable、图标
```

`com.wifiview.nativelibs` 这个包名、类名、方法名不能改：取流库用的是静态 JNI 注册（导出符号 `Java_com_wifiview_nativelibs_NativeLibs_xxx`），改一个字就 `UnsatisfiedLinkError`。

### 运行时不内置库的版本

`BUNDLE_LIBS=0` 构建出的 APK 里一个 `.so` 都没有（约 290 KB），适合不打算再分发二进制、只给自己用的场景：

```bash
BUNDLE_LIBS=0 VERSION_CODE=9 VERSION_NAME=1.7-nolib OUT_APK=AirLookClean-nolib.apk ./build.sh
```

这种包首次启动会自己找库：

1. 用 `PackageManager` 查设备上是否装着那个原版 App（清单里只声明了这一个包名，不用 `QUERY_ALL_PACKAGES`）；
2. 从它的 `sourceDir`、`publicSourceDir` 和 `splitSourceDirs`（ABI 分包时 so 可能在 `split_config.<abi>.apk` 里）逐个当 zip 打开；
3. 按 `Build.SUPPORTED_ABIS` 优先取 `lib/<abi>/libmlcamera-2.5.so`，解到 `filesDir`；
4. `System.load(绝对路径)` 加载，之后流程和内置版完全一样。

自动找不到时（比如原版已经卸载），点界面上的 **设备 → 导入取流库 (.so / APK)**，选一个 `.so` 或整个 APK 都行。整个过程只读本机文件，不上传、不联网。

## 编译

需要 JDK 17 + Android SDK（platform 34、build-tools 34.0.0），以及你自己合法持有的那份取流库：

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk

# 方式一：自己把 so 放进 jniLibs/
#   app/src/main/jniLibs/arm64-v8a/libmlcamera-2.5.so
#   app/src/main/jniLibs/armeabi-v7a/libmlcamera-2.5.so
./build.sh

# 方式二：从本机已有的安装包里解出来
./tools/extract-libs.sh /path/to/app.apk
./build.sh

# 方式三：环境变量指定安装包，build.sh 自动提取
AIRLOOK_APK=/path/to/app.apk ./build.sh
```

产物 `AirLookClean.apk`。第一次构建会自动生成 `debug.keystore` 并签名。

## 踩过的坑

- `nativeStartPreviewOpcom` 端口参数是 `(7060, 8032)`，顺序别反。
- 设备 IP 不一定是 `192.168.0.10`。连上热点后先 `nativeCmdSendBroadcastGetIp()` 广播探测，再退到网关、网段扫描。
- 取流和控制都是 UDP，8032/7060 不监听 TCP，别用 TCP 去试。
- 画面千万别用 SurfaceView + `lockCanvas()`：在 ScrollView 里部分机型拿不到有效 Surface，症状是「帧收到了、录像能录、屏幕全黑」。
- `nativeGetYUVHead` 在 arm64 的库里没有导出，别调。

## 免责

仅供个人学习、研究与自用设备维护。因使用本工程造成的任何设备问题自行承担。
