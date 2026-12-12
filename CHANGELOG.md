# 更新记录

## v1.6
- 包名改为 `com.airlookclean.ys`
- 新图标（自适应图标 + 五档 mipmap）
- 修复冷启动白屏（自定义 AppTheme）

## v1.4
- 界面重做：状态胶囊、圆角取景框、幽灵按钮、折叠日志、设备卡片

## v1.3
- 修复「有帧但黑屏」：MjpegView 从 SurfaceView 改为 ImageView

## v1.2
- 控制通道改为 UDP 50000（照 so 反汇编重写帧格式）
- 连上后自动探测设备 IP（广播 → 网关 → 网段扫描）
- 补 `nativeCmdGetRemoteKey` 保活

## v1.1
- 取流改用原厂 `libmlcamera-2.5.so`
- 设备列表按 MAC 去重，连接即停扫
