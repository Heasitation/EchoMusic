package app.echobay.music

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class Account(val base: String, val name: String, val user: String, val token: String, val device: String,
                   val lines: ServerLines = ServerLines(), val canTranscodeAudio: Boolean = true, val usePortal: Boolean = false) {
    // Immutable per account. Queue construction used to parse the same URL
    // several times per item before playback could start.
    internal val portalMusic = usePortal || knownPortal(base)
}
data class Entry(
    val id: String, val title: String, val artist: String, val album: String,
    val artwork: String?, val duration: Long, val favorite: Boolean, val format: String,
    val type: String, val number: Int, val albumId: String = "",
    val genres: List<String> = emptyList(), val plays: Int = 0, val rating: Double = 0.0,
    val signal: TrackSignal = TrackSignal(), val portalRoutes: List<PortalRoute> = emptyList()
)
enum class Kind(val label: String) {
    RECENT("最近添加"), NEW_ALBUMS("新入库专辑"), ALL("全部歌曲"), LOCAL("本地音乐"), ALBUMS("专辑"),
    ARTISTS("艺人"), FAVORITES("我喜欢的"), PLAYLISTS("歌单"), ALBUM("专辑"),
    ARTIST("艺人"), PLAYLIST("歌单"), SEARCH("搜索"), HISTORY("播放历史"), SAVED_PLAYLISTS("收藏歌单")
}
data class Query(val kind: Kind, val key: String = "")
data class Page(val items: List<Entry>, val total: Int, val notice: String? = null, val exactTotal: Boolean = true,
    val cursor: Map<String,SourceOffset>? = null,
    // Filtering videos/folders must not change the server-side page boundary.
    val rawCount: Int = items.size, val reportedTotal: Int? = if (exactTotal) total else null,
    val filteredIds: List<String>? = null, val probeError: String? = null)

private fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key)
private val audioFiles = setOf("mp3","flac","wav","m4a","aac","ogg","opus","alac","ape","dsf","dff","wma")
private val videoFiles = setOf("mkv","avi","mov","ts","m2ts","wmv","flv","iso","m4v")
internal fun JSONObject.isSong(): Boolean {
    if (str("Id").isBlank() || optBoolean("IsFolder")) return false
    val type = str("Type").trim().lowercase()
    val media = str("MediaType").trim().lowercase()
    if (type !in setOf("", "audio") || media !in setOf("", "audio")) return false
    val container = str("Container").lowercase()
    if (container in videoFiles || str("VideoType").isNotEmpty() || str("SeriesId").isNotEmpty()) return false
    val streams = optJSONArray("MediaStreams")
    if ((0 until (streams?.length() ?: 0)).any {
            val stream = streams?.optJSONObject(it)
            stream?.str("Type").equals("Video",true) && stream?.optBoolean("IsExternal") != true &&
                stream?.optBoolean("IsImage") != true && stream?.str("Codec")?.lowercase() !in setOf("mjpeg","png","jpeg")
        }) return false
    if (type == "audio" || media == "audio") return true
    return container in audioFiles || (container.isEmpty() && str("AlbumId").isNotBlank()
        && (optJSONArray("Artists")?.length() ?: 0) > 0)
}

private val jsonType = "application/json; charset=utf-8".toMediaType()

fun address(input: String): String {
    val text = input.trim().trimEnd('/')
    val parsed = (if ("://" in text) text else "https://$text").toHttpUrlOrNull()
        ?: throw InputError("请输入有效的服务器地址和端口")
    requireInput(parsed.username.isEmpty() && parsed.password.isEmpty()) { "请在下方填写账号和密码" }
    val clean = parsed.newBuilder().query(null).fragment(null).build().toString().trimEnd('/')
    return clean.replace(Regex("(?i)/(web(/index\\.html)?|emby)$"), "")
        .replace(Regex("(?i)/emby$"), "")
}

object Network {
    val base = OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(24, TimeUnit.SECONDS).pingInterval(24, TimeUnit.SECONDS)
        .followRedirects(false).build()

    internal val api = base.newBuilder().addInterceptor(Redirects.API).build()
    private val portalApi = api.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
    internal val download = base.newBuilder().addInterceptor(Redirects.DOWNLOAD).build()

    fun streamClient(account: () -> Account?): OkHttpClient = routedClient { account() }

    fun routedClient(account: (HttpUrl) -> Account?): OkHttpClient = routedClient({ "default" },account)

