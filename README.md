# QQBiliJump —— QQ 点击 Bilibili 分享直达 B 站 App

一个 **Xposed / LSPosed 模块**：在手机 QQ 里点击 Bilibili 视频分享链接或 B 站小程序卡片时，
若已安装官方 B 站 App，直接唤起 B 站 App 播放，不再停留 QQ 内置浏览器。

- 目标：QQ 8.x / 9.x（包名 `com.tencent.mobileqq`）
- 核心交付物：**单个自包含 Java 文件** `QQBiliJump.java`（所有 Hook 逻辑都在里面）

## 文件清单

| 文件 | 说明 |
| --- | --- |
| `QQBiliJump.java` | 模块本体（单文件，含全部拦截逻辑，即“独立目标文件”） |
| `AndroidManifest.xml` | 模块清单（含 xposedmodule 声明） |
| `assets/xposed_init` | Xposed 入口声明 |
| `build.bat` | Windows 一键打包脚本（纯 ASCII，产物 QQBiliJump.apk） |
| `res/values/strings.xml` | 应用名资源（LSPosed 界面显示 QQBiliJump） |
| `setup-jdk-env.ps1` | （本机已执行）免管理员写入用户级 JAVA_HOME |
| `README.md` | 本说明 |

> 本机已装好构建环境：OpenJDK 21.0.2（`C:\Users\Eg3dam1a\jdks\jdk-21.0.2`，JAVA_HOME 已写入用户环境变量）
> 与 Android SDK build-tools 34.0.0 + android-28（`C:\Users\Eg3dam1a\Android\Sdk`，ANDROID_HOME 已写入）。
> 新开一个终端后直接双击 `build.bat` 即可重新打包模块。

> ⚠️ **Android 14/15 必须用 JingMatrix/LSPatch v1.1+**（`phone-install/LSPatch-v1.1.jar`）：
> 官方 LSPatch 0.6 的「嵌套 APK」机制在 Android 15 上失效（ClassNotFoundException 闪退）。
> 打包命令：`java -jar LSPatch-v1.1.jar QQ.apk -m QQBiliJump.apk -o out -f`

## 最终实现（已在 QQ 9.3.50 + Android 15 上验证通过）

- **文本/网页链接**：Intent data 或 extras 含 `b23.tv` / `bilibili.com/video` → 直接拉起 B 站 App；
- **B 站小程序卡片**（QQ 9 的主要分享形态）：
  1. 识别 appid `1109937557` 的启动（AppBrandUI），但**不拦截**（bundle 里没有视频信息）；
  2. 小程序打开后通过 `evaluateJavascript`（WeixinJSBridge 回调）暴露 `bvid`；
  3. 模块捕获 `bvid` → 用官方深链 `bilibili://video/BVxxx` 拉起 B 站 App **直达播放**；
  4. hook `Activity.onResume` 捕获 AppBrandUI 实例并 `finish()` 关闭小程序界面（webview 的 context 是 Application，拿不到 Activity）。
- 兜底：深链失败时回退 `https://www.bilibili.com/video/BVxxx`；B 站 App 本体用显式组件
  `tv.danmaku.bili.MainActivityV2` 启动（部分 ROM 隐式 MAIN+LAUNCHER 解析失败）。

## 工作原理

两条互补的拦截路径（源码顶部注释有完整说明）：

1. **Intent 启动路径** —— Hook `Instrumentation.execStartActivity` 与
   `ContextWrapper.startActivity`：
   - Intent 的 data 直接是 B 站视频链接 → 把包名改成 B 站 App；
   - 链接藏在 extras 深层 Bundle（QQ 内置浏览器、小程序卡片）→ 另行拉起
     B 站 App，并把原链接替换为 `about:blank`，避免 QQ 再打开一遍。
2. **WebView 加载路径** —— Hook X5 WebView / 系统 WebView 的
   `loadUrl` 与 `WebViewClient.shouldOverrideUrlLoading`：
   QQ 内置浏览器、B 站小程序卡片（H5 渲染）最终都会走 WebView，命中即拉起
   B 站 App 并吞掉本次页面加载。

安全兜底：未安装 B 站 App、或 B 站 App 未声明支持该域名时**一律回退原行为**；
带重入保护与 2.5 秒去重；纯本地处理，不联网、不上报。

## 编译打包

前置条件（二选一；本机已满足，直接双击 build.bat 即可）：

- 直接双击 `build.bat`（需已安装 JDK 8+ 与 Android SDK build-tools；
  首次会提示放入 `XposedBridgeApi-82.jar`，可从
  https://github.com/rovo89/XposedBridge/releases 下载）；
