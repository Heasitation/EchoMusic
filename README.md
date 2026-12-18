# 潮音 · EchoBay Android 0.3.1

供已有 Emby 账号的听众使用。适用于 Android 9 及以上手机，界面为简体中文。应用不内置曲库或服务器，不需要管理员权限或单独的 API Key。

## 在三星手机上使用

1. 下载签名 APK，打开文件并按系统提示安装。
2. 用服务商提供的完整地址登录。例如 `https://music.example.com:8920` 或 `https://example.com/music`。未填写协议时默认使用 HTTPS。若服务商给的是 HTTP，请明确写上 `http://`。HTTP 会明文传输账号和会话，建议优先用 HTTPS。
3. 填写该服务器的用户名和密码。暂不支持仅能通过 Emby Connect、网页验证码或第三方单点登录的服务。
4. 首页可下拉刷新。点击歌曲打开播放页，左右滑动封面切歌，下滑收起。点星标同步收藏，在播放页向上滑可查看队列、移除曲目、开启随机或循环。点歌名旁的“更多”可设置定时停止，或查看歌曲与歌手信息。音频参数、作词作曲、歌手照片与介绍等按服务商和歌词文件可提供的内容显示。
5. 在队列上方点击均衡器图标，或打开“更多”里的“播放音质”，可选原音优先、320 或 128 kbps。后两档需要服务端支持 HLS 转码。若账号不能转码，请使用原音优先。原音优先会告知服务器手机支持的格式，由服务器决定是否直放。
6. 点右上角的服务图标即可添加、切换和移除服务账号。设备保存加密登录会话、地址、随机设备编号、偏好和界面缓存，不保存明文密码。服务商可以看到播放进度等 Emby 常规会话信息。

## 0.3.1 音乐库与输出参数

- “我的服务”按保存的账号分别显示歌曲、专辑、艺人数量。打开面板时向各账号对应的服务商查询，结果在内存中保留 5 分钟。点标题旁的刷新图标可以立即更新，不会切换正在播放的服务。优先使用带 UserId 的 Items/Counts 接口，缺失数值时尝试从对应列表读取 TotalRecordCount，不使用估算页数。“—”表示没有可靠的统计值。服务商返回的统计范围可能与实际可播放的范围不同。
- 如果最近添加或全部歌曲为空，客户端会尝试兼容的 Audio 查询参数、带 UserId 的 Items 接口，并读取当前账号可见的音乐和混合库，按 ParentId 查询。播放、搜索和翻页沿用匹配的查询方式。歌曲列表排除视频和文件夹。界面会区分未发现音乐库、音乐库未返回歌曲、账号没有可见音乐库和请求异常。登录成功只表示账号能建立会话，服务商还需要提供可访问的音乐曲目。
- 播放页向上滑动打开队列。标题下方的输出参数卡片可点击切换音质。“音频流”显示播放器当前解码的音频格式，只有音频流本身提供平均码率时才显示 kbps。“输出”来自 Android AudioTrack，包括可读的 PCM 位深、采样率和声道，输出设备类型依系统路由而定。面板打开时定时更新。系统混音器、蓝牙传输或外接设备仍可能重新采样，手机端的参数无法证明最终的硬件输出格式。

## 新首页与推荐

- **今日推荐** 可以左右滑动，点卡片从当前曲目开始播放每日队列。在当前会话内按日期保留推荐结果，下拉刷新可重新计算。重新启动时，结果也会受到服务端抽样变化的影响。
- **猜你喜欢** 在手机本地给候选歌曲打分。取近期播放、常听次数、收藏、艺人、专辑和曲风等信号，再以最近听过或收藏的一首歌作为种子，调用 Emby InstantMix 或 Similar，补充新入库和抽样歌曲。对听过的歌降权，控制同艺人的重复程度。没有历史时使用音乐库探索。此算法为本应用独立实现，不依赖 Spotify。
- **大家都在听** 从服务器允许查看的播放会话中筛选其他用户未暂停的音乐，按正在播放该歌曲的会话数排序。只展示当前账号曲库可访问的曲目，不显示其他用户信息，不保存会话列表。若服务商不开放或没有合适会话，则寻找现有热歌榜歌单，再尝试读取 Apple Music 中国区公开热歌榜和备用 iTunes 榜单。按榜单顺序用歌名和艺人匹配当前曲库，最多展示 12 首。公开榜单只用于选曲，播放仍由当前 Emby 服务提供。榜单请求不附带 Emby 凭据或个人播放记录。曲库没有匹配项或榜单不可用时，可能看不到歌曲。
- **最近播放、新入库专辑、最近添加** 可继续点播。当前服务的数据不会参与其他服务的推荐。

