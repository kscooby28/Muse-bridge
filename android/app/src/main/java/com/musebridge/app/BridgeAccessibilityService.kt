package com.musebridge.app

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * The heart of the bridge. Two jobs, one service:
 *
 *  1. OBSERVE — watch the target app's (the other Muse app's) chat screen,
 *     detect new incoming messages heuristically, forward each once to the
 *     Firebase database (PUT /bridge/inbox).
 *  2. INJECT — poll Firebase (GET /bridge/outbox) for coordinator's replies and
 *     type them into the target app's chat input via accessibility actions.
 *     Only THIS service can act on another app's windows, so injection
 *     must live here, not in a plain Service.
 *
 * Everything is defensive: the target app's exact package name and view IDs
 * are unknown, so we find text nodes heuristically, diff against what we've
 * already seen, and never let an unexpected layout crash us.
 *
 * v1.3-notify: notification mode (Prefs.getNotificationMode; default ON
 * for partner channel, OFF for home). When ON and the target app is not
 * already foreground (screen off / locked / another app in front), the
 * service does NOT wake the screen or launch the target; it posts one
 * tap-to-open notification (no message content, VISIBILITY_PRIVATE) and
 * injection runs on the normal poll once the user opens the target.
 * Polling adapts: 2 s screen-on, 20 s screen-off in notification mode.
 * Home mode (notification mode OFF) keeps the wake path unchanged.
 *
 * v1.1-ack (F-1..F-8):
 *  F-1 trailing-edge debounce (300 ms) + catch-up rescan from the poll loop.
 *  F-2 mark-seen only AFTER a successful forward; durable pending queue
 *      with retry + backoff; drop only on success / max-age / max-attempts.
 *  F-3 per-bubble dedup key (index + thread + content + neighbour hash);
 *      persisted cap 300 -> 2000 (Prefs); per-bubble ts/sequence.
 *  F-4 separate executors for inbox-forward / outbox-ack / diag; backoff
 *      via ScheduledExecutorService, never Thread.sleep on a network executor.
 *  F-5 collision-proof inbox ids (FirebaseClient: m<ts>_<seq>_<UUID>).
 *  F-6 scroll-and-rescan for buried messages (connect + idle), position
 *      restored; never while the chat is actively used; findScrollable
 *      prefers the scrollable containing the compose input.
 *  F-7 outboundHashes persisted + restored; fail-loud foreground promotion;
 *      boot receiver + battery-exemption request; drain (not shutdownNow)
 *      on unbind.
 *  F-8 outbox robustness: sort (ts,id); sleep-and-continue in the 8 s
 *      deadline; verify-before-ack; tapAtCenter fallback; durable failed
 *      acks; skip-and-ack blanks; MIN_MSG_LEN 3 -> 1.
 */
class BridgeAccessibilityService : AccessibilityService() {

