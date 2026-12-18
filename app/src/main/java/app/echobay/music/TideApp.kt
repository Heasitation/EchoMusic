package app.echobay.music

import android.app.Application
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import coil.ImageLoader
import coil.ImageLoaderFactory
import kotlinx.coroutines.*
import org.json.JSONObject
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
    val client by lazy { Network.streamClient { api?.account } }
    val work = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var previous: Job? = null

    override fun onCreate() {
        super.onCreate()
        api = runCatching {
            val encrypted = Base64.decode(prefs.getString("session", null) ?: return, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
            val data = JSONObject(String(cipher.doFinal(encrypted, 12, encrypted.size - 12)))
            Emby(Account(data.getString("base"), data.getString("name"), data.getString("id"),
                data.getString("token"), device))
        }.getOrNull()
    }

    fun save(account: Account?) {
        if (account == null) {
            api = null
            prefs.edit().remove("session").apply()
            return
        }
        val json = JSONObject().put("base", account.base).put("name", account.name)
            .put("id", account.user).put("token", account.token)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.iv + cipher.doFinal(json.toString().toByteArray())
        prefs.edit().putString("session", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .putString("address", account.base).apply()
        api = Emby(account)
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
        .diskCache(null).build()
}
