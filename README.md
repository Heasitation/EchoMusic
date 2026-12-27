# EchoMusic · 潮音

Personal Local And Emby Music Player.

潮音是一款支持多个 Emby 账号与手机本地曲库的 Android 音乐播放器。可单独浏览一个服务，也可以聚合搜索，优先播放本机已有的音乐。应用不提供曲库，无需 Emby 管理员权限。

**Android 11+ · 0.7.6 (16) · 简体中文**　[使用指南与版本记录](docs/guide.md)

## 开始听歌

- **手机本地**　在登录页选择“打开本地音乐”，授权后读取系统媒体库。Android 13 及以上仅请求音频读取权限。
- **Emby**　输入服务商提供的完整地址和账号密码，例如 `https://music.example.com`。优先使用 HTTPS。仅支持网页登录或第三方单点登录的服务可能无法接入。
- **聚合搜索**　点右上角服务图标添加账号、设置备注并切换到“聚合 · 全部来源”。在音乐库顶部搜索，点来源标签筛选，或在列表右侧滑动字母索引。
- **播放与歌词**　左右滑动封面切歌，上滑查看队列和音频输出参数。点五行歌词展开全文，点歌词行跳转。逐字显示需要歌词本身带有逐字时间戳。
- **收藏与歌单**　Emby 收藏可与原服务同步。自建歌单保存在手机上，可从收藏、历史和音乐库批量导入。待播预缓存可在设置中调整，不能替代离线下载。

## 音源与实际输出

歌曲列表标注原文件规格。播放页下方显示播放器实际收到的音轨，点按可查看解码、重采样和输出路径。比如原曲是 24 bit / 96 kHz FLAC，选择 AAC 转码后，列表保留 Hi-Res，播放页显示 AAC。

听高解析音源时，建议选择「自动 · 原音优先」或「原文件直放」，输出用 AudioTrack，采样率选择随源。Atmos 音轨的解码和直通取决于系统、输出设备和连接方式。[了解音质分级与兼容模式](docs/guide.md#音源规格与全景声)

## 桌面与自动播放

[查看四种桌面小组件、歌词和三星日常程序的使用指南](docs/desktop.md)。长按潮音图标也可以继续播放、暂停、切换到下一首或随机播放喜欢的歌曲。

## 从 GitHub Actions 下载潮音

登录 GitHub，打开 [Android · 潮音 APK](https://github.com/Heasitation/EchoMusic/actions/workflows/android.yml)，在有附件的运行摘要中点击 **下载潮音 APK**。文件保留 14 天。原应用包名为 `app.echobay.music`，请直接覆盖安装，卸载会清除服务和歌单。

PR 自动编译并运行 Android、原生音频和发布脚本测试。配置签名环境后，更新 main 或手动在 main 运行工作流即可获得一个原签名 APK。日常构建请将两个发布字段留空。只有在 main 手动指定正式版本号与说明才会发布 GitHub Release。

[维护者签名配置、手动交付和正式发布](docs/signing.md)

## 从源码构建

使用 **Linux x86_64**，需要 Bash、JDK 17 和 Android SDK 命令行工具。项目使用 Gradle Wrapper 8.11.1、Android Gradle Plugin 8.9.2、Kotlin 2.1.21 和 NDK r27d。原生音频构建脚本使用 Linux 版 NDK 工具链。

```bash
git clone https://github.com/Heasitation/EchoMusic.git
cd EchoMusic

# 将 ANDROID_HOME 和 JAVA_HOME 指向本机的 Android SDK 与 JDK 17。
sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;27.3.13750724"
./gradlew :app:compileDebugKotlin :app:mergeDebugNativeLibs :app:testDebugUnitTest
```

如果 NDK 单独安装，请将 `ANDROID_NDK_HOME` 指向其根目录。首次构建需要联网下载依赖。Gradle 会从 Google Maven 获取 [Oboe 1.9.3](https://dl.google.com/dl/android/maven2/com/google/oboe/oboe/1.9.3/oboe-1.9.3.aar)，也可通过 `OBOE_AAR` 指向本机同版本 AAR。四种 ABI 的原生库生成在 `app/build/generated/audioJni/`。

需要本机调试安装包时运行 `./gradlew :app:assembleDebug`，输出在 `app/build/outputs/apk/debug/`。Release 需要自行签名。应用 ID 保持为 `app.echobay.music`，覆盖安装需要兼容的签名和版本号。

## 开发与测试

| 路径 | 用途 |
| --- | --- |
| [应用代码](app/src/main/java/app/echobay/music/) | Kotlin、Compose、Material 3、Media3 播放与媒体会话、Emby 客户端 |
| [原生音频](app/src/main/cpp/) | C++17 与 Oboe 音频输出 |
| [Android 测试](app/src/test/java/app/echobay/music/) | JUnit、MockWebServer、Robolectric 与 Compose UI 测试 |
| [第三方声明](app/src/main/assets/notices/) | Oboe 与 LLVM 许可文本 |

Android 测试报告位于 `app/build/reports/tests/testDebugUnitTest/index.html`。完成上述编译后，可用 g++ 单独检查原生音频队列。

```bash
g++ -std=c++17 -pthread -ffunction-sections -fdata-sections -Wl,--gc-sections -O2 \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    -Iapp/build/oboe/prefab/modules/oboe/include \
    app/src/test/cpp/QueueTest.cpp -o app/build/echo-queue-test
app/build/echo-queue-test
```

## 隐私与提交规范

- 登录会话由 Android Keystore 保护。HTTP 会明文传输账号和会话，请尽量使用 HTTPS。曲库范围、播放与转码能力由服务端授权决定。
- 在线歌词默认关闭。开启后会按需向 LRCLIB 查询歌名、艺人、专辑和时长。公开榜单仅用于展示与匹配，曲目仍从已授权的来源播放。
- 提交前检查 `git diff --cached`。示例和测试仅使用虚构账号与地址。请勿提交签名文件、真实服务器配置、凭据、设备导出数据、日志或安装包。

更多功能说明、接口参考与历史变更见[使用指南](docs/guide.md)。