    internal fun routedClient(network: () -> String, account: (HttpUrl) -> Account?): OkHttpClient = base.newBuilder()
        // Stored covers and queue entries keep their original provider URL. Resolve
        // only that account's Emby path before opening a connection, never redirects.
        .addInterceptor { chain ->
            val request = chain.request()
            val owner = account(request.url)
            val url = request.url.toString()
            if (owner != null && owner.portalMusic && request.method == "GET" &&
                url.startsWith(owner.base.trimEnd('/') + "/emby/Audio/") && request.url.pathSegments.last() == "portal-stream") {
                return@addInterceptor PortalRouting.open(chain,owner,portalApi,network())
            }
            val routed = if (owner != null && owner.endpoint != owner.base && url.startsWith(owner.base + "/emby/")) {
                request.newBuilder().url(owner.endpoint + url.removePrefix(owner.base)).build()
            } else request
            val clean = routed.url.newBuilder().removeAllQueryParameters(ROUTE).build()
            val next = routed.newBuilder().url(clean).removeHeader("X-Emby-Token")
            if (owner != null && clean.toString().startsWith(owner.endpoint.trimEnd('/') + "/emby/"))
                next.header("X-Emby-Token",owner.token)
            val prepared = next.build()
            val response = chain.proceed(prepared)
            // Some Emby servers expose only the direct audio stream. Retry once,
            // preserving Range and keeping authentication scoped to the configured service.
            if (owner == null || prepared.method != "GET" || response.code !in setOf(404,405,501) ||
                response.request.url.newBuilder().removeAllQueryParameters("api_key").build() != prepared.url ||
                !prepared.url.toString().startsWith(owner.endpoint.trimEnd('/') + "/emby/Audio/") ||
                prepared.url.pathSegments.last() != "universal") return@addInterceptor response
            response.close()
            val direct = prepared.url.newBuilder().setPathSegment(prepared.url.pathSegments.lastIndex, "stream")
                .query(null).addQueryParameter("Static","true")
            for (key in listOf("UserId","DeviceId","PlaySessionId")) {
                prepared.url.queryParameter(key)?.let { direct.addQueryParameter(key,it) }
            }
            chain.proceed(prepared.newBuilder().url(direct.build()).build())
        }
        .addInterceptor(Redirects.MEDIA)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val token = request.header("X-Emby-Token")
            val url = request.url
            val next = if (token != null && "/Audio/" in url.encodedPath && url.queryParameter("api_key") == null) {
                request.newBuilder().url(url.newBuilder().addQueryParameter("api_key",token).build()).build()
            } else request
            chain.proceed(next)
        }.build()
}

