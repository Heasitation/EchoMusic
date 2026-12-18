# 潮音 · EchoBay Android

供已有 Emby 账号的听众使用。适用于 Android 9 及以上手机，界面为简体中文。应用不内置曲库或服务器，不需要管理员权限或单独的 API Key。

## 在三星手机上使用

1. 下载签名 APK，打开文件并按系统提示安装。
2. 用服务商提供的完整地址登录。例如 `https://music.example.com:8920` 或 `https://example.com/music`。未填写协议时默认使用 HTTPS。若服务商给的是 HTTP，请明确写上 `http://`。HTTP 会明文传输账号和会话，建议优先用 HTTPS。
3. 填写该服务器的用户名和密码。暂不支持仅能通过 Emby Connect、网页验证码或第三方单点登录的服务。
4. 首页可下拉刷新。点击歌曲打开播放页，左右滑动封面切歌，下滑收起。点星标同步收藏，点右下角队列切换随机、列表循环和单曲循环。月亮按钮可以设置定时停止。
5. 底部音质入口可选原音优先、320 或 128 kbps。后两档需要服务端支持 HLS 转码。若账号不能转码，请使用原音优先。原音优先会告知服务器手机支持的格式，由服务器决定是否直放。
6. 退出账号可点首页右上角的账号图标。设备仅保存加密登录会话、地址、随机设备编号与音质偏好，不保存明文密码。服务商可以看到播放进度等 Emby 常规会话信息。

## 行为边界

- 通过标准 Emby API 浏览当前用户有权查看的内容。前台监听 LibraryChanged 通知，并每 60 秒刷新当前列表。服务端完成入库后客户端才能看到更新。应用不会触发全库扫描。
- 页面按需分批加载，点播与随机播放以当前已载入的歌曲建立队列。搜索按歌名查询。应用不提供离线下载。
- 播放使用 Media3 前台服务，支持锁屏、通知栏、蓝牙媒体键和音频焦点。定时停止由应用进程执行。
- 有些服务商会限制第三方客户端、设备数量、并发播放或转码。应用遵守服务器返回的权限。登录遇到重定向时请使用服务商提供的最终地址。

## 开发与测试

Android Studio 打开本目录，使用 JDK 17、Android SDK 35 与 Gradle Wrapper。主应用以 Kotlin、Jetpack Compose、Material 3 构建，Media3 ExoPlayer 与 MediaSessionService 管理播放。OkHttp 负责 REST、WebSocket 和音频请求，Coil 加载封面，Android Keystore 保护登录会话。

```sh
./gradlew testDebugUnitTest
./gradlew assembleDebug
./gradlew assembleRelease
```

Release 产物需要自行签名。源代码包不含签名私钥。测试使用 MockWebServer、Robolectric 和 Compose UI Test。测试截图输出到 `app/build/screens/`。测试中的曲目、封面与地址为虚构示例。

## 接口及设计参考

- [Emby 身份认证](https://dev.emby.media/doc/restapi/User-Authentication.html)、[曲库](https://dev.emby.media/reference/RestAPI/ItemsService/getUsersByUseridItems.html)、[播放](https://dev.emby.media/doc/restapi/Audio-Streaming.html)、[HLS](https://dev.emby.media/reference/RestAPI/DynamicHlsService/getAudioByIdMasterM3u8.html)、[进度回报](https://dev.emby.media/doc/restapi/Playback-Check-ins.html)、[WebSocket](https://dev.emby.media/doc/restapi/Web-Socket.html)。
- 参考 [Finamp](https://github.com/jmshrv/finamp)、[Feishin](https://github.com/jeffvli/feishin)、[Metrolist](https://github.com/MetrolistGroup/Metrolist) 的公开功能说明和 Apple Music 的播放交互。客户端使用独立实现，无需安装这些应用。
