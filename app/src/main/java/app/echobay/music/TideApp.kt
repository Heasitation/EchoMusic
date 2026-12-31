package app.echobay.music

import android.app.Application
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import coil.ImageLoader
import coil.ImageLoaderFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class TideApp : Application(), ImageLoaderFactory {
    val prefs by lazy { getSharedPreferences("player", Context.MODE_PRIVATE) }
    val device by lazy { prefs.getString("device", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("device", it).apply()
    } }
    @Volatile var api: Emby? = null
        private set
    // The live timeline owns its original ID namespace, routes and HLS sessions.
    // Browsing another library must not reinterpret those IDs under another login.
    internal var queueOwner by mutableStateOf<Emby?>(null)
        private set
    internal val playbackApi get() = queueOwner ?: api

    // A future explicit Play must read the archive in the same namespace,
    // even after process death. Persist only ordered, opaque service tags.
    // Never reconstruct an absent account or save media URLs or credentials.
    internal fun bindQueue(owner: Emby?) {
        if (queueOwner === owner) return
        queueOwner = owner
        val route = owner?.let {
            it.account.mode.name + "|" + it.leaves.joinToString("|") { source -> source.tag }
        }
        prefs.edit().putString("queue.source",route).apply()
    }

    internal fun savedQueueSource(): Emby? {
        val parts = prefs.getString("queue.source",null)?.split('|') ?: return null
        val available = profiles.saved.map(::Emby).toMutableList()
        if (canReadSongs() && prefs.getBoolean("phone.enabled",false)) available.add(localSource(this))
        val sources = available.associateBy { it.tag }
        val leaves = parts.drop(1).map { sources[it] ?: return null }
        if (leaves.isEmpty() || leaves.distinct().size != leaves.size) return null
        val restored = if (parts.first() == SourceMode.ALL.name) combine(leaves).also { it.applyLabels(profiles) }
            else leaves.singleOrNull()?.takeIf { it.account.mode.name == parts.first() } ?: return null
        return api?.takeIf { it.account == restored.account } ?: restored
    }

    var profiles = Profiles()
        private set
    val client by lazy { Network.routedClient({
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
            caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
            else -> "other"
        }
    }) { url -> playbackApi?.authFor(url) } }
    // The player and the browser can display different users' covers on the same host.
    internal val coverClient by lazy { Network.routedClient { url ->
        val tag = url.queryParameter(ROUTE)
        if (tag == null) api?.authFor(url)
        else (api?.provider(tag) ?: queueOwner?.provider(tag))?.account
    } }
    val library by lazy { LibraryCache(java.io.File(cacheDir,"shelves"),java.io.File(noBackupFilesDir,"music-index"),::key) }
    internal val userLists by lazy { UserLists(java.io.File(noBackupFilesDir,"user-lists"), ::key) }
    internal val widgets by lazy { MusicWidgets(this) }
    internal val controls by lazy { PlaybackActions(this).apply { changed = { widgets.refresh() } } }
    internal val favoriteSync by lazy { FavoriteSync(getSharedPreferences("favorite-queue",0)) }
    val art by lazy { Artwork(this) }
    internal val playbackBusy = kotlinx.coroutines.flow.MutableStateFlow(false)
    internal suspend fun awaitPlaybackHeadroom() {
        playbackBusy.first { !it }
    }
    internal val buffer by lazy { QueueCache(this) }
    internal val diagnostics = PlaybackDiagnostics()
    internal val output = AudioOutput()
    internal val songLyrics = SongLyrics()
    val embedded = kotlinx.coroutines.flow.MutableStateFlow<Embedded?>(null)
    val work = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var previous: Job? = null

    override fun onCreate() {
        super.onCreate()
        profiles = runCatching {
            val encrypted = Base64.decode(prefs.getString("session", null) ?: return@runCatching Profiles(), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
            Profiles.decode(String(cipher.doFinal(encrypted, 12, encrypted.size - 12)), device)
        }.getOrDefault(Profiles())
        val mode = runCatching { SourceMode.valueOf(prefs.getString("source",null).orEmpty()) }.getOrDefault(SourceMode.SERVER)
        api = source(profiles, mode)
        queueOwner = savedQueueSource()
    }

    internal fun source(profiles: Profiles, mode: SourceMode): Emby? {
        val phone = if (canReadSongs() && (mode == SourceMode.PHONE || prefs.getBoolean("phone.enabled",false))) localSource(this) else null
        if (mode == SourceMode.ALL) {
            val members = profiles.aggregate
            if (members.isEmpty()) return phone
            return combine(members.map { Emby(it) } + listOfNotNull(phone)).apply { applyLabels(profiles) }
        }
        if (mode == SourceMode.PHONE && phone != null) return phone
        return profiles.current?.let { Emby(it) } ?: phone
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level in 10..15 || level >= 40) buffer.pressure()
    }

    fun store(next: Profiles, selected: Emby?) {
        val edit = prefs.edit().putString("source",selected?.account?.mode?.name)
        if (selected?.local != null) edit.putBoolean("phone.enabled",true)
        if (next != profiles) {
            if (next.current == null) edit.remove("session")
            else {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key())
                val encrypted = cipher.iv + cipher.doFinal(next.encode().toByteArray())
                edit.putString("session", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                    .putString("address", next.current?.base)
            }
        }
        edit.apply()
        profiles = next
        selected?.applyLabels(next)
        queueOwner?.takeUnless { it === selected }?.applyLabels(next)
        api = selected
        widgets.refresh()
    }

    private fun key(): SecretKey {
        val vault = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "echobay.session"
        return vault.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
            generateKey()
        }
    }

    // Queue events in order, including the stop event before explicit logout.
    fun submit(action: suspend () -> Unit) {
        val prior = previous
        previous = work.launch {
            prior?.join()
            runCatching { action() }
        }
    }

    override fun newImageLoader() = ImageLoader.Builder(this).okHttpClient(coverClient)
        .diskCache { coil.disk.DiskCache.Builder().directory(java.io.File(cacheDir, "covers"))
            .maxSizeBytes(80L * 1024 * 1024).build() }.build()
}
