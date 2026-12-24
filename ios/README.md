# 快捷短语 iOS 版

Swift + WKWebView 原生壳，界面与功能复用 Android 版同一份
`app/assets/index.html`（工程直接引用 `../app/assets/index.html` 作为资源，
不复制文件，改一处两端同步）。Bundle ID `com.supercopy.app`，
应用名「快捷短语」，版本与 Android 对齐（当前 1.0.7 / build 16），
最低 iOS 15。

## 工程结构

```
ios/
  QuickPhrases.xcodeproj/   手写工程文件（含共享 scheme，可直接 xcodebuild）
  QuickPhrases/
    AppDelegate.swift       入口
    ViewController.swift    WKWebView + Android 桥等价实现
    Info.plist              显示名、相册保存权限说明等
    Assets.xcassets/        AppIcon 占位（暂无图标图，后续补 1024 图）
```

## 桥功能覆盖（window.Android.*）

页面 JS 调用与 Android 完全一致，注入垫片转发到原生：

| 功能 | iOS 实现 | 差异 |
| --- | --- | --- |
| copy 复制 | UIPasteboard | 无 |
| paste 粘贴 | UIPasteboard 异步回填 | 首次点「从剪贴板粘贴」若为空再点一次；系统可能弹粘贴提示 |
| openUrl 企业页外链 | 系统浏览器打开 | 无 |
| 照片选择（多选） | 页面 file input → WKWebView 原生照片选择器 | 无 |
| saveImage 保存到相册 | PHPhotoLibrary（仅添加权限） | 存到系统相册，无「快捷短语」相册分类 |
| exportBackup 导出备份 | 系统分享面板（存到「文件」/隔空投送/发微信等） | Android 是选位置保存，iOS 走分享 |
| importBackup 导入恢复 | 系统文件选择器选 JSON | 备份格式与 Android 完全相同，可互导迁移 |
| vibrate 震动 | 轻触反馈 | 无 |
| exitApp 退出 | 无操作 | iOS 不允许 App 主动退出，确认框关闭即可 |
| 返回手势 | 无系统返回键 | 靠页面内关闭按钮；展开/弹窗状态不拦截手势 |
| 数据存储 | localStorage 持久化 + 原生定时快照到 Documents 兜底恢复 | 与 Android/空间版不互通，用导出备份迁移 |

## 构建

本机需 macOS + Xcode：

```bash
xcodebuild -project ios/QuickPhrases.xcodeproj -scheme QuickPhrases \
  -configuration Release -sdk iphoneos \
  CODE_SIGNING_ALLOWED=NO -derivedDataPath build build
```

或用 GitHub Actions：把 `workflow/quick-phrases-ios.yml` 复制到
`.github/workflows/quick-phrases-ios.yml` 提交，macOS runner 会做
模拟器构建验证 + 真机未签名构建，产出
`quick-phrases-ios-<版本>-unsigned.ipa` 作为 artifact 下载。

## 安装（重要：未签名包不能直接装真机）

iOS 不像 Android 能直接装安装包，未签名 IPA 点开装不了。可选途径：

1. **Xcode 直装（免费）**：Mac 上用 Xcode 打开工程，登录自己的 Apple ID，
   选 Personal Team 签名，连 iPhone 运行。免费签名 7 天过期需重装。
2. **AltStore / SideStore 自签（免费）**：用自己的 Apple ID 给未签名 IPA
   签名安装，同样 7 天需续签（AltStore 可自动续）。
3. **Apple 开发者账号（99 美元/年）**：正式签名走 TestFlight 分发，
   或上架 App Store，他人才能直接安装。

## 数据迁移

iOS 版数据存在本机，与 Android 版、空间版不互通。迁移方法：
旧设备「符号页 ⋮ → 导出备份」得到 JSON 文件，传到 iPhone 后在
iOS 版「符号页 ⋮ → 导入恢复」选该文件即可（格式三端兼容，
含照片）。反向同理。
