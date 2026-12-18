package app.echobay.music

import org.json.JSONArray
import org.json.JSONObject

val Account.keyId get() = "$base|$user"
val Account.shortName get() = base.substringAfter("://").substringBefore("/")

// The first encrypted profile is always the active one. Keep the old single-login format readable.
data class Profiles(val saved: List<Account> = emptyList()) {
    val current get() = saved.firstOrNull()
    fun activate(account: Account) = Profiles(listOf(account) + saved.filterNot { it.keyId == account.keyId })
    fun without(account: Account) = Profiles(saved.filterNot { it.keyId == account.keyId })

    fun encode(): String {
        val rows = JSONArray()
        saved.forEach { a ->
            rows.put(JSONObject().put("base", a.base).put("name", a.name).put("id", a.user).put("token", a.token))
        }
        return JSONObject().put("profiles", rows).toString()
    }

    companion object {
        fun decode(raw: String, device: String): Profiles {
            val obj = JSONObject(raw)
            val rows = obj.optJSONArray("profiles") ?: JSONArray().put(obj)
            return Profiles(List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                Account(row.getString("base"), row.getString("name"), row.getString("id"), row.getString("token"), device)
            }.distinctBy { it.keyId })
        }
    }
}