class Emby(account: Account, private val http: OkHttpClient = Network.api,
           internal val local: PhoneLibrary? = null, internal val sources: List<Emby> = emptyList()) {
    @Volatile var account: Account = account
        private set
    private var routeVersion = 0L
    internal val routeVersions get() = leaves.map { it.routeVersion }
    internal val browseSlots by lazy { kotlinx.coroutines.sync.Semaphore(4) }

    internal fun applyLines(lines: ServerLines) {
        if (account.endpoint != (lines.selected ?: account.base)) routeVersion++
        account = account.copy(lines = lines)
    }
    internal val tag = java.util.UUID.nameUUIDFromBytes(account.keyId.toByteArray()).toString()
    internal val routes = sources.associateBy { it.tag }
    internal var sourceLabels by mutableStateOf(emptyMap<String,String>())
        private set
    internal fun applyLabels(profiles: Profiles) {
        sourceLabels = sources.associate { it.tag to profiles.label(it.account) }
    }
    internal val hlsOwners = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Account>(100, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Account>?) = size > 4096
        })
    internal val leaves get() = sources.ifEmpty { listOf(this) }
    companion object {
        suspend fun login(host: String, name: String, password: String, device: String): Account {
            val draft = Account(address(host), name.trim(), "", "", device)
            val response = Emby(draft).request("Users/AuthenticateByName", method = "POST",
                body = JSONObject().put("Username", draft.name).put("Pw", password))
            val user = response.getJSONObject("User")
            return draft.copy(name = user.optString("Name", draft.name), user = user.getString("Id"),
                token = response.getString("AccessToken"),
                canTranscodeAudio = user.optJSONObject("Policy")?.optBoolean("EnableAudioPlaybackTranscoding",true) != false,
                lines = ServerLines(serverId = response.str("ServerId").ifBlank { user.str("ServerId") })).also {
                if (it.user.isBlank() || it.token.isBlank()) throw ApiFailure(Issue("D02","服务器未返回有效的会话"))
            }
        }
    }

    fun url(path: String, args: Map<String, String> = emptyMap()): HttpUrl =
        buildUrl(account.endpoint,path,args)

    // Only the immutable account base is reused. Each song still gets a fresh
    // builder, and API requests to a selected alternate line use its own root.
    private fun rootUrl(base: String) = (base.trimEnd('/') + "/emby/").toHttpUrlOrNull()!!
    private val accountRoot by lazy { rootUrl(this.account.base) }

    private fun buildUrl(base: String, path: String, args: Map<String,String>): HttpUrl {
        val root = if (base == account.base) accountRoot else rootUrl(base)
        val builder = root.newBuilder().addPathSegments(path)
        args.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build()
    }

    // Both callers run on Dispatchers.IO. Keep cancellation registered until
    // the body is consumed, including while waiting for headers or a slow page.
    private suspend fun Call.readJson(parse: (Response) -> JSONObject): JSONObject {
        if (request().method != "GET") return execute().use(parse)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            continuation.resumeWith(runCatching { execute().use(parse) })
        }
    }

    internal suspend fun request(path: String, args: Map<String, String> = emptyMap(), method: String = "GET",
                                body: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        val identity = """Client="EchoBay", Device="Android", DeviceId="${account.device}", Version="0.7.6"""" +
            if (account.user.isBlank()) "" else """, UserId="${account.user}""""
        val request = Request.Builder().url(url(path, args))
            .header("Authorization", "Emby $identity")
            .header("X-Emby-Authorization", "MediaBrowser $identity")
            .header("Accept", "application/json")
        if (account.token.isNotBlank()) request.header("X-Emby-Token", account.token)
        if (method == "POST") request.post((body?.toString() ?: "").toRequestBody(jsonType))
        if (method == "DELETE") request.delete()
        http.newCall(request.build()).readJson { response ->
            if (!response.isSuccessful) throw ApiFailure(response.code, when (response.code) {
                401 -> if (account.token.isBlank()) "用户名或密码不正确" else "登录已失效，请重新登录"
                403 -> "服务商拒绝访问，请确认账号权限"
                in 300..399 -> "服务地址发生跳转，请使用服务商提供的最终地址"
                404 -> "未找到 Emby 接口，请检查地址和端口"
                429 -> "请求过于频繁，请稍后再试"
                else -> httpIssue(response.code).hint
            })
            if (method != "GET" && body?.has("Username") != true) return@readJson JSONObject()
            val payload = response.body?.string().orEmpty()
            if (path == "Sessions") JSONObject().put("Items", org.json.JSONArray(payload))
            else JSONObject(payload)
        }
    }

    internal val portal by lazy { PortalMusic(this) }
    internal suspend fun portalRequest(path: String, params: Map<String,String> = emptyMap()): JSONObject =
        withContext(Dispatchers.IO) {
            require(account.portalMusic && path.startsWith("api/user/media"))
            val url = (account.base.trimEnd('/') + "/").toHttpUrlOrNull()!!.newBuilder().addPathSegments(path)
            params.forEach { (key,value) -> url.addQueryParameter(key,value) }
            val request = Request.Builder().url(url.build()).header("X-Emby-Token",account.token)
                .header("X-Emby-Device-Id",account.device).header("Accept","application/json").build()
            http.newCall(request).readJson {
                if (!it.isSuccessful) throw ApiFailure(it.code,"音乐目录请求失败（HTTP ${it.code}）")
                JSONObject(it.body?.string().orEmpty())
            }
        }

    internal val hasSearchResults get() = catalog.hasSearchResults
    internal val catalog = MusicCatalog(this)

    internal fun songArgs(offset: Int, limit: Int) = mutableMapOf("StartIndex" to "$offset", "Limit" to "$limit", "Recursive" to "true",
            "EnableImages" to "true", "EnableUserData" to "true", "ImageTypeLimit" to "1",
            "IncludeItemTypes" to "Audio", "SortBy" to "SortName", "SortOrder" to "Ascending",
            "Fields" to "Genres,ProviderIds,MediaStreams", "EnableTotalRecordCount" to "true")

    suspend fun load(query: Query, offset: Int = 0, limit: Int = 50, cursor: Map<String,SourceOffset>? = null, fresh: Boolean = false): Page {
        if (query.kind == Kind.LOCAL) {
            val phone = leaves.firstOrNull { it.local != null } ?: throw ApiFailure(Issue("F01","请先授权本地音乐"))
            val page = phone.local!!.load(query,offset,limit)
            return if (sources.isEmpty()) page else page.copy(items = page.items.map(phone::scoped))
        }
        local?.let { return it.load(query,offset,limit) }
        if (sources.isNotEmpty()) return merged(query,offset,limit,cursor,fresh = fresh)
        if (account.portalMusic && query.kind in setOf(Kind.ALL,Kind.RECENT,Kind.SEARCH))
            return portal.load(query,offset,limit,fresh)
        val p = songArgs(offset,limit)
        var path = "Users/${account.user}/Items"
        when (query.kind) {
            Kind.NEW_ALBUMS, Kind.ALBUMS -> p["IncludeItemTypes"] = "MusicAlbum"
            Kind.ARTISTS -> { path = "Artists"; p["UserId"] = account.user }
            Kind.ARTIST -> p["ArtistIds"] = query.key
            Kind.ALBUM -> { p["ParentId"] = query.key; p["SortBy"] = "ParentIndexNumber,IndexNumber,SortName" }
            Kind.FAVORITES -> p["Filters"] = "IsFavorite"
            Kind.PLAYLISTS, Kind.SAVED_PLAYLISTS -> {
                p["IncludeItemTypes"] = "Playlist"
                p["MediaTypes"] = "Audio"
                if (query.kind == Kind.SAVED_PLAYLISTS) p["Filters"] = "IsFavorite"
            }
            Kind.PLAYLIST -> {
                path = "Playlists/${query.key}/Items"
                p.keys.retainAll(setOf("StartIndex","Limit"))
                p["UserId"] = account.user
            }
            Kind.SEARCH -> p["SearchTerm"] = query.key
            Kind.HISTORY -> { p["SortBy"] = "DatePlayed"; p["Filters"] = "IsPlayed"; p["SortOrder"] = "Descending" }
            else -> Unit
        }
        if (query.kind == Kind.RECENT || query.kind == Kind.NEW_ALBUMS) {
            p["SortBy"] = "DateCreated,SortName"
            p["SortOrder"] = "Descending"
        }
        if (query.kind !in setOf(Kind.ALL, Kind.SEARCH, Kind.FAVORITES, Kind.PLAYLIST, Kind.HISTORY))
            p["Fields"] = "Genres"
        else if (query.kind == Kind.PLAYLIST) p["Fields"] = "Genres,ProviderIds,MediaStreams"
        p["EnableTotalRecordCount"] = "true"
        if (path == "Users/${account.user}/Items" && p["IncludeItemTypes"] == "Audio")
            return catalog.load(query.kind, p, offset, limit)
        return readPage(path, p, offset, limit, songsOnly = query.kind == Kind.PLAYLIST)
    }

    internal suspend fun readPage(path: String, args: Map<String,String>, offset: Int, limit: Int,
                                  songsOnly: Boolean): Page {
        val result = request(path, args)
        val data = result.getJSONArray("Items")
        val rows = (0 until data.length()).mapNotNull { index ->
            val item = data.optJSONObject(index) ?: return@mapNotNull null
            val type = item.str("Type").lowercase()
            if (item.str("Id").isBlank() || (songsOnly && !item.isSong())) return@mapNotNull null
            if (args["IncludeItemTypes"] == "MusicAlbum" &&
                (type != "musicalbum" || item.str("MediaType").equals("Video",true))) return@mapNotNull null
            if (path == "Artists" && type !in setOf("musicartist","artist")) return@mapNotNull null
            if (args["IncludeItemTypes"] == "Playlist" && (type != "playlist" || item.str("MediaType").equals("Video",true))) return@mapNotNull null
            if (args["Filters"] == "IsFavorite" && item.optJSONObject("UserData")?.optBoolean("IsFavorite",true) == false)
                return@mapNotNull null
            parse(item).let { if (args["Filters"] == "IsFavorite") it.copy(favorite = true) else it }
        }
        val count = result.optInt("TotalRecordCount", -1)
        val exact = count >= 0 && (rows.isNotEmpty() || count <= offset) && (rows.isEmpty() || count >= offset + rows.size) && rows.size == data.length()
        val total = if (exact) count else offset + rows.size + if (rows.size == limit) 1 else 0
        return Page(rows, total, exactTotal = exact, rawCount = data.length(),
            reportedTotal = count.takeIf { it >= 0 },
            filteredIds = if (rows.size == data.length()) null else List(data.length()) { data.optJSONObject(it)?.str("Id").orEmpty() })
    }

    internal fun parse(item: JSONObject): Entry {
        val id = item.getString("Id")
        val artists = item.optJSONArray("Artists")
        val names = List(artists?.length() ?: 0) { artists!!.optString(it) }.joinToString(" / ")
        val primary = item.optJSONObject("ImageTags")?.str("Primary").orEmpty()
        val album = item.str("AlbumId")
        val imageId = if (primary.isEmpty() && album.isNotEmpty()) album else id
        val tag = primary.ifEmpty { item.str("AlbumPrimaryImageTag") }
        val image = buildUrl(account.base,"Items/$imageId/Images/Primary", mapOf("MaxWidth" to "900", "Quality" to "90"))
            .newBuilder().apply { if (tag.isNotEmpty()) addQueryParameter("Tag", tag) }.build().toString()
        return Entry(id, item.str("Name").ifEmpty { "未命名" }, names.ifEmpty { item.str("AlbumArtist") },
            item.str("Album"), image, item.optLong("RunTimeTicks") / 10_000,
            item.optJSONObject("UserData")?.optBoolean("IsFavorite") == true,
            item.str("Container").uppercase(), if (item.isSong()) "Audio" else item.str("Type"), item.optInt("IndexNumber"), album,
            item.optJSONArray("Genres")?.let { genres -> List(genres.length()) { genres.optString(it) } }.orEmpty(),
            item.optJSONObject("UserData")?.optInt("PlayCount") ?: 0, item.optDouble("CommunityRating", 0.0),
            TrackSignal.from(item))
    }

    fun stream(id: String, playId: String, bitrate: Int): HttpUrl {
        if (account.portalMusic) return buildUrl(account.base,"Audio/$id/portal-stream",
            mapOf("UserId" to account.user,"PlaySessionId" to playId))
        val args = mutableMapOf("UserId" to account.user, "DeviceId" to account.device,
            "PlaySessionId" to playId, "EnableRedirection" to "false", "EnableRemoteMedia" to "false")
        val target = account.playbackQuality(bitrate)
        if (target == DIRECT_QUALITY) {
            args["Static"] = "true"
            args["MediaSourceId"] = id
            return buildUrl(account.base,"Audio/$id/stream",args)
        }
        args["MaxStreamingBitrate"] = if (target == AUTO_QUALITY) "140000000" else target.toString()
        if (target == AUTO_QUALITY) {
            args["Container"] = "mp3,aac,m4a,flac,wav,ogg,oga,opus,mp4,webm,mka,mkv,ac3,eac3,ec3"
            args["TranscodingContainer"] = "mp3"
            args["AudioCodec"] = "mp3"
            return buildUrl(account.base,"Audio/$id/universal", args)
        }
        args.putAll(mapOf("MediaSourceId" to id, "AudioCodec" to "aac", "AudioBitRate" to "$target",
            "Container" to "ts", "SegmentContainer" to "ts", "EnableAutoStreamCopy" to "false",
            "MaxAudioChannels" to "2", "AllowAudioStreamCopy" to "false"))
        return buildUrl(account.base,"Audio/$id/master.m3u8", args)
    }

    suspend fun favorite(id: String, set: Boolean) {
        local?.let { return it.favorite(id,set) }
        if (sources.isNotEmpty()) return origin(id).favorite(raw(id),set)
        request("Users/${account.user}/FavoriteItems/$id", method = if (set) "POST" else "DELETE")
    }
    suspend fun logout() { request("Sessions/Logout", method = "POST") }

    suspend fun report(id: String, playId: String, action: String, ms: Long, paused: Boolean) {
        if (sources.isNotEmpty()) return origin(id).report(raw(id),playId,action,ms,paused)
        local?.let { if (action == "Start") it.played(id); return }
        val suffix = when (action) { "Start" -> ""; "Stop" -> "/Stopped"; else -> "/Progress" }
        val body = JSONObject().put("ItemId", id).put("MediaSourceId", id).put("PlaySessionId", playId)
            .put("PositionTicks", ms.coerceAtLeast(0) * 10000L).put("IsPaused", paused)
            .put("CanSeek", true).put("IsMuted", false).put("PlaybackRate", 1)
            .put("QueueableMediaTypes", org.json.JSONArray().put("Audio"))
        if (suffix == "/Progress") body.put("EventName", action)
        request("Sessions/Playing$suffix", method = "POST", body = body)
    }

    fun watch(changed: () -> Unit, disconnected: () -> Unit): WebSocket {
        val endpoint = (account.endpoint.trimEnd('/') + "/embywebsocket").toHttpUrlOrNull()!!.newBuilder()
            .addQueryParameter("api_key", account.token).addQueryParameter("deviceId", account.device).build()
        return http.newWebSocket(Request.Builder().url(endpoint).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (runCatching { JSONObject(text).optString("MessageType") }.getOrNull() == "LibraryChanged") changed()
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = onMessage(webSocket, bytes.utf8())
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = disconnected()
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = disconnected()
        })
    }
}