- 或手动执行：

```bash
# 1. 编译
javac -encoding UTF-8 -source 1.8 -target 1.8 -cp XposedBridgeApi-82.jar -d build/classes QQBiliJump.java

# 2. 转 dex
d8 --release --output build/dex build/classes/com/example/qqbilijump/QQBiliJump.class

# 3. 打包（含 assets/xposed_init）
aapt package -f -M AndroidManifest.xml -A assets -I $ANDROID_HOME/platforms/android-28/android.jar -F build/unsigned.apk
aapt add build/unsigned.apk build/dex/classes.dex

# 4. 对齐 + 签名
zipalign -f 4 build/unsigned.apk build/aligned.apk
apksigner sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android --out QQBiliJump.apk build/aligned.apk
```

## 安装使用

1. 安装 `QQBiliJump.apk`（模块本身无需运行）；
2. 打开 **LSPosed** → 模块 → 勾选启用 QQBiliJump；
3. **作用域**勾选：QQ（`com.tencent.mobileqq`）—— 只作用于 QQ，不影响其他应用；
4. 重启手机或强制停止 QQ；
5. 在 LSPosed 日志中看到 `[QQBiliJump] hooked QQ` 即生效；
6. 在 QQ 里点一条 B 站分享（文本链接或小程序卡片）验证。

## 行为与限制（务必阅读）

- **只拦截视频/番剧播放页链接与 `b23.tv` 短链**；B 站动态、个人主页等链接不拦截
  （想放宽可在 `isBiliUrl()` 中修改匹配规则）。
- 纯文本的 `BVxxxx` 编号（不含 URL）在 QQ 里不是可点击链接，无法被本模块拦截；
  这是 QQ 客户端行为，非 Hook 能力问题。
- `b23.tv` 短链跳转依赖 B 站 App 自身声明支持该域名（官方 App 通常支持）；
  若不支持，模块会自动回退为原行为（QQ 浏览器打开），不会崩溃。
- QQ 版本升级若改变内部类名/包名，可能需要微调 Hook 点；包名 `com.tencent.mobileqq`
  在 8.x / 9.x 均不变。
- 小程序卡片若为原生渲染且不走 WebView，可能只拉起 App、卡片容器仍打开空白页，
  属正常降级表现。
- 日志中会记录命中的 URL；介意隐私可注释掉 `QQBiliJump.java` 中对应的
  `XposedBridge.log(...)` 行后重新编译。

## 免责声明（必读）

- 本项目仅用于**学习与技术研究**，请勿用于任何违反法律法规或腾讯用户协议的场景；
- 修改/重打包 QQ 可能被腾讯检测，存在**账号封禁风险**，使用后果自负；
- 本仓库**不包含任何 QQ 官方 APK 或修改版 QQ**。请在 Release 中下载模块
  `QQBiliJump.apk`，自行下载官方 QQ 后按上文步骤修补；
- 本模块与 QQ、哔哩哔哩均无任何关联，非官方产品。

## 仓库结构

| 路径 | 说明 |
| --- | --- |
| `QQBiliJump.java` | 模块源码（全部逻辑单文件） |
| `AndroidManifest.xml` + `assets/xposed_init` | Xposed 模块声明 |
| `res/` | 模块资源 |
| `build.bat` | Windows 一键打包脚本 |
| `XposedBridgeApi-82.jar` | 编译依赖（Apache-2.0，来自华为云 Maven 镜像） |
| `QQBiliJump.apk` | 编译好的模块本体（可直接安装使用） |

## 发布说明

- **GitHub Release 只发布模块** `QQBiliJump.apk`（约 20KB）与源码；
- 修补版 QQ（约 400MB，含腾讯版权代码）**禁止公开发布**，仅供个人使用；
- 模块使用 MIT 协议，欢迎 fork。

## 常见问题

**Q：没反应？**
A：先确认 LSPosed 日志有 `hooked QQ`；再确认 B 站 App 已安装；最后确认链接是
`b23.tv` 或 `bilibili.com/video/...` 形式。

**Q：点了链接 B 站 App 没弹出来，QQ 浏览器还是开了？**
A：多为 QQ 新版改了跳转链路。可把 LSPosed 日志中 QQ 相关行贴出来，按新类名补一个
Hook 点（或放宽 `isBiliUrl` 匹配范围）。

**Q：不想用 Xposed，能做成免 root 的吗？**
A：可以改用 LSPatch 修补 QQ 后注入本模块（同样需要 `QQBiliJump.java` 的 dex），
或改用无障碍脚本方案；原理相同，但维护成本更高。