## 服务账号与升级

安装本次提供的签名包可从 0.1.0、0.2.0 或 0.3.0 原位更新。加密会话支持旧版数据格式，默认保留已登录的服务。点击首页右上角的图标，选择“添加服务”，登录完成后自动切换。下次直接点服务列表中已保存的账号。切换会停止原服务的播放和定时，清空队列与歌词缓存。图标使用服务站点公开提供的图标，找不到可用图标则显示 Emby 标志。减号用于退出并移除某个账号。不要把带登录令牌的播放链接当成服务地址。

## 歌词与动效

- 播放页歌名和歌手下方有五行歌词。同步歌词从上至下显示上一行、当前行和接下来三行。首尾不足时保留空位，纯文本仅预览开头。点击任意一行展开全文，点击顶部短条、小封面或系统返回键回到封面。优先尝试文件内嵌的 Vorbis 歌词标签及 ID3 USLT，读取服务器返回的歌词元数据或媒体字幕流，并尝试可选的兼容歌词接口。不同版本和转码结果会影响是否有歌词。应用不要求对方服务器提供文件系统权限。
- 在线歌词默认关闭。设置中开启后，播放歌曲缺少同步歌词时向 LRCLIB 发送歌曲名、第一位艺人、可用的专辑和时长。在线请求与 Emby 认证分开。关闭开关会清空歌词内存缓存。
- 增强型 LRC 带词时间戳时按原始时间扫亮。普通 LRC、SRT、VTT 和带行时间的歌词会在本行时间范围内估算字进度，纯文本仅可阅读。点行跳转，手动浏览歌词数秒后自动跟随。在歌词区域手动滑动时，右下角出现定位小图标，点它即可恢复跟唱。调节图标用于每次提前或延后 0.5 秒，本次打开播放页期间五行预览和全文共用时间偏移。
- 冷启动使用系统启动过渡及可点击跳过的原生全屏落日画面。画面按实际屏幕像素绘制。Android 13 及以上的硬件加速界面有 AGSL 导航高光，旧系统使用渐变效果。

## 页面与缓存

- 首页、音乐库目录和搜索空页提前排版。登录后分批预取收藏、歌单、专辑、艺人、全部歌曲、最近播放及部分首项详情。首页保留列表位置和推荐内容，返回后可以直接查看。新搜索和未预取的详情仍需按需请求，避免整库扫描。
- 每个账号最多保留 36 份加密列表快照，保存首批 50 项和首页推荐，超过 7 天不再读取。搜索结果只保存在内存。重新进入时先展示缓存，再后台刷新。退出并移除账号时删除该账号的列表快照。
- 封面缓存使用带账号标识的键，磁盘上限为 80 MiB，系统可回收。对首屏图片、当前曲和下一首预先生成小尺寸模糊背景，内存中最多保留 36 张。界面缓存不包括音频下载。
- 公开热歌榜匹配成功后约 6 小时刷新一次。曲库检索限速并按服务端响应退避。榜单标签代表曲目来源，列表序号为曲库可匹配的相对顺序。

## 行为边界

- 通过标准 Emby API 浏览当前用户有权查看的内容。前台监听 LibraryChanged 通知，并每 60 秒刷新当前列表。服务端完成入库后客户端才能看到更新。应用不会触发全库扫描。
- 长列表按需分批加载，点播与随机播放以当前已载入的歌曲建立队列。搜索按歌名查询。应用不提供离线下载。播放与推荐需要服务商允许相关接口。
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

- [Apple Music 中国区公开热歌榜](https://rss.marketingtools.apple.com/api/v2/cn/music/most-played/50/songs.json)、[iTunes 中国区榜单](https://itunes.apple.com/cn/rss/topsongs/limit=50/json)。榜单可用性依赖提供方。
- [Emby 官方图标](https://emby.media/android-chrome-192x192.png)用于识别服务。潮音是独立第三方客户端。
