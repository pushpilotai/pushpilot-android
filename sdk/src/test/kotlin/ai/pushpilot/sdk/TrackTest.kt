package ai.pushpilot.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import kotlin.random.Random

/** Custom events (`PushPilot.track`): queued, batched to `/track/`, retried with the same keys. */
class TrackTest {
    private val store = FakeStore()
    private val scheduler = FakeScheduler()
    private val transport = FakeTransport(scheduler)

    /** An engine whose installation is already registered, with the register call cleared. */
    private fun registered(): Engine = Engine(store, transport, scheduler, Random(7)) { emptyMap() }.also {
        it.start()
        scheduler.advance(60_000)
        transport.calls.clear()
    }

    /** The `/track/` requests made so far. */
    private fun trackCalls() = transport.calls.filter { it.path == "track" }

    @Test
    fun eventsCarryNameKnownPropertiesTimeAndKey() {
        val engine = registered()
        val at = scheduler.now()
        engine.trackEvent("order_placed", mapOf("value" to 499.5, "sku" to "A1", "items" to listOf(1), "none" to null))
        engine.trackEvent("Bad Name", emptyMap())
        scheduler.advance(60_000)
        val call = trackCalls().single()
        assertEquals(store.get(Engine.ID), call.body.getString("installation_id"))
        val event = call.body.getJSONArray("events").getJSONObject(0)
        assertEquals(1, call.body.getJSONArray("events").length())
        assertEquals("order_placed", event.getString("name"))
        val props = event.getJSONObject("properties")
        assertEquals(499.5, props.getDouble("value"), 0.0)
        assertEquals("A1", props.getString("sku"))
        assertFalse(props.has("items") || props.has("none"))
        UUID.fromString(event.getString("idempotency_key"))
        val expected = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(at))
        assertEquals(expected, event.getString("occurred_at"))
        assertNull(store.get(Engine.CUSTOM_EVENTS))
    }

    @Test
    fun failedBatchRetriesWithTheSameKeysAndRejectedBatchIsDropped() {
        val engine = registered()
        transport.responses += Response(503)
        engine.trackEvent("viewed", emptyMap())
        scheduler.advance(60_000)
        val keys = trackCalls().map { it.body.getJSONArray("events").getJSONObject(0).getString("idempotency_key") }
        assertEquals(2, keys.size)
        assertEquals(keys[0], keys[1])
        assertNull(store.get(Engine.CUSTOM_EVENTS))

        transport.responses += Response(400)
        engine.trackEvent("viewed", emptyMap())
        scheduler.advance(60_000)
        assertEquals(3, trackCalls().size)
        assertNull(store.get(Engine.CUSTOM_EVENTS))
    }

    @Test
    fun batchesOfOneHundredAfterDeliveryEventsAndForgetClearsTheQueue() {
        val engine = registered()
        engine.track("n1", "delivered")
        repeat(150) { engine.trackEvent("viewed", mapOf("i" to it)) }
        scheduler.advance(60_000)
        assertEquals(listOf("events", "track", "track"), transport.calls.map { it.path })
        assertEquals(listOf(100, 50), trackCalls().map { it.body.getJSONArray("events").length() })

        transport.responses += Response(503)
        engine.trackEvent("viewed", emptyMap())
        scheduler.advance(Engine.COALESCE_MS)
        assertTrue(store.get(Engine.CUSTOM_EVENTS) != null)
        engine.forget()
        assertNull(store.get(Engine.CUSTOM_EVENTS))
    }
}
