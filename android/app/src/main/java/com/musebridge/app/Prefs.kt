package com.musebridge.app

import android.content.Context
import org.json.JSONObject

/**
 * Tiny wrapper around SharedPreferences for bridge settings.
 * Everything the user can change in MainActivity lives here.
 *
 * v1.3-notify: notification mode setting. When ON, a queued outbox
 * message does NOT wake the screen or launch the target app; instead a
 * tap-to-open notification is posted and injection runs once the user
 * brings the target app to the foreground. Default when unset: ON for
 * the partner channel, OFF for main (the research Muse keeps the wake path
 * byte-for-byte). An explicit toggle on the settings screen is stored
 * and always wins over the channel default.
 *
 * v1.2-partner: channel setting. "main" = legacy /bridge/inbox|outbox
 * (the research Muse, unchanged); "partner" = /bridge/partner/inbox|outbox.
 * Fresh installs preset to "partner"; a phone that already has settings
 * (e.g. the home phone upgrading over v1.1) resolves to "main" so an
 * upgrade can never silently move it onto Partner's channel.
 *
 * v1.1-ack additions (F-2/F-3/F-7/F-8):
 *  - seen-hash cap 300 -> 2000, with a commit() variant for the mark path
 *  - durable pending-inbox queue (at-least-once forwarding) and pending-ack set
 *  - persisted outboundHashes (echo guard survives restart)
 */
object Prefs {
    private const val FILE = "muse_bridge_prefs"

    const val KEY_FIREBASE_URL = "firebase_url"
    const val KEY_DB_SECRET = "db_secret"
    const val KEY_TARGET_PKG = "target_pkg"
    const val KEY_ENABLED = "enabled"
    const val KEY_CHANNEL = "channel"
    const val KEY_NOTIFICATION_MODE = "notification_mode"

    /** Outbox ids we already posted a tap-to-open notification for, so a
     *  service restart never re-notifies for the same message. */
    const val KEY_NOTIFIED_OUTBOX_IDS = "notified_outbox_ids"

    const val CHANNEL_MAIN = "main"
    const val CHANNEL_PARTNER = "partner"

    /** Last message-hash we forwarded, so we never send duplicates. */
    const val KEY_LAST_SEEN_HASHES = "last_seen_hashes"

    /** Echo guard: content-hash -> epoch-ms when WE injected that text. */
    const val KEY_OUTBOUND_HASHES = "outbound_hashes"

    /** Durable pending inbox forwards: one JSON object per entry. */
    const val KEY_PENDING_INBOX = "pending_inbox"

    /** Outbox ids whose ack (DELETE) failed and must be retried. */
    const val KEY_PENDING_ACKS = "pending_acks"

    /** One unsent inbox message. `key` is the per-bubble dedup key (F-3). */
    data class PendingItem(
        val key: String,
        val text: String,
        val ts: Long,
        val attempts: Int,
        val firstTs: Long,
        val lastAttemptTs: Long
    ) {
        fun toJson(): String = JSONObject()
            .put("key", key).put("text", text).put("ts", ts)
            .put("attempts", attempts).put("firstTs", firstTs)
            .put("lastAttemptTs", lastAttemptTs).toString()

        companion object {
            fun fromJson(s: String): PendingItem? = try {
                val o = JSONObject(s)
                PendingItem(
                    key = o.optString("key", ""),
                    text = o.optString("text", ""),
                    ts = o.optLong("ts", 0L),
                    attempts = o.optInt("attempts", 0),
                    firstTs = o.optLong("firstTs", 0L),
                    lastAttemptTs = o.optLong("lastAttemptTs", 0L)
                ).takeIf { it.key.isNotEmpty() && it.text.isNotEmpty() }
            } catch (_: Exception) { null }
        }
    }

    fun getFirebaseUrl(ctx: Context): String =
        prefs(ctx).getString(KEY_FIREBASE_URL, "")!!.trim().trimEnd('/')

    fun getDbSecret(ctx: Context): String =
        prefs(ctx).getString(KEY_DB_SECRET, "")!!.trim()

