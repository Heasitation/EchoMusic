package app.echobay.music

import android.app.Application
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import coil.ImageLoader
import coil.ImageLoaderFactory
import kotlinx.coroutines.*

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
    var profiles = Profiles()
        private set
    val client by lazy { Network.streamClient { api?.account } }
    val library by lazy { LibraryCache(java.io.File(cacheDir, "shelves"), ::key) }
    val art by lazy { Artwork(this) }
    internal val buffer by lazy { QueueCache(this) }
    internal val output = AudioOutput()
    val embedded = kotlinx.coroutines.flow.MutableStateFlow<Embedded?>(null)
    val work = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var previous: Job? = null

    override fun onCreate() {
        super.onCreate()
        profiles = runCatching {
            val encrypted = Base64.decode(prefs.getString("session", null) ?: return, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
            Profiles.decode(String(cipher.doFinal(encrypted, 12, encrypted.size - 12)), device)
        }.getOrDefault(Profiles())
        api = profiles.current?.let { Emby(it) }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level in 10..15 || level >= 40) buffer.pressure()
    }

    fun store(next: Profiles) {
        val edit = prefs.edit()
        if (next.current == null) edit.remove("session")
        else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val encrypted = cipher.iv + cipher.doFinal(next.encode().toByteArray())
            edit.putString("session", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString("address", next.current?.base)
        }
        edit.apply()
        profiles = next
        if (api?.account != next.current) api = next.current?.let { Emby(it) }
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

    override fun newImageLoader() = ImageLoader.Builder(this).okHttpClient(client)
        .diskCache { coil.disk.DiskCache.Builder().directory(java.io.File(cacheDir, "covers"))
            .maxSizeBytes(80L * 1024 * 1024).build() }.build()
}
