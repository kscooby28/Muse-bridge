package com.musebridge.app

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Minimal client for Firebase Realtime Database over its plain REST API.
 * Uses HttpURLConnection on purpose — no Firebase SDK needed.
 *
 * Message bus layout, per channel (v1.2-partner):
 *   home  (legacy, the research Muse): /bridge/inbox/<msgId>, /bridge/outbox/<msgId>
 *   partner (Partner's phone):       /bridge/partner/inbox/<msgId>,
 *                                /bridge/partner/outbox/<msgId>
 *   inbox  = {from, text, ts}   phone -> coordinator
 *   outbox = {text, ts}         coordinator -> phone
 *
 * Auth: the database secret as ?auth= query param (rules require auth != null).
 * The secret lives in Prefs and is never logged.
 *
 * v1.1-ack (F-4/F-5/F-8a):
 *  - inbox IDs are collision-proof: m<ts>_<seq>_<UUID> (F-5)
 *  - getOutbox() returns entries sorted by (ts, id) (F-8a)
 *  - backoff never uses Thread.sleep: withBackoffAsync schedules retries
 *    on a ScheduledExecutorService; the synchronous withBackoff below is
 *    kept only for callers that already run on their own thread (e.g. the
 *    MainActivity connection test) and it too waits via a latch, not sleep.
 */
class FirebaseClient(
    private val baseUrl: String,
    private val secret: String,
    channel: String = Prefs.CHANNEL_MAIN
) {
    /** "/bridge" for home (legacy), "/bridge/partner" for Partner. */
    private val basePath: String = Prefs.channelBasePath(channel)

    data class InboxMessage(val id: String, val from: String, val text: String, val ts: Long)
    data class OutboxMessage(val id: String, val text: String, val ts: Long)

    /** Result wrapper so callers can distinguish "no network" from "server said no". */
    sealed class Result<out T> {
        data class Ok<T>(val value: T) : Result<T>()
        data class Err(val reason: String) : Result<Nothing>()
    }

    // ------------------------------------------------------------ low level
    private fun authedUrl(path: String): String? {
        if (baseUrl.isBlank() || secret.isBlank()) return null
        val enc = try {
            URLEncoder.encode(secret, "UTF-8")
        } catch (e: Exception) {
            return null
        }
        return baseUrl + path + ".json?auth=" + enc
    }

    /**
     * Raw request. Returns Ok(response body text) on HTTP 2xx, Err otherwise.
     * A Firebase "null" body (empty path) counts as Ok("null") — callers decide.
     */
    private fun request(method: String, path: String, body: JSONObject?): Result<String> {
        val urlStr = authedUrl(path) ?: return Result.Err("firebase URL/secret not set")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = 10_000
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    OutputStreamWriter(outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = try {
                    BufferedReader(InputStreamReader(conn.errorStream, Charsets.UTF_8)).use { it.readText() }
                } catch (_: Exception) { "" }
                return Result.Err("HTTP $code on $path ${errBody.take(120)}")
            }
            val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            Result.Ok(text)
        } catch (e: Exception) {
            Result.Err("${e.javaClass.simpleName}: ${e.message}")
        } finally {
            conn?.disconnect()
        }
    }

    // ------------------------------------------------------------ endpoints
    /**
     * Phone -> firebase: a message observed in the other Muse's chat.
     * F-5: id = m<ts>_<per-scan sequence>_<UUID> — two bubbles in one scan
     * can never share an id, and a UUID collision is negligible.
     */
    fun postInbox(from: String, text: String, ts: Long, seq: Int = 0): Result<String> {
        val id = "m${ts}_${seq}_${UUID.randomUUID()}"
        val body = JSONObject().put("from", from).put("text", text).put("ts", ts)
        return when (val r = request("PUT", "$basePath/inbox/$id", body)) {
            is Result.Ok -> Result.Ok(id)
            is Result.Err -> r
        }
    }

    /** Phone -> firebase: diagnostic dump (UI tree, etc). Overwrites previous. */
    fun postDiag(kind: String, payload: String): Result<String> {
        val body = JSONObject().put("kind", kind).put("ts", System.currentTimeMillis())
            .put("payload", payload)
        return when (val r = request("PUT", "$basePath/diag", body)) {
            is Result.Ok -> Result.Ok("diag")
            is Result.Err -> r
        }
    }

    /** coordinator -> phone direction: fetch queued replies (caller deletes each after injecting). */
    fun getOutbox(): Result<List<OutboxMessage>> {
        return when (val r = request("GET", "$basePath/outbox", null)) {
            is Result.Ok -> {
                val list = mutableListOf<OutboxMessage>()
                val t = r.value.trim()
                if (t.isNotEmpty() && t != "null") {
                    try {
                        val obj = JSONObject(t)
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val id = keys.next()
                            val o = obj.optJSONObject(id) ?: continue
                            list += OutboxMessage(id, o.optString("text", ""), o.optLong("ts", 0L))
                        }
                    } catch (e: Exception) {
                        return Result.Err("bad outbox JSON: ${e.message}")
                    }
                }
                // F-8a: explicit (ts, id) order — never rely on JSONObject key order.
                list.sortWith(compareBy({ it.ts }, { it.id }))
                Result.Ok(list)
            }
            is Result.Err -> r
        }
    }

    /** Confirm a reply was injected: delete it so it is never offered again. */
    fun ackOutbox(id: String): Result<Boolean> {
        // Firebase keys are safe here (we generated them), but guard anyway.
        if (id.any { it == '.' || it == '$' || it == '#' || it == '[' || it == ']' || it == '/' }) {
            return Result.Err("bad outbox id")
        }
        return when (val r = request("DELETE", "$basePath/outbox/$id", null)) {
            is Result.Ok -> Result.Ok(true)
            is Result.Err -> r
        }
    }

    /** Reachable + auth valid? GET / returns 200 only with a good secret. */
    fun health(): Result<Boolean> {
        return when (val r = request("GET", "/", null)) {
            is Result.Ok -> Result.Ok(true)
            is Result.Err -> r
        }
    }

    companion object {
        /** Scheduler for async backoff retries. Daemon thread; never sleeps
         *  on a network executor — retries are scheduled, not slept through (F-4). */
        private val retryScheduler: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "bridge-retry").apply { isDaemon = true }
            }

        /**
         * Runs [block] with exponential backoff on failure, without blocking
         * any executor thread while waiting: failures are re-scheduled on
         * [retryScheduler] with 1s -> 2s -> 4s -> ... (capped 15s) delays.
         * The first attempt runs on the calling thread; retries run on the
         * scheduler thread. [onResult] is invoked exactly once, on whichever
         * thread ran the final attempt.
         */
        fun <T> withBackoffAsync(
            maxAttempts: Int = 4,
            block: () -> Result<T>,
            onResult: (Result<T>) -> Unit
        ) {
            fun attempt(n: Int, delayMs: Long) {
                val last = try { block() } catch (e: Exception) {
                    Result.Err("${e.javaClass.simpleName}: ${e.message}")
                }
                if (last is Result.Ok) {
                    onResult(last)
                    return
                }
                if (n + 1 >= maxAttempts) {
                    onResult(last)
                    return
                }
                retryScheduler.schedule(
                    { attempt(n + 1, (delayMs * 2).coerceAtMost(15_000L)) },
                    delayMs, TimeUnit.MILLISECONDS
                )
            }
            attempt(0, 1000L)
        }

        /**
         * Synchronous backoff, kept ONLY for callers that already run on
         * their own throwaway thread (MainActivity's connection test).
         * Service code must use [withBackoffAsync]. Waits between attempts
         * via a latch on the scheduler (no Thread.sleep anywhere in this file).
         */
        fun <T> withBackoff(maxAttempts: Int = 4, block: () -> Result<T>): Result<T> {
            var attempt = 0
            var last: Result<T> = Result.Err("not attempted")
            var delayMs = 1000L
            while (attempt < maxAttempts) {
                last = try { block() } catch (e: Exception) {
                    Result.Err("${e.javaClass.simpleName}: ${e.message}")
                }
                if (last is Result.Ok) return last
                attempt++
                if (attempt < maxAttempts) {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    retryScheduler.schedule({ latch.countDown() }, delayMs, TimeUnit.MILLISECONDS)
                    try { latch.await(delayMs + 5_000L, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { return last }
                    delayMs = (delayMs * 2).coerceAtMost(15_000L)
                }
            }
            return last
        }
    }
}