    fun getTargetPkg(ctx: Context): String =
        prefs(ctx).getString(KEY_TARGET_PKG, "com.meta.ai")!!.trim()

    /**
     * The bridge channel for this phone: CHANNEL_MAIN or CHANNEL_PARTNER.
     * Resolution when no channel has been stored yet (first run of v1.2):
     *  - existing settings present (Firebase URL/secret saved, or bridge
     *    was enabled) -> "main": this is an upgrade of a configured phone
     *    (the research-Muse phone), keep its legacy paths exactly.
     *  - no settings at all -> "partner": a fresh install (Partner's phone)
     *    is preset to the partner channel and cannot join the main channel by
     *    accident.
     * The resolved value is persisted immediately so later edits to the
     * URL/secret can never flip the channel.
     */
    fun getChannel(ctx: Context): String {
        val p = prefs(ctx)
        val stored = p.getString(KEY_CHANNEL, "")!!.trim().lowercase()
        if (stored == CHANNEL_MAIN || stored == CHANNEL_PARTNER) return stored
        val hasExistingSettings =
            p.getString(KEY_FIREBASE_URL, "")!!.isNotBlank() ||
            p.getString(KEY_DB_SECRET, "")!!.isNotBlank() ||
            p.getBoolean(KEY_ENABLED, false)
        val resolved = if (hasExistingSettings) CHANNEL_MAIN else CHANNEL_PARTNER
        p.edit().putString(KEY_CHANNEL, resolved).commit()
        return resolved
    }

    /** Firebase base path for a channel. Home keeps the legacy root. */
    fun channelBasePath(channel: String): String =
        if (channel == CHANNEL_PARTNER) "/bridge/partner" else "/bridge"

    /**
     * Notification mode (v1.3-notify). Unset -> channel default:
     * partner = ON (phone stays asleep, tap-to-open notification),
     * main = OFF (legacy wake-and-launch, unchanged). Once the user
     * toggles the settings switch, the stored value wins forever,
     * including across channel edits.
     */
    fun getNotificationMode(ctx: Context): Boolean {
        val p = prefs(ctx)
        if (p.contains(KEY_NOTIFICATION_MODE)) {
            return p.getBoolean(KEY_NOTIFICATION_MODE, false)
        }
        return getChannel(ctx) == CHANNEL_PARTNER
    }

    fun setNotificationMode(ctx: Context, v: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_NOTIFICATION_MODE, v).apply()

    fun getNotifiedOutboxIds(ctx: Context): MutableSet<String> =
        prefs(ctx).getStringSet(KEY_NOTIFIED_OUTBOX_IDS, emptySet())!!.toMutableSet()

    fun putNotifiedOutboxIds(ctx: Context, ids: Set<String>) {
        // Bound storage; outbox ids are unique per message and are removed
        // again after successful injection, so this stays tiny in practice.
        val trimmed = ids.toList().takeLast(500).toSet()
        prefs(ctx).edit().putStringSet(KEY_NOTIFIED_OUTBOX_IDS, trimmed).apply()
    }

