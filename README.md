# 日记 (Diary)

一个手机端单文件日记应用：纯 HTML 页面 + 轻量 Android WebView 壳。

## 功能

- 写日记、编辑、自动保存（localStorage）
- 修改日期（可补录昨天/更早的日记）
- 导出 Markdown（复制全文 / 下载 .md）
- 导入 Markdown（文件选择器 + 粘贴文本导入，支持旧版「导出 Markdown」格式）
- 选择存储位置（Android SAF），每写/改一篇日记自动同步一个 `.md` 文件（标题 + 日期 + 正文）
- 删除同步
- 检查更新：启动时静默检查 + 「我的」页面手动检查；在 App 内下载并调用系统安装器

> 版本号规则：加新功能升第二段（1.3 → 1.4）；只做体验优化/修 bug 升第三段（1.3 → 1.3.1）。

> 说明：应用界面为中文，但仓库内文件名、脚本路径统一使用英文（如 `diary.html`、`diary.apk`），避免跨平台中文路径问题。

## 目录

```
diary.html             页面源码（与 apk/assets/index.html 保持一致）
apk/
  AndroidManifest.xml
  src/                 Java 源码（WebView 壳 + 原生桥接）
  assets/index.html    打包进 APK 的页面
  res/                 图标、主题、字符串
  tools/               构建/签名脚本
```

## 构建

需要 JDK 17、Android SDK（build-tools 36.0.0、platform android-37.0）。

```powershell
# 1. 资源编译 / 链接 / javac / d8 产出未签名 APK（详见 apk/tools 下的构建流程）
# 2. 签名（固定密钥，需先按下面生成一次）
apk\tools\sign.ps1
```

签名密钥固定：`apk/tools/signing/diary-sign.jks`。
**这个文件不入库，也不要删除**——覆盖安装必须用同一个密钥签名。
口令不再写在脚本里：通过环境变量 `DIARY_KS_PASS`，或本地文件 `apk/tools/signing/password.txt` 提供。

## 下载

最新版见 Release 页面：<https://github.com/liry928/diary-app/releases/latest>

## License

MIT（待定）
