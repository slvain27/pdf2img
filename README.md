# PDF 转图片（Android）

把 PDF 逐页渲染成图片，存到你指定的文件夹。单页、多页、批量都支持。

一个功能、一屏界面的小工具，无第三方渲染库，装完包体约 4.3 MB。

## 功能

- 选 PDF，支持一次多选批量处理
- 每个 PDF 逐页导出，文件名形如 `原文件名-01.jpg`
- **保存位置两种模式**：
  - **下载文件夹（默认）**：直接写入 `Download/PDFImages`，Android 10+ 不需要任何存储权限，也不受 SAF 不能选 Download 根目录的限制
  - **自选文件夹**：SAF 授权任意目录，授权一次后持久记住
- 清晰度 150 / 200 / 300 DPI（默认 200）
- 格式 JPG / PNG（默认 JPG）
- 进度条 + 当前文件提示，可中途取消
- 转换期间保持屏幕常亮
- **可从文件管理器「打开方式」或分享面板直接接收 PDF**：自动填入文件列表，不用再手动添加

## 技术要点

| 项 | 做法 |
|---|---|
| 渲染 | 系统自带 `android.graphics.pdf.PdfRenderer`，零第三方依赖 |
| 写盘（默认） | `MediaStore.Downloads` 写入 `Download/PDFImages`（Android 10+ 免权限）；Android 9 及以下用文件 API + `WRITE_EXTERNAL_STORAGE` |
| 写盘（自选） | SAF（`ACTION_OPEN_DOCUMENT_TREE`）+ `takePersistableUriPermission` 持久化授权 |
| 接收 PDF | `ACTION_VIEW`（`application/pdf` + `.pdf` 后缀兜底）+ `ACTION_SEND` |
| 架构 | 单 Activity + 后台线程导出，不引入 MVVM |
| 兼容 | minSdk 26 / targetSdk 34，Java 17 |
| 依赖 | 仅 appcompat + material |

工程只有两个 Java 类：

- `MainActivity.java` — 界面、选文件、选目录、进度与取消
- `PdfExporter.java` — 逐页渲染与写盘，含大页面尺寸上限保护

## 构建

需要 JDK 17、Android SDK Platform 34、Build-Tools 34.0.0、Gradle 8.7。

```bash
# local.properties 里写本机 SDK 路径
echo 'sdk.dir=/path/to/Android/Sdk' > local.properties

./gradlew assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`

### 签名

签名信息不写进仓库。release 构建会依次从以下位置读取，**都拿不到时输出未签名 APK**（仍可编译）：

1. `local.properties` 里的 `keystore.file` / `keystore.storePassword` / `keystore.keyAlias` / `keystore.keyPassword`
2. 环境变量 `KEYSTORE_FILE` / `KEYSTORE_STORE_PASSWORD` / `KEYSTORE_KEY_PASSWORD`

```properties
# local.properties（已在 .gitignore 中）
keystore.file=keystore/pdf2img.jks
keystore.storePassword=******
keystore.keyAlias=pdf2img
keystore.keyPassword=******
```

## 已知限制

- **自选文件夹模式下，Android 11 起系统不允许直接授权 `Download` 根目录**，选择时会提示“无法使用此文件夹”。可在里层新建子文件夹再选；或者直接用默认的「下载文件夹」模式。
- **下载文件夹模式**下，重复转换会覆盖本应用之前写出的同名文件；如果同名文件是其他应用创建的（例如 v1.3 通过 SAF 写出的旧文件），系统会自动改名为 `名字 (1).jpg`。
- **从外部「打开方式」传入时**，现代文件管理器传的是 `content://`（可读）。个别老文件管理器只传 `file://` 路径，Android 11+ 分区存储不允许按路径读取其他应用的文件，会提示无法读取；此时改用系统文件管理器的「打开方式」即可。
- 转换在前台进行，切到后台会暂停；自用场景没有为此引入前台服务。
- 大页面按 6000px 上限兜底，避免 300 DPI 的 A4 撑爆内存。

## 权限

- 无危险权限（Android 10+）。
- `WRITE_EXTERNAL_STORAGE` 仅声明 `maxSdkVersion="28"`，只在 Android 9 及以下写下载文件夹时请求。

## 图标

`design/` 下是图标的矢量源文件，`ic_launcher_foreground.xml` 由它生成：

- `pdf_to_image_icon.svg` — 原始构图（文档 → 箭头 → 图片）
- `pdf_to_image_icon_round.svg` — 圆润版，实际使用

自适应图标画布 108dp，桌面只显示中间 72dp，内容宽度定在 64dp（占可见区 89%）。