    fun isEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, v: Boolean) =
        prefs(ctx).edit().putBoolean(KEY_ENABLED, v).apply()

    /** Saves settings; returns the channel actually stored. An invalid
     *  channel value keeps the currently resolved channel. */
    fun save(ctx: Context, url: String, secret: String, pkg: String,
             channel: String = getChannel(ctx),
             notificationMode: Boolean = getNotificationMode(ctx)): String {
        val ch = channel.trim().lowercase()
            .takeIf { it == CHANNEL_MAIN || it == CHANNEL_PARTNER }
            ?: getChannel(ctx)
        prefs(ctx).edit()
            .putString(KEY_FIREBASE_URL, url.trim().trimEnd('/'))
            .putString(KEY_DB_SECRET, secret.trim())
            .putString(KEY_TARGET_PKG, pkg.trim().ifEmpty { "com.meta.ai" })
            .putString(KEY_CHANNEL, ch)
            .putBoolean(KEY_NOTIFICATION_MODE, notificationMode)
            .apply()
        return ch
    }

    /** Rolling set of recently-seen message hashes (persisted so a reboot can't re-send). */
    fun getSeenHashes(ctx: Context): MutableSet<String> =
        prefs(ctx).getStringSet(KEY_LAST_SEEN_HASHES, emptySet())!!.toMutableSet()

    fun putSeenHashes(ctx: Context, hashes: Set<String>) {
        // keep only the newest 2000 to bound storage (F-3: was 300)
        val trimmed = hashes.toList().takeLast(2000).toSet()
        prefs(ctx).edit().putStringSet(KEY_LAST_SEEN_HASHES, trimmed).apply()
    }

    /** Synchronous variant: use on the mark-after-success path (F-3) so a
     *  process kill immediately after a successful forward cannot lose the mark. */
    fun putSeenHashesSync(ctx: Context, hashes: Set<String>) {
        val trimmed = hashes.toList().takeLast(2000).toSet()
        prefs(ctx).edit().putStringSet(KEY_LAST_SEEN_HASHES, trimmed).commit()
    }

    // ------------------------------------------------------- outboundHashes (F-7)
    fun getOutboundHashes(ctx: Context): MutableMap<String, Long> {
        val out = LinkedHashMap<String, Long>()
        for (e in prefs(ctx).getStringSet(KEY_OUTBOUND_HASHES, emptySet())!!) {
            val i = e.lastIndexOf('|')
            if (i > 0) {
                val ts = e.substring(i + 1).toLongOrNull() ?: continue
                out[e.substring(0, i)] = ts
            }
        }
        return out
    }

    fun putOutboundHashes(ctx: Context, hashes: Map<String, Long>) {
        val now = System.currentTimeMillis()
        val trimmed = hashes.entries
            .filter { now - it.value <= 15 * 60 * 1000L }
            .takeLast(2000)
            .map { "${it.key}|${it.value}" }.toSet()
        prefs(ctx).edit().putStringSet(KEY_OUTBOUND_HASHES, trimmed).apply()
    }

    fun putOutboundHashesSync(ctx: Context, hashes: Map<String, Long>) {
        val now = System.currentTimeMillis()
        val trimmed = hashes.entries
            .filter { now - it.value <= 15 * 60 * 1000L }
            .takeLast(2000)
            .map { "${it.key}|${it.value}" }.toSet()
        prefs(ctx).edit().putStringSet(KEY_OUTBOUND_HASHES, trimmed).commit()
    }

    // ------------------------------------------------------- pending inbox (F-2)
    fun getPendingInbox(ctx: Context): List<PendingItem> =
        prefs(ctx).getStringSet(KEY_PENDING_INBOX, emptySet())!!
            .mapNotNull { PendingItem.fromJson(it) }

    fun putPendingInbox(ctx: Context, items: List<PendingItem>) {
        val set = items.map { it.toJson() }.toSet()
        prefs(ctx).edit().putStringSet(KEY_PENDING_INBOX, set).apply()
    }

    fun addPendingInbox(ctx: Context, item: PendingItem) {
        val items = getPendingInbox(ctx).filter { it.key != item.key } + item
        putPendingInbox(ctx, items)
    }

    fun removePendingInbox(ctx: Context, key: String) {
        putPendingInbox(ctx, getPendingInbox(ctx).filter { it.key != key })
    }

    fun updatePendingInbox(ctx: Context, item: PendingItem) {
        val items = getPendingInbox(ctx).map { if (it.key == item.key) item else it }
        putPendingInbox(ctx, items)
    }

    // ------------------------------------------------------- pending acks (F-8e)
    fun getPendingAcks(ctx: Context): Set<String> =
        prefs(ctx).getStringSet(KEY_PENDING_ACKS, emptySet())!!.toSet()

    fun addPendingAck(ctx: Context, id: String) {
        val set = getPendingAcks(ctx) + id
        prefs(ctx).edit().putStringSet(KEY_PENDING_ACKS, set).apply()
    }

    fun removePendingAck(ctx: Context, id: String) {
        val set = getPendingAcks(ctx) - id
        prefs(ctx).edit().putStringSet(KEY_PENDING_ACKS, set).apply()
    }

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
