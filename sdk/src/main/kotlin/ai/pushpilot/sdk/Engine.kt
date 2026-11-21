package ai.pushpilot.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.random.Random

/** Durable key-value storage; `put` writes every pair at once, and a null value removes the key. */
internal interface Store {
    fun get(key: String): String?
    fun put(vararg pairs: Pair<String, String?>)
}

/** One HTTP answer; code -1 means no answer arrived (offline, timeout, DNS). */
internal class Response(val code: Int, val body: String = "", val retryAfterSeconds: Long = 0)

/** POSTs a JSON body to `/api/sdk/v1/{path}/`. */
internal fun interface Transport {
    fun post(path: String, json: String): Response
}

/** A clock plus a single background thread that runs tasks one at a time, in order. */
internal interface Scheduler {
    fun now(): Long
    fun schedule(delayMs: Long, task: () -> Unit)
}

/**
 * The sync engine. Every method runs on the [Scheduler] thread, so state needs no locks.
 * The whole desired state lives in [Store]; a sync is pending whenever the payload built
 * from it differs from the last one the server accepted, which survives process death.
 * Tracking events (push and in-app, in two queues) wait in [Store] too and go out in batches with the same backoff.
 */
internal class Engine(
    private val store: Store,
    private val transport: Transport,
    private val scheduler: Scheduler,
    private val random: Random = Random.Default,
    private val device: () -> Map<String, Any>,
) {
    private var scheduled = false
    private var blockedUntil = 0L
    private var failures = 0
    /** Why the last request was retried, for [lastSyncResult]. */
    private var lastFailure = ""
    /** The outcome of the last register or sync tried in this process, for [PushPilot.status]; null before one. */
    var lastSyncResult: String? = null
        private set

    /** Creates the installation id on first launch, then syncs if anything changed or the last sync is a day old. */
    fun start() {
        if (store.get(ID) == null) store.put(ID to newId())
        if (stale()) store.put(SENT to null)
        kick()
    }

    /** On app foreground: picks up a permission change, or resyncs if the last sync is a day old. */
    fun foreground() {
        // Never accepted (first launch, or just forgotten): launch and setters handle registering.
        if (store.get(SYNCED_AT) == null) return
        if (stale()) store.put(SENT to null)
        kick()
    }

    /** True when there is no accepted sync from the last 24 hours. */
    private fun stale(): Boolean {
        val age = scheduler.now() - (store.get(SYNCED_AT)?.toLongOrNull() ?: 0L)
        // A negative age means the clock moved back; treat it as stale too.
        return age !in 0 until DAY_MS
    }

    /** Stores the FCM registration token or Firebase Installation ID as given; null or blank clears it. */
    fun setPushToken(token: String?) = setString(TOKEN, token, 4096, "push token")

    /** Stores the app's own user id; null or blank clears it. */
    fun setExternalUserId(id: String?) = setString(EXTERNAL, id, 255, "external user id")

    /** Merges custom attributes; a null value removes that attribute on the server. */
    fun setAttributes(values: Map<String, Any?>) {
        val current = JSONObject(store.get(ATTRIBUTES) ?: "{}")
        for ((name, value) in values) {
            try {
                when (value) {
                    null -> current.put(name, JSONObject.NULL)
                    is String, is Boolean, is Number -> current.put(name, value)
                    else -> log("attribute $name must be a String, Number or Boolean; ignored")
                }
            } catch (e: Exception) {
                log("attribute $name is not a finite number; ignored")
            }
        }
        update(ATTRIBUTES to current.toString())
    }

    /** Replaces the topic list; names FCM would reject are dropped so they cannot fail the whole sync. */
    fun setTopics(topics: List<String>) {
        val valid = topics.filter { it.length <= 255 && TOPIC.matches(it) }
        if (valid.size < topics.size) log("${topics.size - valid.size} invalid topic names ignored")
        val unique = valid.distinct().sorted()
        if (unique.size > MAX_TOPICS) log("only the first $MAX_TOPICS topics are kept")
        update(TOPICS to JSONArray(unique.take(MAX_TOPICS)).toString())
    }

    /** Queues a tracking event (`delivered`, `clicked`, `live_started` or `live_dismissed`) for this installation; the oldest are dropped past the cap. */
    fun track(notificationId: String, type: String, buttonId: String? = null) {
        val event = JSONObject()
            .put("notification_id", notificationId)
            .put("installation_id", store.get(ID))
            .put("type", type)
            .put("at", rfc3339(scheduler.now()))
        if (buttonId != null) event.put("button_id", buttonId)
        enqueue(EVENTS, event)
    }

    /** Queues an in-app event (`shown`, `clicked` or `dismissed`) at [atMs], the moment it happened; sent like push events. */
    fun trackInApp(messageId: String, type: String, buttonId: String?, atMs: Long) {
        val event = JSONObject()
            .put("message_id", messageId)
            .put("installation_id", store.get(ID))
            .put("type", type)
            .put("at", rfc3339(atMs))
        if (buttonId != null) event.put("button_id", buttonId)
        enqueue(IN_APP_EVENTS, event)
    }

    /** The installation id once a sync was accepted, else null; the in-app fetch waits for it. */
    fun syncedInstallationId(): String? = if (store.get(SYNCED_AT) != null) store.get(ID) else null

    /**
     * Queues a custom event such as `order_placed` for `POST /track/`. Names are snake_case,
     * at most 40 characters; property values must be String, Number or Boolean (others are
     * dropped here). The server registers new names on first use. Each event carries its own
     * time and a random idempotency key, so a retried batch is never counted twice.
     */
    fun trackEvent(name: String, properties: Map<String, Any?>) {
        if (!EVENT_NAME.matches(name)) return log("event name $name must be snake_case, at most 40 characters; ignored")
        val props = JSONObject()
        for ((key, value) in properties) {
            try {
                when (value) {
                    null -> Unit
                    is String, is Boolean, is Number -> props.put(key, value)
                    else -> log("property $key of $name must be a String, Number or Boolean; ignored")
                }
            } catch (e: Exception) {
                log("property $key of $name is not a finite number; ignored")
            }
        }
        enqueue(
            CUSTOM_EVENTS,
            JSONObject()
                .put("name", name)
                .put("properties", props)
                .put("occurred_at", rfc3339(scheduler.now()))
                .put("idempotency_key", newId()),
        )
    }

    /** Appends [event] to the queue under [key], dropping the oldest past the cap, and schedules a send. */
    private fun enqueue(key: String, event: JSONObject) {
        val queue = JSONArray(store.get(key) ?: "[]").put(event)
        val keep = JSONArray()
        for (i in maxOf(0, queue.length() - MAX_EVENTS) until queue.length()) keep.put(queue.get(i))
        if (keep.length() < queue.length()) log("event queue full; dropped the oldest")
        update(key to keep.toString())
    }

    /** Clears the external user id; the installation stays registered. */
    fun logout() = setExternalUserId(null)

    /** Deletes this installation on the server and resets the SDK to a fresh install. */
    fun forget() {
        // A never-synced id has no server row; keep any earlier forget that is still pending.
        val forgetId = if (store.get(SYNCED_AT) != null) store.get(ID) else store.get(FORGET)
        store.put(
            FORGET to forgetId, ID to newId(), TOKEN to null, EXTERNAL to null,
            TOPICS to null, ATTRIBUTES to null, SYNCED_AT to null, EVENTS to null, IN_APP_EVENTS to null,
            CUSTOM_EVENTS to null,
        )
        // Nothing is registered again until the app sets something or the next launch.
        store.put(SENT to payload())
        kick(0)
    }

    /** Saves a validated string field and schedules a sync. */
    private fun setString(key: String, value: String?, max: Int, label: String) {
        val clean = value?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null && clean.length > max) return log("$label is longer than $max characters; ignored")
        update(key to clean)
    }

    /** Writes state and schedules a sync. */
    private fun update(pair: Pair<String, String?>) {
        store.put(pair)
        kick()
    }

    /** Schedules one run unless one is already waiting, so rapid changes share one request. */
    private fun kick(delayMs: Long = COALESCE_MS) {
        if (scheduled) return
        scheduled = true
        scheduler.schedule(maxOf(delayMs, blockedUntil - scheduler.now())) {
            scheduled = false
            flush()
        }
    }

    /** Sends a pending forget first, then the sync if the payload changed, then queued events. */
    private fun flush() {
        store.get(FORGET)?.let { id ->
            post("forget", JSONObject().put("installation_id", id).toString()) ?: return
            store.put(FORGET to null)
        }
        if (!sync()) return
        if (!sendEvents(EVENTS, "events") || !sendEvents(IN_APP_EVENTS, "in-app/events")) return
        // Custom events go after the sync, so the installation exists on the server.
        sendEvents(CUSTOM_EVENTS, "track") { JSONObject().put("installation_id", store.get(ID)).put("events", it) }
    }

    /** Syncs if the payload differs from the last accepted one; false when a retry was scheduled. */
    private fun sync(): Boolean {
        val payload = payload()
        if (payload == store.get(SENT)) return true
        val path = if (store.get(SYNCED_AT) == null) "register" else "sync"
        val response = post(path, payload)
        lastSyncResult = when {
            response == null -> "$path: failed ($lastFailure), retrying"
            response.code !in 200..299 -> "$path: rejected (HTTP ${response.code})"
            else -> "$path: OK (HTTP ${response.code})"
        }
        if (response == null) return false
        if (response.code !in 200..299) return true
        val json = try { JSONObject(response.body) } catch (e: Exception) { null }
        json?.optJSONArray("warnings")?.takeIf { it.length() > 0 }?.let { log("server warnings: $it") }
        val id = json?.optString("installation_id").orEmpty()
        if (id.isNotEmpty() && id != store.get(ID) && isUuid(id)) store.put(ID to id)
        store.put(SENT to payload(), SYNCED_AT to scheduler.now().toString())
        return true
    }

    /**
     * Sends the queue under [key] to [path] oldest first, up to 100 per request, each batch wrapped by
     * [body]; a rejected batch is dropped, a failed one retried unchanged. False when a retry was scheduled.
     */
    private fun sendEvents(
        key: String,
        path: String,
        body: (JSONArray) -> JSONObject = { JSONObject().put("events", it) },
    ): Boolean {
        while (true) {
            val queue = JSONArray(store.get(key) ?: return true)
            if (queue.length() == 0) return true.also { store.put(key to null) }
            val batch = JSONArray()
            for (i in 0 until minOf(EVENT_BATCH, queue.length())) batch.put(queue.get(i))
            val response = post(path, body(batch).toString()) ?: return false
            if (response.code in 200..299) {
                val warnings = try { JSONObject(response.body).optJSONArray("warnings") } catch (e: Exception) { null }
                warnings?.takeIf { it.length() > 0 }?.let { log("$path warnings: $it") }
            }
            val rest = JSONArray()
            for (i in batch.length() until queue.length()) rest.put(queue.get(i))
            store.put(key to rest.takeIf { it.length() > 0 }?.toString())
        }
    }

    /** POSTs and returns the response once settled (2xx, or a 4xx retrying cannot fix); null when a retry was scheduled. */
    private fun post(path: String, json: String): Response? {
        val response = transport.post(path, json)
        val code = response.code
        if (code == 429 || code >= 500 || code < 0) {
            lastFailure = if (code < 0) "no answer" else "HTTP $code"
            failures++
            blockedUntil = scheduler.now() + maxOf(backoff(), response.retryAfterSeconds * 1000)
            kick(0)
            return null
        }
        failures = 0
        if (code !in 200..299) log("$path rejected with HTTP $code; not retried")
        return response
    }

    /** What the SDK has reported: the installation id, the `live` object the server last accepted, and the last sync. */
    fun status(): PushPilot.Status {
        val live = store.get(SENT)?.let { try { JSONObject(it).optJSONObject("live") } catch (e: Exception) { null } }
        /** One flag of the reported `live` object, or null when none was reported. */
        fun flag(name: String): Boolean? = live?.takeIf { it.has(name) }?.optBoolean(name)
        return PushPilot.Status(
            installationId = store.get(ID),
            liveSupported = flag("supported"),
            liveEnabled = flag("enabled"),
            livePromoted = flag("promoted"),
            lastSyncAtMs = store.get(SYNCED_AT)?.toLongOrNull(),
            lastSyncResult = lastSyncResult,
        )
    }

    /** 1 s doubling to 5 min, each wait randomised to between half and all of it. */
    private fun backoff(): Long {
        val base = minOf(MAX_BACKOFF_MS, 1000L shl minOf(failures - 1, 20))
        return base / 2 + random.nextLong(base / 2 + 1)
    }

    /** Builds the full sync body; absent topics and attributes mean the app never set them. */
    private fun payload(): String {
        val json = JSONObject()
            .put("installation_id", store.get(ID))
            .put("token", store.get(TOKEN) ?: JSONObject.NULL)
            .put("external_user_id", store.get(EXTERNAL) ?: JSONObject.NULL)
        for ((name, value) in device()) json.put(name, value)
        store.get(TOPICS)?.let { json.put("topics", JSONArray(it)) }
        store.get(ATTRIBUTES)?.let { json.put("attributes", JSONObject(it)) }
        return json.toString()
    }

    companion object {
        const val COALESCE_MS = 2_000L
        const val DAY_MS = 24 * 60 * 60 * 1000L
        const val MAX_BACKOFF_MS = 5 * 60 * 1000L
        const val MAX_TOPICS = 100
        const val MAX_EVENTS = 1000
        const val EVENT_BATCH = 100
        const val ID = "installation_id"
        const val TOKEN = "token"
        const val EXTERNAL = "external_user_id"
        const val TOPICS = "topics"
        const val ATTRIBUTES = "attributes"
        const val SENT = "last_sent_payload"
        const val SYNCED_AT = "last_synced_at"
        const val FORGET = "pending_forget_id"
        const val EVENTS = "pending_events"
        const val IN_APP_EVENTS = "pending_in_app_events"
        const val CUSTOM_EVENTS = "pending_custom_events"

        // Saved by init for processes that start without it; app configuration, so forget keeps them.
        const val SDK_KEY = "sdk_key"
        const val BASE_URL = "base_url"

        /** The character set FCM accepts for topic names, matching the server's check. */
        private val TOPIC = Regex("[A-Za-z0-9._~%-]+")

        /** Custom event names, matching the server's check. */
        private val EVENT_NAME = Regex("[a-z][a-z0-9_]{0,39}")

        /** UTC RFC 3339 timestamp with milliseconds; SimpleDateFormat because java.time needs API 26. */
        private fun rfc3339(millis: Long): String =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date(millis))

        /** A new random installation id. */
        private fun newId() = UUID.randomUUID().toString()

        /** True when the server's id parses as a UUID. */
        private fun isUuid(id: String) = try { UUID.fromString(id); true } catch (e: IllegalArgumentException) { false }
    }
}
