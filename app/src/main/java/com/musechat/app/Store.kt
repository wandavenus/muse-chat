package com.musechat.app

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import org.json.JSONArray
import org.json.JSONObject

/** Default relay (Memi's Cloudflare account). Rooms can override it. */
const val DEFAULT_RELAY = "https://muse-chat-relay.wandavenus25.workers.dev"

/** Grafit shades, carried over from the muse-multi-account UI framework. */
val PALETTE = intArrayOf(
    0xFF1C1917.toInt(),
    0xFF57534E.toInt(),
    0xFF78716C.toInt(),
    0xFF334155.toInt(),
    0xFF44403C.toInt(),
    0xFF1E293B.toInt(),
    0xFF6D655E.toInt(),
)

fun colorForName(name: String): Int {
    var hash = 0
    for (c in name) hash = hash * 31 + c.code
    return PALETTE[Math.floorMod(hash, PALETTE.size)]
}

object Prefs {
    private const val NAME = "muse_chat"

    fun get(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
}

/** Who you are in rooms: display name + avatar color, stored locally. */
object Identity {
    fun name(ctx: Context): String =
        Prefs.get(ctx).getString("identity_name", "")?.trim().orEmpty()
            .ifEmpty { "Memi" }

    fun color(ctx: Context): Int =
        Prefs.get(ctx).getInt("identity_color", colorForName(name(ctx)))

    fun save(ctx: Context, name: String, color: Int) {
        Prefs.get(ctx).edit()
            .putString("identity_name", name.trim())
            .putInt("identity_color", color)
            .apply()
    }
}

/**
 * One joined room. [token] is this device's participant token;
 * [adminToken] is only present for rooms created on this device and is
 * what mints invite tokens for other humans/agents.
 */
data class RoomEntry(
    val roomId: String,
    val name: String,
    val relay: String,
    val token: String,
    val adminToken: String = "",
    val lastOpenedAt: Long = 0L,
    val lastMessage: String = "",
) {
    fun initial(): String = name.trim().firstOrNull()?.uppercase() ?: "?"
    fun color(): Int = colorForName(name)
}

object RoomStore {
    private const val KEY = "rooms_json"

    fun loadAll(ctx: Context): MutableList<RoomEntry> {
        val raw = Prefs.get(ctx).getString(KEY, null)
        val out = mutableListOf<RoomEntry>()
        if (raw.isNullOrBlank()) return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out += RoomEntry(
                    roomId = o.getString("roomId"),
                    name = o.optString("name", "Room"),
                    relay = o.optString("relay", DEFAULT_RELAY),
                    token = o.getString("token"),
                    adminToken = o.optString("adminToken", ""),
                    lastOpenedAt = o.optLong("lastOpenedAt", 0L),
                    lastMessage = o.optString("lastMessage", ""),
                )
            }
        } catch (_: Exception) {
            // Corrupt registry: start empty rather than crash.
        }
        return out
    }

    fun saveAll(ctx: Context, list: List<RoomEntry>) {
        val arr = JSONArray()
        for (r in list) {
            arr.put(
                JSONObject().apply {
                    put("roomId", r.roomId)
                    put("name", r.name)
                    put("relay", r.relay)
                    put("token", r.token)
                    put("adminToken", r.adminToken)
                    put("lastOpenedAt", r.lastOpenedAt)
                    put("lastMessage", r.lastMessage)
                },
            )
        }
        Prefs.get(ctx).edit().putString(KEY, arr.toString()).apply()
    }

    fun upsert(ctx: Context, entry: RoomEntry) {
        val list = loadAll(ctx)
        val idx = list.indexOfFirst { it.roomId == entry.roomId && it.relay == entry.relay }
        if (idx >= 0) list[idx] = entry else list.add(entry)
        saveAll(ctx, list)
    }

    fun remove(ctx: Context, entry: RoomEntry) {
        saveAll(ctx, loadAll(ctx).filterNot {
            it.roomId == entry.roomId && it.relay == entry.relay
        })
    }
}

/** Light/Dark toggle, persisted. Default follows the system. */
object ThemeStore {
    private const val KEY = "theme_mode"
    private const val MODE_SYSTEM = 0
    private const val MODE_LIGHT = 1
    private const val MODE_DARK = 2

    fun apply(ctx: Context) {
        try {
            val mode = Prefs.get(ctx).getInt(KEY, MODE_SYSTEM)
            AppCompatDelegate.setDefaultNightMode(
                when (mode) {
                    MODE_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                    MODE_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                },
            )
        } catch (_: Exception) {
            // Theme must never crash startup.
        }
    }

    fun isNight(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    fun toggle(ctx: Context) {
        val next = if (isNight(ctx)) MODE_LIGHT else MODE_DARK
        Prefs.get(ctx).edit().putInt(KEY, next).apply()
        apply(ctx)
    }
}
