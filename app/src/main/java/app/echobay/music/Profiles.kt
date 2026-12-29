package app.echobay.music

import org.json.JSONArray
import org.json.JSONObject

val Account.keyId get() = "$base|$user"
val Account.shortName get() = base.substringAfter("://").substringBefore("/")

// The first encrypted profile is always the active one. Keep the old single-login format readable.
data class Profiles(
    val saved: List<Account> = emptyList(),
    private val aliases: Map<String,String> = emptyMap(),
    private val hidden: Set<String> = emptySet()
) {
    val aggregate get() = saved.filterNot { it.keyId in hidden }

    fun withAggregate(selected: Set<String>): Profiles {
        if (saved.none { it.keyId in selected }) return this
        return copy(hidden = saved.map { it.keyId }.toSet() - selected)
    }

    val current get() = saved.firstOrNull()
    fun activate(account: Account) = copy(saved = listOf(account) + saved.filterNot { it.keyId == account.keyId })
    fun without(account: Account) = copy(
        saved = saved.filterNot { it.keyId == account.keyId },
        aliases = aliases - account.keyId, hidden = hidden - account.keyId
    )

    fun replaceLines(account: Account, lines: ServerLines) = copy(
        saved = saved.map { if (it.keyId == account.keyId) it.copy(lines = lines) else it }
    )

    fun alias(account: Account) = aliases[account.keyId].orEmpty()
    fun rename(account: Account, value: String): Profiles {
        if (saved.none { it.keyId == account.keyId }) return this
        val text = value.trim().replace(Regex("[\\r\\n]+"), " ")
        return copy(aliases = if (text.isEmpty()) aliases - account.keyId else aliases + (account.keyId to text))
    }

    fun title(account: Account) = if (account.mode == SourceMode.SERVER)
        alias(account).ifEmpty { account.shortName }
    else if (account.mode == SourceMode.ALL && hidden.isNotEmpty()) "聚合 · 已选来源" else account.name

    // Short labels are also used outside the picker, where there is no second line for the username.
    fun label(account: Account): String {
        val title = title(account)
        val same = saved.filter { title(it).equals(title, ignoreCase = true) }
        if (same.size < 2) return title
        if (same.count { it.shortName == account.shortName } == 1) return "$title · ${account.shortName}"
        if (same.count { it.name == account.name } == 1) return "$title · ${account.name}"
        return "$title · ${account.base.substringAfter("://").trimEnd('/')}"
    }

    fun encode(): String {
        val rows = JSONArray()
        saved.forEach { a ->
            rows.put(JSONObject().put("base", a.base).put("name", a.name).put("id", a.user).put("token", a.token)
                .put("canTranscodeAudio",a.canTranscodeAudio).put("usePortal",a.usePortal)
                .put("aggregate",a.keyId !in hidden).put("alias", aliases[a.keyId]).put("lines", a.lines.json()))
        }
        return JSONObject().put("profiles", rows).toString()
    }

    companion object {
        fun decode(raw: String, device: String): Profiles {
            val obj = JSONObject(raw)
            val rows = obj.optJSONArray("profiles") ?: JSONArray().put(obj)
            val aliases = mutableMapOf<String,String>()
            val hidden = mutableSetOf<String>()
            val saved = List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                val account = Account(row.getString("base"), row.getString("name"), row.getString("id"), row.getString("token"), device,
                    ServerLines.decode(row.optJSONObject("lines"), row.getString("base")),
                    canTranscodeAudio = row.optBoolean("canTranscodeAudio",true), usePortal = row.optBoolean("usePortal"))
                if (!row.optBoolean("aggregate",true)) hidden.add(account.keyId)
                val alias = row.optString("alias").trim()
                if (alias.isNotEmpty()) aliases[account.keyId] = alias
                account
            }.distinctBy { it.keyId }
            return Profiles(saved, aliases, hidden)
        }
    }
}
