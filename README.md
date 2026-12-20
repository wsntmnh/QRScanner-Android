# 车架号识别（安卓版）

iOS 版「车架号识别」(QRScanner 2.10.16) 的安卓移植，功能对照见 FEATURE-PARITY.md。

- 包名：com.shidongliang.qrscanner
- 版本：1.0.0
- 最低系统：Android 8.0（API 26）
- 技术：Kotlin + Jetpack Compose + CameraX + ML Kit（条码/文字识别，离线）
- 备份：.qrbackup 加密格式与 iOS 版互通（AES-GCM + PBKDF2-HMAC-SHA256 10 万次）

构建：GitHub Actions workflow `build-apk.yml`，产物为 debug 签名 APK，可直接安装。
