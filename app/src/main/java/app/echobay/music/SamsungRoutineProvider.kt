package app.echobay.music

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.*
import kotlinx.coroutines.*

private const val ROUTINES_PERMISSION = "com.samsung.android.permission.sdk.routines.v3.ACCESS_ROUTINES"
private const val ROUTINES_PACKAGE = "com.samsung.android.app.routines"

internal fun routineAction(request: Bundle): PlaybackAction? {
    if (request.getString("type") != "action") return null
    val tag = request.getString("tag") ?: return null
    return PlaybackAction.entries.firstOrNull { "echomusic_" + it.id == tag }
}

// One UI Modes and Routines v3 provider protocol. These commands have no
// parameters, expose no media data and never try to reverse a previous action.
open class SamsungRoutineProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val app = context?.applicationContext as? TideApp ?: return null
        // ContentProvider.call must perform its own permission check. A package
        // check also keeps non-Samsung devices with a custom permission safe.
        if (app.checkCallingPermission(ROUTINES_PERMISSION) != PackageManager.PERMISSION_GRANTED ||
            callingPackage != ROUTINES_PACKAGE) return null
        val request = extras ?: return null
        val action = routineAction(request) ?: return null
        fun result(code: Int) = Bundle().apply { putInt("resultInt",code) }
        return when (method) {
            "isSupport" -> result(1)
            "isValid" -> result(if (app.api != null || action == PlaybackAction.PAUSE) 1 else -2)
            "getCurrentParam" -> Bundle().apply { putString("parameterValues","{}") }
            "getLabelParam" -> Bundle().apply { putString("labelParams","") }
            "performAction" -> {
                val ok = if (Looper.myLooper() == Looper.getMainLooper()) false else try {
                    runBlocking { withTimeout(8000) { app.controls.execute(action) } }
                } catch (_: Exception) { false }
                result(if (ok) 1 else -2).apply { putLong("instanceId",request.getLong("instanceId")) }
            }
            else -> null
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