    // F-4: one executor per lane — a stuck forward can no longer block acks/diag.
    private val inboxNet = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bridge-inbox").apply { isDaemon = true }
    }
    private val ackNet = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bridge-ack").apply { isDaemon = true }
    }
    private val diagNet = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bridge-diag").apply { isDaemon = true }
    }
    private val retryScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "bridge-retry").apply { isDaemon = true }
        }

    private lateinit var pollThread: HandlerThread
    private lateinit var pollHandler: Handler
    private val mainHandler = Handler(Looper.getMainLooper())

    private val seenHashes = LinkedHashSet<String>()          // forwarded incoming
    private val outboundHashes = LinkedHashMap<String, Long>() // texts WE injected (echo guard)
    private val forwardInFlight = synchronizedSet(mutableSetOf<String>())

    private var lastScanAt = 0L
    private var lastActivityAt = 0L          // any event from the target app
    private var lastForwardTs = 0L           // monotonic per-bubble ts (F-3)
    private var emptyScanStreak = 0
    private var lastScrollRescanAt = 0L
    private var isScrollRescanRunning = false
    @Volatile private var isInjecting = false

    // v1.3-notify: tap-to-open notification state. The signature of the
    // pending-id set last posted, so the 2 s/20 s poll never re-posts
    // (and never re-alerts) for an unchanged batch. Persisted notified
    // ids live in Prefs so a restart doesn't re-notify either.
    private var lastNotifiedSignature: String? = null
    private var messageNotificationShown = false

    // F-1: trailing-edge debounce state (runs on the main handler).
    private var scanScheduled = false
    private val debounceRunnable = Runnable {
        scanScheduled = false
        try { scanForNewMessages() } catch (e: Exception) {
            BridgeLog.d(TAG, "debounced scan failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "bridge"
        private const val POLL_MS = 2_000L
        // v1.3-notify: screen-off poll in notification mode. 20 s keeps
        // notification latency under ~30 s while cutting Firebase polls
        // (and radio wakeups) 10x versus the 2 s screen-on cadence.
        private const val POLL_MS_SCREEN_OFF_NOTIFY = 20_000L
        private const val MIN_MSG_LEN = 1          // F-8g: was 3 ("OK"/"hi" dropped)
        private const val ECHO_WINDOW_MS = 15 * 60 * 1000L
        private const val NOTIF_ID = 42
        private const val WARN_NOTIF_ID = 43
        private const val MSG_NOTIF_ID = 44
        private const val CHANNEL_ID = "muse_bridge_status"
        private const val MSG_CHANNEL_ID = "muse_bridge_messages"
        private const val DEBOUNCE_MS = 300L       // F-1 trailing edge
        private const val IDLE_MS = 10_000L        // F-6: no activity for this long = idle
        private const val MAX_SCROLL_STEPS = 20
        private const val SCROLL_STEP_DELAY_MS = 400L
        private const val SCROLL_RESCAN_MIN_GAP_MS = 60_000L
        private const val MAX_PENDING_ATTEMPTS = 20
        private const val MAX_PENDING_AGE_MS = 7L * 24 * 60 * 60 * 1000L // 7 days

        /** Tiny blocklist of obvious UI chrome — kept minimal on purpose:
         *  we'd rather forward one extra string than miss a real message.
         *  F-8g: "cancel" removed — it is a plausible real message. */
        private val UI_CHROME = setOf(
            "send", "attach", "microphone", "new chat", "search",
            "main", "chats", "settings", "voice input"
        )
        private val TIME_RE = Regex("""^\d{1,2}:\d{2}(\s?[APap][Mm])?$""")
    }

    // ------------------------------------------------------------ lifecycle
    override fun onServiceConnected() {
        BridgeLog.init(this)
        BridgeLog.d(TAG, "accessibility service connected (v1.3-notify, " +
                "channel=${Prefs.getChannel(this)}, " +
                "notificationMode=${Prefs.getNotificationMode(this)})")

        pollThread = HandlerThread("bridge-poll").also { it.start() }
        pollHandler = Handler(pollThread.looper)
        pollHandler.post(pollRunnable)

        synchronized(seenHashes) {
            seenHashes.addAll(Prefs.getSeenHashes(this))
        }
        // F-7: restore the echo guard — a restart must not re-forward our own texts.
        synchronized(outboundHashes) {
            outboundHashes.clear()
            outboundHashes.putAll(Prefs.getOutboundHashes(this))
            pruneOutbound(System.currentTimeMillis())
        }
        if (!promoteToForeground()) {
            // F-7 fail-loud: the old code silently continued ("more killable").
            BridgeLog.d(TAG, "FATAL-ISH: foreground promotion FAILED — service WILL be " +
                    "killed by the OS; grant the notification permission in MainActivity")
            warnUser("Muse Bridge may be killed", "Foreground failed — grant notification permission")
        }
        requestBatteryExemption()
        // F-2: retry anything left pending from before a kill/restart.
        drainPendingDue()
        drainPendingAcks()
        // F-6: one-shot catch-up scroll-and-rescan shortly after (re)connect.
        mainHandler.postDelayed({ startScrollRescan(force = true) }, 3_000L)
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        BridgeLog.d(TAG, "accessibility service unbound — draining, not dropping work (F-7)")
        try { pollHandler.removeCallbacksAndMessages(null) } catch (_: Exception) {}
        try { mainHandler.removeCallbacks(debounceRunnable) } catch (_: Exception) {}
        try { pollThread.quitSafely() } catch (_: Exception) {}
        // Persist state synchronously before anything else goes away.
        try {
            synchronized(seenHashes) { Prefs.putSeenHashesSync(this, seenHashes) }
            synchronized(outboundHashes) { Prefs.putOutboundHashesSync(this, outboundHashes) }
        } catch (_: Exception) {}
        // F-7: shutdown() (not shutdownNow()) — queued forwards/acks are
        // allowed to finish, and anything still unsent is already durable
        // in the Prefs pending queue, so it will be retried on reconnect.
        inboxNet.shutdown()
        ackNet.shutdown()
        diagNet.shutdown()
        retryScheduler.shutdown()
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        BridgeLog.d(TAG, "interrupt requested")
    }

    /** Returns true on success. F-7: callers must treat false as fail-loud. */
    private fun promoteToForeground(): Boolean {
        return try {
            val nm = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Muse Bridge", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val notif: Notification = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Muse Bridge active")
                .setContentText("Watching the other Muse's chat")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (e: Exception) {
            BridgeLog.d(TAG, "foreground promote FAILED: ${e.message}")
            false
        }
    }

    private fun warnUser(title: String, text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Muse Bridge", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val notif: Notification = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(title).setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .build()
            nm.notify(WARN_NOTIF_ID, notif)
        } catch (_: Exception) {}
    }

    /** F-7: ask for the battery-optimisation exemption (Doze kills the bridge). */
    private fun requestBatteryExemption() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                BridgeLog.d(TAG, "battery: requested ignore-optimisations exemption")
            }
        } catch (e: Exception) {
            BridgeLog.d(TAG, "battery exemption request failed (ask in MainActivity): ${e.message}")
        }
    }

    // -------------------------------------------------------------- events
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (event == null) return
            if (!Prefs.isEnabled(this)) return
            val target = Prefs.getTargetPkg(this)
            if (target.isBlank()) return
            if (event.packageName?.toString() != target) return
            // Any activity in the target app resets the idle clock (F-6).
            lastActivityAt = System.currentTimeMillis()

            when (event.eventType) {
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    // F-1: trailing-edge debounce — schedule ONE scan ~300 ms
                    // after the burst settles instead of dropping events that
                    // arrive < 800 ms after the previous scan.
                    scheduleTrailingScan()
                }
            }
        } catch (e: Exception) {
            BridgeLog.d(TAG, "event handling failed (non-fatal): ${e.message}")
        }
    }

    private fun scheduleTrailingScan() {
        if (scanScheduled) return
        scanScheduled = true
        mainHandler.postDelayed(debounceRunnable, DEBOUNCE_MS)
    }

    private fun isIdle(): Boolean =
        !isInjecting && System.currentTimeMillis() - lastActivityAt >= IDLE_MS

    // ------------------------------------------------------------ observe
    /**
     * Scan the visible chat for new bubbles. Returns how many NEW (not yet
     * seen/pending) bubbles were queued for forwarding.
     * F-2: nothing is marked seen here — the mark happens only after the
     * Firebase PUT succeeds (see forwardPendingItem).
     */
    private fun scanForNewMessages(): Int {
        val target = Prefs.getTargetPkg(this)
        val root = rootInActiveWindow ?: return 0
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        var newCount = 0
        try {
            if (root.packageName?.toString() != target) return 0
            val texts = collectChatTexts(root, nodes)
            val threadSig = computeThreadSig(root)
            val nowBase = System.currentTimeMillis()
            lastScanAt = nowBase
            pruneOutbound(nowBase)
            for ((index, raw) in texts.withIndex()) {
                val norm = raw.trim()
                if (norm.length < MIN_MSG_LEN) continue
                if (isUiChrome(norm)) continue
                // F-3: per-bubble key = position + thread + content + neighbour
                // hash. Identical bubbles at different positions are different
                // keys, so a repeated reply is forwarded twice, not dropped.
                val prev = texts.getOrNull(index - 1).orEmpty()
                val next = texts.getOrNull(index + 1).orEmpty()
                val key = sha256("$index|$threadSig|$norm|${sha256("$prev|$next")}")
                val alreadySeen = synchronized(seenHashes) { seenHashes.contains(key) }
                if (alreadySeen) continue
                val contentHash = sha256(norm)
                if (isOutboundEcho(contentHash)) {
                    // Our own injected text: never forward it, but remember
                    // the key so it is not re-examined on every scan.
                    synchronized(seenHashes) {
                        if (seenHashes.add(key)) Prefs.putSeenHashes(this, seenHashes)
                    }
                    BridgeLog.d(TAG, "skip echo of our own injected text (${norm.take(40)}…)")
                    continue
                }
                if (Prefs.getPendingInbox(this).any { it.key == key }) continue // already queued
                // F-3: each bubble gets its own ts (monotonic, never shared).
                val ts = synchronized(this) {
                    val t = maxOf(nowBase + index, lastForwardTs + 1)
                    lastForwardTs = t
                    t
                }
                val item = Prefs.PendingItem(
                    key = key, text = norm, ts = ts,
                    attempts = 0, firstTs = nowBase, lastAttemptTs = 0L
                )
                Prefs.addPendingInbox(this, item)
                newCount++
                BridgeLog.d(TAG, "new incoming (${norm.length} chars): ${norm.take(80)}")
                forwardPendingItem(item)
            }
        } catch (e: Exception) {
            BridgeLog.d(TAG, "scan failed (non-fatal): ${e.message}")
        } finally {
            for (n in nodes) {
                if (n !== root) { try { n.recycle() } catch (_: Exception) {} }
            }
            try { root.recycle() } catch (_: Exception) {}
        }
        // F-6: if scans keep finding nothing new, do an idle scroll-and-rescan.
        if (newCount == 0) {
            emptyScanStreak++
            if (emptyScanStreak >= 5 &&
                System.currentTimeMillis() - lastScrollRescanAt >= SCROLL_RESCAN_MIN_GAP_MS
            ) {
                emptyScanStreak = 0
                startScrollRescan()
            }
        } else {
            emptyScanStreak = 0
        }
        return newCount
    }

    /** Best-effort thread identity: hash of the topmost title-like text node.
     *  Included in the dedup key (F-3/F-6) so texts from a different
     *  conversation do not collide with this chat's bubbles. "unknown" when
     *  no title node is found — the key still works, just without thread separation. */
    private fun computeThreadSig(root: AccessibilityNodeInfo): String {
        val height = try { resources.displayMetrics.heightPixels } catch (_: Exception) { 0 }
        val topLimit = if (height > 0) (height * 0.15).toInt() else 200
        val visited = mutableListOf<AccessibilityNodeInfo>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var sig = "unknown"
        try {
            while (q.isNotEmpty()) {
                val n = q.removeFirst()
                visited.add(n)
                try {
                    val t = n.text?.toString().orEmpty().trim()
                    if (t.length in 2..60 && !isUiChrome(t)) {
                        val b = android.graphics.Rect()
                        n.getBoundsInScreen(b)
                        if (!b.isEmpty && b.top < topLimit) {
                            sig = sha256(t)
                            break
                        }
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        for (n in visited) if (n !== root) { try { n.recycle() } catch (_: Exception) {} }
        for (n in q) try { n.recycle() } catch (_: Exception) {}
        return sig
    }

    /**
     * Heuristic chat-text extraction. Prefer the scrollable message list
     * (RecyclerView/ListView/ScrollView); fall back to the whole tree.
     * Returns texts in document order. Collected nodes go into [out] so the
     * caller can recycle them.
     */
    private fun collectChatTexts(
        root: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>
    ): List<String> {
        val scope = findScrollable(root) ?: root
        val texts = mutableListOf<String>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(scope)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            out.add(n)
            try {
                val t = n.text?.toString()
                // Leaf-ish text node: has text and no text-bearing children
                // (we still walk children; duplicates are deduped by hash).
                // Never treat the compose box as chat content: our injected
                // text sits in the editable input between typing and send.
                if (!t.isNullOrBlank() && !n.isEditable) texts.add(t)
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { stack.add(it) }
                }
            } catch (_: Exception) {
                // a single bad node must not kill the walk
            }
        }
        return texts
    }

    /** Bounds of the compose input, or null. All visited nodes are recycled. */
    private fun findInputBounds(root: AccessibilityNodeInfo): android.graphics.Rect? {
        val visited = mutableListOf<AccessibilityNodeInfo>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var found: android.graphics.Rect? = null
        while (q.isNotEmpty() && found == null) {
            val n = q.removeFirst()
            visited.add(n)
            try {
                val cls = n.className?.toString() ?: ""
                if (n.isEditable || cls.contains("EditText")) {
                    val b = android.graphics.Rect()
                    n.getBoundsInScreen(b)
                    if (!b.isEmpty) found = b
                } else {
                    for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
                }
            } catch (_: Exception) {}
        }
        for (n in visited) if (n !== root) { try { n.recycle() } catch (_: Exception) {} }
        for (n in q) try { n.recycle() } catch (_: Exception) {}
        return found
    }

    /**
     * F-6: find the chat list scrollable. Collects ALL scrollables and
     * prefers the one whose bounds contain the compose input (the chat
     * list + input live in one scrolling container); otherwise the largest
     * scrollable. The caller owns the returned node and must recycle it.
     */
    private fun findScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val inputBounds = findInputBounds(root)
        val visited = mutableListOf<AccessibilityNodeInfo>()
        val scrollables = mutableListOf<AccessibilityNodeInfo>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        while (q.isNotEmpty()) {
            val n = q.removeFirst()
            visited.add(n)
            try {
                if (n !== root && n.isScrollable) scrollables.add(n)
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            } catch (_: Exception) {}
        }
        if (scrollables.isEmpty()) {
            for (n in visited) if (n !== root) { try { n.recycle() } catch (_: Exception) {} }
            for (n in q) try { n.recycle() } catch (_: Exception) {}
            return null
        }
        val chosen = if (inputBounds != null) {
            scrollables.firstOrNull { s ->
                try {
                    val b = android.graphics.Rect()
                    s.getBoundsInScreen(b)
                    b.contains(inputBounds.centerX(), inputBounds.centerY())
                } catch (_: Exception) { false }
            }
        } else null
            ?: scrollables.maxByOrNull { s ->
                try {
                    val b = android.graphics.Rect()
                    s.getBoundsInScreen(b)
                    b.width() * b.height()
                } catch (_: Exception) { 0 }
            }
        for (n in visited) {
            if (n !== chosen && n !== root) { try { n.recycle() } catch (_: Exception) {} }
        }
        for (n in q) try { n.recycle() } catch (_: Exception) {}
        return chosen
    }

    private fun isUiChrome(norm: String): Boolean {
        val low = norm.lowercase()
        if (low in UI_CHROME) return true
        if (TIME_RE.matches(norm)) return true
        return false
    }

    private fun isOutboundEcho(hash: String): Boolean =
        synchronized(outboundHashes) { outboundHashes.containsKey(hash) }

    private fun pruneOutbound(now: Long) = synchronized(outboundHashes) {
        val before = outboundHashes.size
        outboundHashes.entries.removeIf { now - it.value > ECHO_WINDOW_MS }
        if (outboundHashes.size != before) {
            try { Prefs.putOutboundHashes(this, outboundHashes) } catch (_: Exception) {}
        }
    }

    // ------------------------------------------- F-2 durable forward (at-least-once)
    private fun forwardPendingItem(item: Prefs.PendingItem) {
        if (!forwardInFlight.add(item.key)) return // already attempting this bubble
        inboxNet.execute {
            val client = FirebaseClient(Prefs.getFirebaseUrl(this), Prefs.getDbSecret(this), Prefs.getChannel(this))
            val seq = (item.key.hashCode() and 0x7fffffff) % 10_000
            FirebaseClient.withBackoffAsync(maxAttempts = 4, block = {
                client.postInbox(if (Prefs.getChannel(this) == Prefs.CHANNEL_PARTNER) "partner-muse" else "other-muse", item.text, item.ts, seq)
            }) { r ->
                forwardInFlight.remove(item.key)
                when (r) {
                    is FirebaseClient.Result.Ok -> {
                        // F-2: mark seen ONLY now, after a successful PUT.
                        synchronized(seenHashes) {
                            seenHashes.add(item.key)
                            Prefs.putSeenHashesSync(this, seenHashes)
                        }
                        Prefs.removePendingInbox(this, item.key)
                        BridgeLog.d(TAG, "forwarded to firebase id=${r.value}")
                    }
                    is FirebaseClient.Result.Err -> handleForwardFailure(item, r.reason)
                }
            }
        }
    }

    private fun handleForwardFailure(item: Prefs.PendingItem, reason: String) {
        val now = System.currentTimeMillis()
        val updated = item.copy(attempts = item.attempts + 1, lastAttemptTs = now)
        if (updated.attempts >= MAX_PENDING_ATTEMPTS || now - updated.firstTs > MAX_PENDING_AGE_MS) {
            Prefs.removePendingInbox(this, item.key)
            BridgeLog.d(TAG, "forward DROPPED after ${updated.attempts} attempts " +
                    "(max-age/max-attempts): ${item.text.take(40)} — $reason")
            return
        }
        Prefs.updatePendingInbox(this, updated)
        val delayMs = retryDelayMs(updated.attempts)
        BridgeLog.d(TAG, "forward FAILED (attempt ${updated.attempts}, retry in ${delayMs}ms): $reason")
        retryScheduler.schedule({ forwardPendingItem(updated) }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun retryDelayMs(attempts: Int): Long {
        // 2s, 4s, 8s, 16s, 32s, capped at 60s.
        var d = 2_000L
        repeat((attempts - 1).coerceAtLeast(0)) { d = (d * 2).coerceAtMost(60_000L) }
        return d
    }

    /** Retry pending items whose backoff has elapsed (called from the poll loop). */
    private fun drainPendingDue() {
        val now = System.currentTimeMillis()
        for (item in Prefs.getPendingInbox(this)) {
            if (item.attempts >= MAX_PENDING_ATTEMPTS || now - item.firstTs > MAX_PENDING_AGE_MS) {
                Prefs.removePendingInbox(this, item.key)
                BridgeLog.d(TAG, "pending dropped (max-age/max-attempts): ${item.text.take(40)}")
                continue
            }
            if (item.lastAttemptTs == 0L || now - item.lastAttemptTs >= retryDelayMs(item.attempts.coerceAtLeast(1))) {
                forwardPendingItem(item)
            }
        }
    }

    // ------------------------------------------- F-6 scroll-and-rescan
    private fun startScrollRescan(force: Boolean = false) {
        if (isScrollRescanRunning) return
        // v1.3-notify: never scroll the chat while the screen is off in
        // notification mode (phone stays asleep until the user taps).
        if (Prefs.getNotificationMode(this) && !isScreenInteractive()) return
        if (!force && System.currentTimeMillis() - lastScrollRescanAt < SCROLL_RESCAN_MIN_GAP_MS) return
        if (!isIdle()) {
            BridgeLog.d(TAG, "scroll-rescan skipped: chat is being actively used")
            return
        }
        val target = Prefs.getTargetPkg(this)
        val root = rootInActiveWindow ?: return
        try {
            if (root.packageName?.toString() != target) return
            val sc = findScrollable(root)
            if (sc == null) return
            try { sc.recycle() } catch (_: Exception) {}
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
        isScrollRescanRunning = true
        BridgeLog.d(TAG, "scroll-rescan: walking to top of chat (idle)")
        scrollBackwardStep(0)
    }

    private fun scrollBackwardStep(done: Int) {
        if (done >= MAX_SCROLL_STEPS) {
            scrollForwardStep(done)
            return
        }
        if (!isIdle()) {
            BridgeLog.d(TAG, "scroll-rescan aborted: user became active — restoring position")
            scrollForwardStep(done)
            return
        }
        mainHandler.postDelayed({
            if (!isScrollRescanRunning) return@postDelayed
            val target = Prefs.getTargetPkg(this)
            val root = rootInActiveWindow ?: run { finishScrollRescan(); return@postDelayed }
            try {
                if (root.packageName?.toString() != target) { finishScrollRescan(); return@postDelayed }
                val sc = findScrollable(root) ?: run { finishScrollRescan(); return@postDelayed }
                try {
                    if (!sc.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                        scrollForwardStep(done) // reached the top
                    } else {
                        scanForNewMessages()
                        scrollBackwardStep(done + 1)
                    }
                } finally {
                    try { sc.recycle() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                BridgeLog.d(TAG, "scroll-rescan step failed: ${e.message}")
                finishScrollRescan()
            } finally {
                try { root.recycle() } catch (_: Exception) {}
            }
        }, SCROLL_STEP_DELAY_MS)
    }

    private fun scrollForwardStep(remaining: Int) {
        if (remaining <= 0) {
            finishScrollRescan()
            return
        }
        mainHandler.postDelayed({
            if (!isScrollRescanRunning) return@postDelayed
            val target = Prefs.getTargetPkg(this)
            val root = rootInActiveWindow ?: run { finishScrollRescan(); return@postDelayed }
            try {
                if (root.packageName?.toString() != target) { finishScrollRescan(); return@postDelayed }
                val sc = findScrollable(root) ?: run { finishScrollRescan(); return@postDelayed }
                try {
                    sc.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    scanForNewMessages()
                    scrollForwardStep(remaining - 1)
                } finally {
                    try { sc.recycle() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                BridgeLog.d(TAG, "scroll-rescan restore failed: ${e.message}")
                finishScrollRescan()
            } finally {
                try { root.recycle() } catch (_: Exception) {}
            }
        }, SCROLL_STEP_DELAY_MS)
    }

    private fun finishScrollRescan() {
        isScrollRescanRunning = false
        lastScrollRescanAt = System.currentTimeMillis()
        emptyScanStreak = 0
        BridgeLog.d(TAG, "scroll-rescan done")
    }

    // ------------------------------------------------------------- inject
    private val pollRunnable = object : Runnable {
        override fun run() {
            try {
                pollOnce()
                // F-1: catch-up rescan every poll (2 s) — a bubble that arrived
                // with no further accessibility event is still picked up.
                // F-2/F-8e: retry durable pending work.
                drainPendingDue()
                drainPendingAcks()
                // v1.3-notify: no chat to scan while the screen is off in
                // notification mode — skip the catch-up scan (battery).
                if (!(Prefs.getNotificationMode(this@BridgeAccessibilityService) &&
                        !isScreenInteractive())) {
                    mainHandler.post {
                        try { scanForNewMessages() } catch (e: Exception) {
                            BridgeLog.d(TAG, "catch-up scan failed: ${e.message}")
                        }
                    }
                }
            } catch (e: Exception) {
                BridgeLog.d(TAG, "poll crashed (non-fatal): ${e.message}")
            }
            try { pollHandler.postDelayed(this, nextPollDelayMs()) } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------- v1.3-notify helpers
    private fun isScreenInteractive(): Boolean = try {
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
    } catch (_: Exception) { true }

    private fun isKeyguardLocked(): Boolean = try {
        (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
    } catch (_: Exception) { false }

    /**
     * True only when injection can run right now without waking anything:
     * screen on, phone unlocked, and the target app is the active window.
     * (rootInActiveWindow can still report the target while the screen is
     * off, so the screen/lock checks are not optional.)
     */
    private fun isTargetForeground(): Boolean {
        if (!isScreenInteractive() || isKeyguardLocked()) return false
        val target = Prefs.getTargetPkg(this)
        return try {
            rootInActiveWindow?.packageName?.toString() == target
        } catch (_: Exception) { false }
    }

    /** Adaptive poll: notification mode slows down while the screen is
     *  off; every other case keeps the legacy 2 s cadence exactly. */
    private fun nextPollDelayMs(): Long =
        if (Prefs.getNotificationMode(this) && !isScreenInteractive()) {
            POLL_MS_SCREEN_OFF_NOTIFY
        } else {
            POLL_MS
        }

    /**
     * Post or update the single tap-to-open notification for [pendingIds].
     * Dedupe rules:
     *  - same pending set as last post -> do nothing (no storm, no re-alert);
     *  - every id already in the persisted notified set (e.g. after a
     *    service restart, or the user dismissed it) -> do not re-notify;
     *  - otherwise post/update once with the total pending count and
     *    persist the ids as notified.
     * No message content is ever put in the notification.
     */
    private fun postOrUpdateMessageNotification(
        pendingIds: List<String>,
        force: Boolean = false
    ) {
        if (pendingIds.isEmpty()) return
        val signature = pendingIds.sorted().joinToString(",")
        if (!force && signature == lastNotifiedSignature) return
        val alreadyNotified = Prefs.getNotifiedOutboxIds(this)
        val hasNew = pendingIds.any { it !in alreadyNotified }
        if (!force && !hasNew) {
            lastNotifiedSignature = signature
            BridgeLog.d(TAG, "notify: ${pendingIds.size} pending already notified — not re-posting")
            return
        }
        // Fail loud, don't mark notified: if notifications are off the
        // post would silently vanish and dedupe would swallow the retry.
        try {
            val nmCheck = getSystemService(NotificationManager::class.java)
            val channelBlocked = Build.VERSION.SDK_INT >= 26 &&
                nmCheck.getNotificationChannel(MSG_CHANNEL_ID)?.importance ==
                    NotificationManager.IMPORTANCE_NONE
            if (!nmCheck.areNotificationsEnabled() || channelBlocked) {
                BridgeLog.d(TAG, "notify: notifications DISABLED for Muse Bridge — " +
                        "${pendingIds.size} message(s) waiting, grant notification permission")
                return
            }
        } catch (_: Exception) {}
        lastNotifiedSignature = signature
        try {
            val nm = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel(
                    MSG_CHANNEL_ID, "Muse Bridge messages",
                    NotificationManager.IMPORTANCE_HIGH
                )
                ch.lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                nm.createNotificationChannel(ch)
            }
            val target = Prefs.getTargetPkg(this)
            val launch = packageManager.getLaunchIntentForPackage(target)
                ?.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
                ?: Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pendingIntent = PendingIntent.getActivity(
                this, MSG_NOTIF_ID, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val isPartner = Prefs.getChannel(this) == Prefs.CHANNEL_PARTNER
            val title = if (isPartner) "Message from the coordinator" else "Message from coordinator"
            val tapText = if (isPartner) "Tap to open Muse" else "Tap to open Muse"
            val text = if (pendingIds.size == 1) tapText
                else "${pendingIds.size} messages waiting — $tapText"
            val notif: Notification = Notification.Builder(this, MSG_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .build()
            nm.notify(MSG_NOTIF_ID, notif)
            messageNotificationShown = true
            Prefs.putNotifiedOutboxIds(this, alreadyNotified + pendingIds)
            BridgeLog.d(TAG, "notify: posted tap-to-open notification " +
                    "(${pendingIds.size} pending, screen left asleep)")
        } catch (e: Exception) {
            BridgeLog.d(TAG, "notify: posting failed: ${e.message}")
        }
    }

    /** Clear the tap-to-open notification and forget [doneIds] as notified. */
    private fun clearMessageNotification(doneIds: Collection<String> = emptyList()) {
        try {
            getSystemService(NotificationManager::class.java).cancel(MSG_NOTIF_ID)
        } catch (_: Exception) {}
        messageNotificationShown = false
        lastNotifiedSignature = null
        if (doneIds.isNotEmpty()) {
            val remaining = Prefs.getNotifiedOutboxIds(this) - doneIds.toSet()
            Prefs.putNotifiedOutboxIds(this, remaining)
        }
    }

    private fun pollOnce() {
        if (!Prefs.isEnabled(this)) return
        val client = FirebaseClient(Prefs.getFirebaseUrl(this), Prefs.getDbSecret(this), Prefs.getChannel(this))
        val res = try {
            client.getOutbox()
        } catch (e: Exception) {
            BridgeLog.d(TAG, "poll error: ${e.message}")
            return
        }
        when (res) {
            is FirebaseClient.Result.Err -> {
                BridgeLog.d(TAG, "poll: ${res.reason}")
            }
            is FirebaseClient.Result.Ok -> {
                if (res.value.isEmpty()) {
                    // Nothing pending: any tap-to-open notification is stale.
                    if (messageNotificationShown || lastNotifiedSignature != null) {
                        clearMessageNotification(Prefs.getNotifiedOutboxIds(this))
                    }
                    return
                }
                // getOutbox() already sorts by (ts, id); sort again defensively.
                val sorted = res.value.sortedWith(compareBy({ it.ts }, { it.id }))
                val injectable = sorted.filter {
                    !it.text.startsWith("DIAG_TREE") && it.text.isNotBlank()
                }
                val hasInjectable = sorted.any { !it.text.startsWith("DIAG_TREE") }
                // v1.3-notify: notification mode + target not already
                // foreground -> post tap-to-open notification and stop.
                // No wake lock, no screen wake, no launch. Injection runs
                // on a later poll once the user opens the target app.
                if (Prefs.getNotificationMode(this) && injectable.isNotEmpty() &&
                    !isTargetForeground()
                ) {
                    // Blank poison entries still get skip-and-acked.
                    for (m in sorted) {
                        if (m.text.isBlank() && !m.text.startsWith("DIAG_TREE")) {
                            BridgeLog.d(TAG, "outbox: blank entry ${m.id} — skip-and-ack")
                            ackDelivered(client, m.id)
                        }
                    }
                    postOrUpdateMessageNotification(injectable.map { it.id })
                    return
                }
                // Home mode keeps the legacy wake trigger exactly;
                // notification mode only foregrounds for real messages
                // (blank/diag entries never wake the screen).
                val needsForeground =
                    if (Prefs.getNotificationMode(this)) injectable.isNotEmpty()
                    else hasInjectable
                if (needsForeground && !wakeAndForeground()) {
                    BridgeLog.d(TAG, "poll: could not foreground target, retry next poll")
                    return
                }
                isInjecting = true
                val injectedIds = mutableListOf<String>()
                val failedIds = mutableListOf<String>()
                try {
                    for (m in sorted) {
                        if (m.text.startsWith("DIAG_TREE")) {
                            BridgeLog.d(TAG, "diag: dumping UI tree")
                            dumpUiTree(client)
                            ackDelivered(client, m.id)
                            continue
                        }
                        // F-8f: blank entries are poison — skip-and-ack, never retry forever.
                        if (m.text.isBlank()) {
                            BridgeLog.d(TAG, "outbox: blank entry ${m.id} — skip-and-ack")
                            ackDelivered(client, m.id)
                            continue
                        }
                        BridgeLog.d(TAG, "injecting reply (${m.text.length} chars)")
                        // Record the echo guard BEFORE typing: the observe path can
                        // see our text in the compose box (TYPE_VIEW_TEXT_CHANGED)
                        // before injectText returns. Recording late caused our own
                        // sends to be forwarded back as "other-muse" echoes.
                        rememberOutbound(m.text)
                        if (injectText(m.text)) {
                            injectedIds.add(m.id)
                            ackDelivered(client, m.id)
                        } else {
                            failedIds.add(m.id)
                            BridgeLog.d(TAG, "inject failed — will retry next poll (id=${m.id})")
                        }
                    }
                    // v1.3-notify: clear/update the tap-to-open notification
                    // after successful injection.
                    if (injectedIds.isNotEmpty()) {
                        if (failedIds.isEmpty()) {
                            clearMessageNotification(injectedIds)
                        } else {
                            val remaining = Prefs.getNotifiedOutboxIds(this) -
                                injectedIds.toSet()
                            Prefs.putNotifiedOutboxIds(this, remaining)
                            if (messageNotificationShown) {
                                // Force: update the count even though the
                                // remaining ids were already notified.
                                postOrUpdateMessageNotification(failedIds, force = true)
                            }
                        }
                    }
                } finally {
                    isInjecting = false
                    releaseWake()
                }
            }
        }
    }

    /** F-8e: a failed ack is persisted and retried — never just logged. */
    private fun ackDelivered(client: FirebaseClient, id: String) {
        ackNet.execute {
            FirebaseClient.withBackoffAsync(maxAttempts = 3, block = {
                client.ackOutbox(id)
            }) { r ->
                when (r) {
                    is FirebaseClient.Result.Ok -> {
                        Prefs.removePendingAck(this, id)
                        BridgeLog.d(TAG, "acked $id")
                    }
                    is FirebaseClient.Result.Err -> {
                        Prefs.addPendingAck(this, id)
                        BridgeLog.d(TAG, "ack FAILED for $id (persisted, will retry): ${r.reason}")
                    }
                }
            }
        }
    }

    private fun drainPendingAcks() {
        val ids = Prefs.getPendingAcks(this)
        if (ids.isEmpty()) return
        val client = FirebaseClient(Prefs.getFirebaseUrl(this), Prefs.getDbSecret(this), Prefs.getChannel(this))
        for (id in ids) ackDelivered(client, id)
    }

    private fun rememberOutbound(text: String) = synchronized(outboundHashes) {
        outboundHashes[sha256(text.trim())] = System.currentTimeMillis()
        pruneOutbound(System.currentTimeMillis())
        try { Prefs.putOutboundHashes(this, outboundHashes) } catch (_: Exception) {}
    }

    /**
     * Ensure the phone is awake and the target app is foregrounded so
     * injection can run unattended (e.g. overnight while the screen is off).
     * Acquires a wake lock that turns the screen on, launches the target
     * app, and waits for it to come forward. The caller MUST call
     * [releaseWake] when done. Returns true if the target is foregrounded.
     */
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    private fun wakeAndForeground(): Boolean {
        val target = Prefs.getTargetPkg(this)
        // Already there? Nothing to do.
        try {
            if (rootInActiveWindow?.packageName?.toString() == target) return true
        } catch (_: Exception) {}
        return try {
            val pm = getSystemService(android.content.Context.POWER_SERVICE)
                    as android.os.PowerManager
            // Drop any stale lock first.
            try { wakeLock?.release() } catch (_: Exception) {}
            wakeLock = pm.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        android.os.PowerManager.ON_AFTER_RELEASE,
                "musebridge:inject"
            ).apply {
                // Hold long enough for launch + inject; released explicitly.
                acquire(60_000L)
            }
            BridgeLog.d(TAG, "wake: screen on, launching $target")
            val launch = packageManager.getLaunchIntentForPackage(target)
            if (launch == null) {
                BridgeLog.d(TAG, "wake: no launch intent for $target")
                return false
            }
            launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                // Bring existing task forward if it's already running.
                launch.addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            } catch (_: Exception) {}
            startActivity(launch)
            // Wait for the target to actually come forward.
            val deadline = System.currentTimeMillis() + 6000
            while (System.currentTimeMillis() < deadline) {
                try {
                    if (rootInActiveWindow?.packageName?.toString() == target) {
                        BridgeLog.d(TAG, "wake: target foregrounded")
                        return true
                    }
                } catch (_: Exception) {}
                try { Thread.sleep(400) } catch (_: InterruptedException) { return false }
            }
            BridgeLog.d(TAG, "wake: target did not come forward in time")
            false
        } catch (e: Exception) {
            BridgeLog.d(TAG, "wake failed: ${e.message}")
            false
        }
    }

    private fun releaseWake() {
        try { wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }

    private fun sleepQuiet(ms: Long) {
        // Only used on the poll/inject thread for UI polling waits — never on
        // a network executor and never as network backoff (F-4).
        try { Thread.sleep(ms) } catch (_: InterruptedException) { }
    }

    /** True when [text] already appears as a chat bubble (first 40 chars). */
    private fun verifySent(text: String): Boolean {
        val needle = text.trim().take(40)
        if (needle.isEmpty()) return false
        val target = Prefs.getTargetPkg(this)
        val root = rootInActiveWindow ?: return false
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        try {
            if (root.packageName?.toString() != target) return false
            val texts = collectChatTexts(root, nodes)
            return texts.any { it.contains(needle) || needle.contains(it.trim().take(40)) }
        } catch (_: Exception) {
            return false
        } finally {
            for (n in nodes) if (n !== root) { try { n.recycle() } catch (_: Exception) {} }
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    /** F-8c: give the bubble a moment to render, then check up to 3 times. */
    private fun verifySentWithRetries(text: String): Boolean {
        repeat(3) {
            if (verifySent(text)) return true
            sleepQuiet(500)
        }
        return false
    }

    /**
     * Type [text] into the target app's chat input and tap send.
     * F-8b: transient states sleep-and-continue inside the 8 s deadline
     * instead of returning false immediately. F-8c: returns true only if
     * the input cleared AND the sent text appears as a bubble. F-8d: falls
     * back to the gesture tap (tapAtCenter) when ACTION_CLICK doesn't clear
     * the input. A pre-check avoids re-typing a message that already landed
     * as a bubble (e.g. after an unverified send on the previous poll).
     */
    private fun injectText(text: String): Boolean {
        val target = Prefs.getTargetPkg(this)
        if (verifySent(text)) {
            BridgeLog.d(TAG, "inject: text already present as a bubble — treating as sent")
            return true
        }
        val deadline = System.currentTimeMillis() + 8000
        var attempt = 0
        BridgeLog.d(TAG, "inject: START len=${text.length} target=$target")
        while (System.currentTimeMillis() < deadline) {
            attempt++
            val root = rootInActiveWindow
            if (root == null) {
                BridgeLog.d(TAG, "inject: attempt $attempt - no active window (screen off?)")
                sleepQuiet(300)
                continue
            }
            try {
                if (root.packageName?.toString() != target) {
                    BridgeLog.d(TAG, "inject: attempt $attempt - foreground=" +
                            "${root.packageName} (want $target)")
                    sleepQuiet(300)
                    continue
                }
                val input = findEditable(root)
                if (input == null) {
                    BridgeLog.d(TAG, "inject: attempt $attempt - no editable input found")
                    sleepQuiet(300)
                    continue
                }
                try {
                    val cur = try { input.text?.toString().orEmpty() } catch (_: Exception) { "" }
                    try {
                        val ib = android.graphics.Rect()
                        input.getBoundsInScreen(ib)
                        BridgeLog.d(TAG, "inject: attempt $attempt - input bounds=$ib " +
                                "curLen=${cur.length} wantLen=${text.length}")
                    } catch (_: Exception) {}
                    if (cur != text) {
                        val args = Bundle().apply {
                            putCharSequence(
                                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
                            )
                        }
                        if (!input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                            BridgeLog.d(TAG, "inject: ACTION_SET_TEXT failed")
                            sleepQuiet(300)
                            continue
                        }
                        BridgeLog.d(TAG, "inject: attempt $attempt - text set, focusing")
                        try {
                            input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        } catch (_: Exception) {}
                        sleepQuiet(300)
                    } else {
                        BridgeLog.d(TAG, "inject: attempt $attempt - text already in box")
                    }
                    logButtonCandidates(root, input, attempt)
                    var foundBy = "none"
                    var send = findSendButtonNearInput(root, input)
                    if (send != null) foundBy = "positional" else {
                        send = findSendButton(root)
                        if (send != null) foundBy = "label"
                    }
                    if (send == null) {
                        BridgeLog.d(TAG, "inject: attempt $attempt - no send button yet, waiting")
                        sleepQuiet(300)
                        continue
                    }
                    try {
                        if (!send.isEnabled) {
                            BridgeLog.d(TAG, "inject: attempt $attempt - button found by " +
                                    "$foundBy but DISABLED, waiting")
                            sleepQuiet(300)
                            continue
                        }
                        try {
                            val b = android.graphics.Rect()
                            send.getBoundsInScreen(b)
                            val lbl = (send.text?.toString() ?: "") + "/" +
                                    (send.contentDescription?.toString() ?: "")
                            BridgeLog.d(TAG, "inject: attempt $attempt - tapping " +
                                    "(by $foundBy) cls=${send.className} " +
                                    "label='$lbl' bounds=$b enabled=${send.isEnabled} " +
                                    "clickable=${send.isClickable}")
                        } catch (_: Exception) {}
                        val clicked = send.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        BridgeLog.d(TAG, "inject: attempt $attempt - click performed=$clicked")
                        sleepQuiet(1200)
                        var cleared = isInputCleared(target, text)
                        BridgeLog.d(TAG, "inject: attempt $attempt - input cleared=$cleared")
                        if (!cleared) {
                            // F-8d: gesture fallback — the previously dead tapAtCenter().
                            BridgeLog.d(TAG, "inject: attempt $attempt - ACTION_CLICK did not " +
                                    "clear input, trying gesture tap")
                            tapAtCenter(send)
                            sleepQuiet(1200)
                            cleared = isInputCleared(target, text)
                            BridgeLog.d(TAG, "inject: attempt $attempt - after gesture, " +
                                    "input cleared=$cleared")
                        }
                        if (cleared) {
                            // F-8c: verify the bubble before claiming success.
                            if (verifySentWithRetries(text)) {
                                BridgeLog.d(TAG, "inject: SENT+VERIFIED via $foundBy " +
                                        "on attempt $attempt")
                                return true
                            }
                            BridgeLog.d(TAG, "inject: attempt $attempt - input cleared " +
                                    "but bubble not seen; will re-check next poll")
                            sleepQuiet(300)
                            continue
                        }
                        BridgeLog.d(TAG, "inject: attempt $attempt - not cleared, retrying")
                        sleepQuiet(300)
                        continue
                    } finally {
                        try { send.recycle() } catch (_: Exception) {}
                    }
                } finally {
                    try { input.recycle() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                BridgeLog.d(TAG, "inject crashed (non-fatal, continuing in deadline): ${e.message}")
                sleepQuiet(300)
                continue
            } finally {
                try { root.recycle() } catch (_: Exception) {}
            }
        }
        BridgeLog.d(TAG, "inject: timed out after $attempt attempts")
        return false
    }

    /**
     * Diagnostic: log the top clickable candidates on the input row so we
     * can see what the button picker is choosing between.
     */
    private fun logButtonCandidates(
        root: AccessibilityNodeInfo,
        input: AccessibilityNodeInfo,
        attempt: Int
    ) {
        try {
            val ib = android.graphics.Rect()
            input.getBoundsInScreen(ib)
            if (ib.isEmpty) return
            val cands = mutableListOf<Triple<String, String, android.graphics.Rect>>()
            val b = android.graphics.Rect()
            val q: ArrayDeque<AccessibilityNodeInfo> = ArrayDeque()
            q.add(root)
            var depth = 0
            while (q.isNotEmpty() && depth < 4000) {
                depth++
                val n = q.removeFirst()
                try {
                    if (n.isClickable) {
                        n.getBoundsInScreen(b)
                        val overlapsRow = b.bottom > ib.top && b.top < ib.bottom
                        if (overlapsRow && b.centerX() > ib.centerX() && !b.isEmpty) {
                            val lbl = (n.text?.toString() ?: "") + "/" +
                                    (n.contentDescription?.toString() ?: "")
                            cands.add(Triple(
                                n.className?.toString() ?: "?",
                                lbl,
                                android.graphics.Rect(b)
                            ))
                        }
                    }
                    for (i in 0 until n.childCount) {
                        val c = n.getChild(i)
                        if (c != null) q.add(c)
                    }
                } catch (_: Exception) {
                }
            }
            cands.sortByDescending { it.third.centerX() }
            BridgeLog.d(TAG, "inject: attempt $attempt - " +
                    "${cands.size} clickable candidates right of input:")
            for ((i, c) in cands.take(4).withIndex()) {
                BridgeLog.d(TAG, "inject:   candidate[$i] cls=${c.first} " +
                        "label='${c.second}' bounds=${c.third}")
            }
        } catch (e: Exception) {
            BridgeLog.d(TAG, "inject: candidate scan failed: ${e.message}")
        }
    }

    /**
     * Tap the center of [node] with a real touch gesture (indistinguishable
     * from a finger tap). More reliable than ACTION_CLICK for apps that
     * ignore programmatic clicks.
     */
    private fun tapAtCenter(node: AccessibilityNodeInfo): Boolean {
        val b = android.graphics.Rect()
        try {
            node.getBoundsInScreen(b)
        } catch (_: Exception) {
            return false
        }
        if (b.isEmpty) return false
        return try {
            val path = android.graphics.Path().apply {
                moveTo(b.centerX().toFloat(), b.centerY().toFloat())
            }
            val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 80)
            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(stroke).build()
            val latch = java.util.concurrent.CountDownLatch(1)
            val ok = booleanArrayOf(false)
            dispatchGesture(gesture,
                object : android.accessibilityservice.AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: android.accessibilityservice.GestureDescription?) {
                        ok[0] = true
                        latch.countDown()
                    }

                    override fun onCancelled(gestureDescription: android.accessibilityservice.GestureDescription?) {
                        latch.countDown()
                    }
                }, null)
            if (!ok[0]) BridgeLog.d(TAG, "inject: gesture dispatch rejected")
            try {
                latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                return false
            }
            ok[0]
        } catch (e: Exception) {
            BridgeLog.d(TAG, "inject: gesture tap failed: ${e.message}")
            false
        }
    }

    /** True when our text is gone from the compose box (message was sent). */
    private fun isInputCleared(target: String, text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            if (root.packageName?.toString() != target) return false
            val input = findEditable(root) ?: return false
            try {
                val cur = try { input.text?.toString().orEmpty() } catch (_: Exception) { "" }
                // Sent = box empty, or our exact text no longer in it.
                // (A mere newline appended by Enter does NOT count.)
                val cleared = cur.isBlank() || !cur.contains(text.trim())
                if (!cleared) {
                    BridgeLog.d(TAG, "inject: input still holds " +
                            "'${cur.take(40)}' (want '${text.take(40)}')")
                }
                return cleared
            } finally {
                try { input.recycle() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            return false
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    private fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var fallback: AccessibilityNodeInfo? = null
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        while (q.isNotEmpty()) {
            val n = q.removeFirst()
            try {
                val cls = n.className?.toString() ?: ""
                if (n.isEditable || cls.contains("EditText")) {
                    if (n.isFocused) return n
                    if (fallback == null) fallback = n
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            } catch (_: Exception) {}
        }
        return fallback
    }

    private fun findSendButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        while (q.isNotEmpty()) {
            val n = q.removeFirst()
            try {
                // NEVER match an editable node: the compose field itself can
                // contain the word "send" (e.g. "send-tap issue"), which used
                // to make us tap the text box instead of the button.
                if (n.isEditable) {
                    for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
                    continue
                }
                val label = ((n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: ""))
                if (n.isClickable && label.contains("send", ignoreCase = true)) return n
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            } catch (_: Exception) {}
        }
        return null
    }

    /**
     * Fallback for icon-only send buttons with no "send" label: the rightmost
     * clickable node on the same row as the chat input. Class names are NOT
     * filtered — chat apps (React Native/Compose) often use custom views.
     * (Note: nodes found during the walk are not recycled here, matching
     * findSendButton — the caller recycles the returned node and its root.)
     */
    private fun findSendButtonNearInput(
        root: AccessibilityNodeInfo,
        input: AccessibilityNodeInfo
    ): AccessibilityNodeInfo? {
        val inputBounds = android.graphics.Rect()
        try {
            input.getBoundsInScreen(inputBounds)
        } catch (_: Exception) {
            return null
        }
        if (inputBounds.isEmpty) return null
        var best: AccessibilityNodeInfo? = null
        var bestRight = Int.MIN_VALUE
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        while (q.isNotEmpty()) {
            val n = q.removeFirst()
            try {
                // Skip the input itself and any editable node — the send
                // button is never a text field.
                if (n !== input && n.isClickable && !n.isEditable) {
                    val b = android.graphics.Rect()
                    n.getBoundsInScreen(b)
                    val overlapsRow = b.top < inputBounds.bottom && b.bottom > inputBounds.top
                    val isMeaningfulSize = b.width() > 24 && b.height() > 24
                    if (overlapsRow && isMeaningfulSize &&
                        b.centerX() > inputBounds.centerX() && b.right > bestRight
                    ) {
                        best = n
                        bestRight = b.right
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            } catch (_: Exception) {}
        }
        if (best != null) BridgeLog.d(TAG, "inject: using nearby send button")
        return best
    }

    /**
     * Remote diagnostic: dump clickable/editable/labeled nodes of the target
     * app's current screen to Firebase (/bridge/diag). Triggered by an outbox
     * message starting with "DIAG_TREE". Lets coordinator see the real send
     * button instead of guessing at selectors.
     */
    private fun dumpUiTree(client: FirebaseClient) {
        val target = Prefs.getTargetPkg(this)
        val root = rootInActiveWindow ?: run {
            BridgeLog.d(TAG, "diag: no active window")
            return
        }
        try {
            if (root.packageName?.toString() != target) {
                BridgeLog.d(TAG, "diag: target app not in foreground")
                return
            }
            val sb = StringBuilder()
            val q = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            q.add(root to 0)
            var count = 0
            while (q.isNotEmpty() && count < 250) {
                val (n, d) = q.removeFirst()
                try {
                    val cls = n.className?.toString() ?: ""
                    val text = (n.text?.toString() ?: "").take(60)
                    val desc = (n.contentDescription?.toString() ?: "").take(60)
                    if (n.isClickable || n.isEditable || text.isNotBlank() || desc.isNotBlank()) {
                        val b = android.graphics.Rect()
                        try { n.getBoundsInScreen(b) } catch (_: Exception) {}
                        sb.append("d$d click=${n.isClickable} edit=${n.isEditable} ")
                            .append("cls=${cls.substringAfterLast('.')} ")
                            .append("text='$text' desc='$desc' bounds=$b\n")
                        count++
                    }
                    if (d < 14) {
                        for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it to d + 1) }
                    }
                } catch (_: Exception) {}
            }
            val payload = sb.toString()
            BridgeLog.d(TAG, "diag: posting ${payload.length} chars, $count nodes")
            diagNet.execute {
                FirebaseClient.withBackoffAsync(maxAttempts = 4, block = {
                    client.postDiag("ui_tree", payload)
                }) { r ->
                    when (r) {
                        is FirebaseClient.Result.Ok -> BridgeLog.d(TAG, "diag posted")
                        is FirebaseClient.Result.Err -> BridgeLog.d(TAG, "diag FAILED: ${r.reason}")
                    }
                }
            }
        } catch (e: Exception) {
            BridgeLog.d(TAG, "diag crashed (non-fatal): ${e.message}")
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    // ---------------------------------------------------------------- util
    private fun sha256(s: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun <T> synchronizedSet(set: MutableSet<T>): MutableSet<T> =
        java.util.Collections.synchronizedSet(set)
}
