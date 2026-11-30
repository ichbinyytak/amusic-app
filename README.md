# Amusic Android App (Web 版增强型安卓客户端)

基于原生 Android (Kotlin) 打造的 **Amusic 增强型 Web 容器客户端**。

以极简、稳定、精准为第一原则：**界面 100% 运行网页原版**（零 UI 重写与像素级无缝还原），同时在 Android 原生层赋予其**专业级音乐 App 的后台保活、通知栏锁屏播控与外设控制能力**。

---

## ✨ 核心特性

1. **100% 网页原版体验**：
   - 采用 Android 硬件加速 WebView，完整保留 `Amusic` 精密的响应式布局（Apple Music + 极简工控美学）、7 套内置主题切换、双态歌词停靠栏、多选批量操作等所有原生网页功能。
2. **后台播放绝不断音 (Foreground Service)**：
   - 原生常驻 `MusicService`，向 Android 系统声明 `mediaPlayback` 前台服务，彻底免疫系统的后台省电与冻结策略（Doze 模式）。
3. **系统级通知栏与锁屏播控 (MediaSessionCompat)**：
   - 锁屏与系统下拉通知栏展示高清歌曲封面、歌曲名、歌手与专辑名。
   - 支持系统控制台直接点击「上一曲」、「播放/暂停」、「下一曲」。
   - 完美响应蓝牙耳机按键与线控。
4. **音频焦点单源协同**：
   - 由 WebView（Chromium 媒体引擎）作为音频焦点的唯一事实来源，原生地响应电话呼入、微信语音或导航播报时的暂停/压低音量/自动恢复，并通过桥接同步至通知栏与 `MediaSessionCompat`，杜绝原生与 WebView 双重抢占焦点导致的秒停。
5. **灵活的服务器地址配置**：
   - 默认访问：`http://amusic.hefang.fun`。
   - 支持随时切换：在 **网络断开错误页** 中，可随时输入更换局域网服务器（如 `http://192.168.x.x:8088`）或其他云端域名，设置即时保存生效。
6. **轻量纯粹**：
   - 无任何冗余跨平台引擎（无 Flutter/React Native/Capacitor 额外开销），编译产物仅约 6.7MB。

---

## 🛠️ 工程结构

```
amusic-app/
├── Amusic.apk                                # 最新编译调试安装包 (git 忽略)
├── app/
│   ├── src/main/
│   │   ├── AndroidManifest.xml               # 权限声明 (媒体前台服务、通知、单实例任务模式)
│   │   ├── assets/
│   │   │   ├── extracted_apis.enc            # 内置端侧加密音源规则包
│   │   │   └── hls.min.js                    # 本地 0ms 拦截内置 HLS 引擎
│   │   ├── res/
│   │   │   ├── layout/activity_main.xml      # 全屏沉浸式 WebView 与网络重试换源界面
│   │   │   └── xml/network_security_config.xml # 信任锚与明文流量安全策略
│   │   └── java/com/amusic/app/
│   │       ├── MainActivity.kt               # 容器生命周期、文件选择/下载与调度中枢
│   │       ├── bridge/
│   │       │   ├── AmusicWebBridge.kt        # Origin 白名单隔离、DocumentStart 注入与桥接
│   │       │   └── WebAppInterface.kt        # 原生与前端 JS 交互契约
│   │       ├── media/
│   │       │   ├── MusicService.kt           # 按需前台服务保活、线控拔出监听与通知刷新
│   │       │   ├── MediaSessionManager.kt    # 系统锁屏/通知栏/蓝牙外设播控与进度同步
│   │       │   └── ArtworkLoader.kt          # 共享连接池封面加载与 256px 防爆缩放
│   │       ├── resolver/
│   │       │   ├── ApiCrypto.kt              # PBKDF2-SHA256-CTR-HMAC 认证解密器
│   │       │   ├── HttpClients.kt            # 全局共享 OkHttp 连接池、可取消协程与 SSRF 防护
│   │       │   ├── LocalAudioProxy.kt        # Token 鉴权 + 防 SSRF 127.0.0.1 流代理
│   │       │   ├── LocalResolver.kt          # 五平台检索、街声真并发竞速与音源测速
│   │       │   └── SourceSyncManager.kt      # 每日音源同步与原子持久化
│   │       └── ui/
│   │           └── ServerConfigDialog.kt     # 带严格 URL 校验的服务器换源弹窗
│   ├── src/test/                             # 单元测试套件
│   └── build.gradle.kts
├── build.gradle.kts
└── gradle.properties                         # Gradle 与 JVM 构建配置
```

---

## 🚀 编译与构建

项目使用 JDK 17 与 Gradle 8.7 构建与测试：

```bash
cd /home/yytak/gd/MyFiles/project/amusic-app
JAVA_HOME=/home/yytak/jdk-17 bash gradlew testDebugUnitTest assembleDebug
```

编译产物生成在 `/home/yytak/.cache/amusic-app-build/app/outputs/apk/debug/app-debug.apk`，根目录下同步放置了 [`Amusic.apk`](file:///home/yytak/gd/MyFiles/project/amusic-app/Amusic.apk)。
