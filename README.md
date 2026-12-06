# TVWeb

一个基于 Android WebView 的电视直播客户端。它加载央视频的 TV 直播页，把网页里的播放器“全屏化”，并补上遥控器 / 键盘 / 触屏操作：换台、清晰度切换、频道列表、节目单（EPG）、断流自动切线路与重连。

零第三方依赖，全部用 Android 框架类（`WebView` / `ListView` / `Handler`）实现，界面代码生成，无 XML 布局。

## 功能

- **全屏播放**：`assets/inject.js` 注入页面，隐藏网页其余元素，只保留视频并铺满全屏。
- **换台**：上 / 下（或频道 +/−）切换频道；触屏上下滑动也可换台。
- **清晰度切换**：左右键在 `1080P / 720P / 540P` 间切换，选择会被记住，下次打开沿用。
- **频道列表**：OK / ENTER / MENU 打开左侧频道抽屉；触屏点一下屏幕即开。列表数据取自主页，自动过滤付费频道与 CGTN / 4K / 8K。
- **节目单**：顶部/列表实时显示当前正在播出的节目名。
- **断流自愈**：无画面达到阈值（冷启动 35s、播放中 20s）时，CCTV 系频道先切官方备用线路再重连；播放卡住（stall）自动重载当前频道。
- **状态浮层**：黑屏遮罩上显示频道序号、频道名、连接状态与实时网速。
- **本地记忆**：当前频道、清晰度、频道列表均存于 `SharedPreferences`。
- **退出**：返回键连按两次退出。

> 播放依赖系统 WebView 内核，需要 Chrome 60+；过低时会提示升级 “Android System WebView”。

## 按键操作

| 操作 | 播放态 | 列表态 |
|---|---|---|
| 上 / 下（或频道 ±） | 换台 | 移动选择 |
| 左 / 右 | 清晰度上一档 / 下一档 | 清晰度上一档 / 下一档 |
| OK / ENTER / MENU | 打开频道列表 | 确认并关闭 |
| 返回键连按两次 | 退出 | — |
| 触屏 | 点一下开列表，上下滑换台 | 点选频道 |

## 构建

环境要求：JDK 17、Android SDK（`compileSdk 34`）。

```bat
:: 调试包
gradlew.bat assembleDebug

:: 发布包（需先配置签名，见下）
gradlew.bat assembleRelease
```

产物位置：

- Debug：`app/build/outputs/apk/debug/app-debug.apk`
- Release：`app/build/outputs/apk/release/app-release.apk`

### SDK 路径

命令行构建需要知道 SDK 位置，工程根目录的 `local.properties` 提供该路径：

```properties
sdk.dir=E:/AndroidSDK
```

按你的实际安装路径修改。

### 签名（Release）

发布包通过根目录的 `keystore.properties` 读取签名信息；该文件不存在时会优雅降级为未签名包，不影响 Debug 构建：

```properties
storeFile=livetv.keystore
storePassword=<你的口令>
keyAlias=livetv
keyPassword=<你的口令>
```

生成密钥（只需一次）：

```bat
keytool -genkeypair -v -keystore livetv.keystore -alias livetv ^
  -keyalg RSA -keysize 2048 -validity 36500 ^
  -storepass <你的口令> -keypass <你的口令> ^
  -dname "CN=live-tv, OU=dev, O=dev, L=City, ST=State, C=CN"
```

> `keystore.properties` 与 `*.keystore` 含私密信息，请勿提交到版本库。

### 常见问题

1. **别双击 `gradlew.bat`**：窗口会一闪而过看不到报错。请在终端里进入工程目录后执行。
2. **`SDK location not found`**：`local.properties` 的 `sdk.dir` 指向了不存在的目录，改成实际路径即可。
3. **`JAVA_HOME is not set`**：系统未配置 Java，可在当前终端先执行 `set JAVA_HOME=<Android Studio 自带的 jbr 路径>` 再构建。
4. **首次构建慢**：需联网下载 Gradle 与 Android 构建插件，属正常现象。

## 项目结构

| 路径 | 说明 |
|---|---|
| `app/src/main/java/tv/web/live/MainActivity.java` | 全部逻辑：WebView 控制、按键处理、频道列表、遮罩与浮层 |
| `app/src/main/assets/inject.js` | 注入网页的脚本：视频全屏、频道/清晰度/EPG 桥接 |
| `app/src/main/res/values/strings.xml` | 应用名等字符串资源 |
| `app/src/main/res/drawable-nodpi/` | 图标与 TV 横幅 |
| `app/src/main/AndroidManifest.xml` | 横屏、`singleTask`、支持 Leanback 启动器 |
| `app/build.gradle` | 包名 `tv.web.live`、`minSdk 27`、`targetSdk 34`、签名与构建配置 |

## 技术要点

- `inject.js` 不依赖网页的具体 class 名，通过**几何面积**定位最大的 `<video>`，并解除祖先元素的 `transform/filter` 约束，保证 `position:fixed` 全屏生效。
- 清晰度切换直接写进页面的取流请求，避免页面在每次换台时重置回默认清晰度。
- EPG 接口返回 protobuf，脚本内做轻量解析取出当前节目名。

## 免责声明

- **仅供学习研究**：用于 Android WebView 与网页注入的技术学习，禁止任何违法违规用途。
- **严禁商用**：不得将本项目（或其任何部分）用于分发、售卖、增值服务、广告变现、二次封装等任何商业用途。
- **内容来源**：音视频内容均来自第三方网页，本项目不存储、不录制、不转发，版权与合规性由内容提供方负责。
- **风险自负 / 注明出处**：使用风险由使用者自行承担；如需转载、转发或引用（含代码与文档），请保留本声明并注明出处，不得删改据为己有。
- 若无意侵犯您的权益，请通过 Issue 联系处理。

> 如果这个项目对你有帮助，欢迎点个 ⭐ Star 支持一下～
