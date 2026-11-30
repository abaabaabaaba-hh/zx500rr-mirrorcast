# ZX500RR MirrorCast — 张雪 500RR 安卓投屏

把**安卓手机屏幕**实时投到张雪机车 500RR（双摇臂/单摇臂，2025/2026 款）的 5 寸 TFT 仪表上。开高德骑行导航、任选 App，画面上仪表。

## 特性

- **零硬件**：只用官方「手机互联」提供的 Wi-Fi + 亿连（Erya）协议，不改装不拆车
- **纯平台 API**：无第三方依赖、无 root、Android 8.0+（minSdk 26）
- **录屏投屏**：MediaProjection 录屏 + JPEG 编码，仪表上显示手机真实画面
- **自适应**：按仪表协商返回的真实分辨率自动适配（约 800×416 视频区）

## 使用

1. 仪表进「手机互联」页，手机连 `ZXMOTO-xxxxxx` Wi-Fi 热点
2. 打开 App，确认仪表地址（自动填网关，通常 `192.168.21.1`）
3. 点「开始投屏」→ 允许录屏
4. 回到桌面打开高德（提前下好离线地图，仪表热点无外网）

iPhone 用户请用 [CarWithin](https://github.com/xmz28/CarWithin)（iOS 完整 CarPlay，含 500RR 适配）。

## 说明

- 协议规格（TCP 11111 视频 / 11113 控制、`AA BB CC` 帧格式、`fn=4/5/7`、`EY` 控制帧）参考
  [xmz28/CarWithin](https://github.com/xmz28/CarWithin)（AGPL-3.0）ZX-MOTO 分支公开实现与
  [Issue #89](https://github.com/xmz28/CarWithin/issues/89) 车主实测，本项目按 AGPL-3.0 发布。
- 仪表不回传触控：仪表端仅显示，操作在手机上完成。骑行中请勿操作手机。
- 车机固件升级可能改变协议，届时需更新适配。

## 构建

```bash
gradle assembleRelease   # JDK 17 + Android SDK 34
```

> AI生成
