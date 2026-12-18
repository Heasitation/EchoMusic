# 潮音 · EchoBay Android 0.2.0

供已有 Emby 账号的听众使用。适用于 Android 9 及以上手机，界面为简体中文。应用不内置曲库或服务器，不需要管理员权限或单独的 API Key。

## 在三星手机上使用

1. 下载签名 APK，打开文件并按系统提示安装。
2. 用服务商提供的完整地址登录。例如 `https://music.example.com:8920` 或 `https://example.com/music`。未填写协议时默认使用 HTTPS。若服务商给的是 HTTP，请明确写上 `http://`。HTTP 会明文传输账号和会话，建议优先用 HTTPS。
3. 填写该服务器的用户名和密码。暂不支持仅能通过 Emby Connect、网页验证码或第三方单点登录的服务。
4. 首页可下拉刷新。点击歌曲打开播放页，左右滑动封面切歌，下滑收起。点星标同步收藏，点右下角队列切换随机、列表循环和单曲循环。月亮按钮可以设置定时停止。
5. 底部音质入口可选原音优先、320 或 128 kbps。后两档需要服务端支持 HLS 转码。若账号不能转码，请使用原音优先。原音优先会告知服务器手机支持的格式，由服务器决定是否直放。
6. 点右上角的服务地址即可添加、切换和移除服务账号。设备仅保存加密登录会话、地址、随机设备编号与音质偏好，不保存明文密码。服务商可以看到播放进度等 Emby 常规会话信息。

## 新首页与推荐

- **今日推荐** 可以左右滑动，点卡片从当前曲目开始播放每日队列。在当前会话内按日期保留推荐结果，下拉刷新可重新计算。重新启动时，结果也会受到服务端抽样变化的影响。
- **猜你喜欢** 在手机本地给候选歌曲打分。取近期播放、常听次数、收藏、艺人、专辑和曲风等信号，再以最近听过或收藏的一首歌作为种子，调用 Emby InstantMix 或 Similar，补充新入库和抽样歌曲。对听过的歌降权，控制同艺人的重复程度。没有历史时使用音乐库探索。此算法为本应用独立实现，不依赖 Spotify。
- **大家都在听** 从服务器允许查看的播放会话中筛选其他用户未暂停的音乐，按正在播放该歌曲的会话数排序。只展示当前账号曲库可访问的曲目，不显示其他用户信息，不保存会话列表。若服务商不开放或没有合适会话，则寻找现有热歌榜歌单，随后尝试带社区评分的候选歌曲。界面注明来源，无数据时显示不可用。
- **最近播放、新入库专辑、最近添加** 可继续点播。当前服务的数据不会参与其他服务的推荐。

## 服务账号与升级

安装本次提供的签名包可从 0.1.0 原位更新。加密会话支持旧版数据格式，默认保留已登录的服务。点击首页右上角的地址，选择“添加服务”，登录完成后自动切换。下次直接点服务列表中已保存的账号。切换会停止原服务的播放和定时，清空队列与歌词缓存。减号用于退出并移除某个账号。不要把带登录令牌的播放链接当成服务地址。

## 歌词与动效

- 点击播放页底部左侧的歌词按钮。优先尝试文件内嵌的 Vorbis 歌词标签及 ID3 USLT，读取服务器返回的歌词元数据或媒体字幕流，并尝试可选的兼容歌词接口。不同版本和转码结果会影响是否有歌词。应用不要求对方服务器提供文件系统权限。
- 在线歌词默认关闭。设置中开启后，在歌词页缺少同步歌词时向 LRCLIB 发送歌曲名、第一位艺人、可用的专辑和时长。在线请求与 Emby 认证分开。关闭开关会清空歌词内存缓存。
- 增强型 LRC 带词时间戳时按原始时间扫亮。普通 LRC、SRT、VTT 和带行时间的歌词会在本行时间范围内估算字进度，纯文本仅可阅读。点行跳转，手动浏览歌词数秒后自动跟随。点击歌词来源旁的调节图标，可以每次提前或延后 0.5 秒，调整只对当前歌词页生效。
- 冷启动使用系统启动过渡及可点击跳过的原生全屏落日画面。画面按实际屏幕像素绘制。Android 13 及以上的硬件加速界面有 AGSL 导航高光，旧系统使用渐变效果。

## 行为边界

- 通过标准 Emby API 浏览当前用户有权查看的内容。前台监听 LibraryChanged 通知，并每 60 秒刷新当前列表。服务端完成入库后客户端才能看到更新。应用不会触发全库扫描。
- 页面按需分批加载，点播与随机播放以当前已载入的歌曲建立队列。搜索按歌名查询。应用不提供离线下载。播放与推荐需要服务商允许相关接口。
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

## 新增接口说明

- [Emby InstantMix](https://dev.emby.media/reference/RestAPI/InstantMixService/getSongsByIdInstantmix.html)、[Similar](https://dev.emby.media/reference/RestAPI/LibraryService/getItemsByIdSimilar.html)、[Sessions](https://dev.emby.media/reference/RestAPI/SessionsService/getSessions.html)。
- [Emby 字幕流](https://dev.emby.media/reference/RestAPI/SubtitleService/getItemsByIdByMediasourceidSubtitlesByIndexStreamByFormat.html)、[可选的兼容歌词接口](https://github.com/jellyfin/jellyfin/blob/master/Jellyfin.Api/Controllers/LyricsController.cs)、[LRCLIB](https://lrclib.net/docs)。
