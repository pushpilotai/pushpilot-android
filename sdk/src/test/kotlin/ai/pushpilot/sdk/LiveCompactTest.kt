package ai.pushpilot.sdk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/**
 * The compact start format (LIVE.md, "Compact start format (contract version 3)"). The vectors in
 * `live-compact-vectors.json` are copied unchanged from the PushPilot repository's
 * `docs/first-party-push/live-compact-vectors.json` (contract commit ca1ee4c).
 */
class LiveCompactTest {
    /** The JVM's base64 decoder, standing in for Android's, which is a stub in JVM tests. */
    private val base64: (String) -> ByteArray = { Base64.getDecoder().decode(it) }

    /** The four vectors from the contract. */
    private val vectors: List<JSONObject> by lazy {
        val list = JSONObject(javaClass.getResource("/live-compact-vectors.json")!!.readText()).getJSONArray("vectors")
        (0 until list.length()).map(list::getJSONObject)
    }

    /** `text` as a `z`: base64 of raw deflate. */
    private fun z(text: String): String {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out, Deflater(Deflater.BEST_COMPRESSION, true)).use { it.write(text.toByteArray()) }
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    /** A live step whose attributes are [attributes] plus the IDs, `url` and `accent`. */
    private fun step(attributes: JSONObject, event: String = "start"): Map<String, String> {
        attributes.put("activity_id", "a1").put("notification_id", "s1").put("url", "myapp://r/1").put("accent", "#30D158")
        val live = JSONObject()
            .put("activity_id", "a1")
            .put("event", event)
            .put("timestamp", 1_000L)
            .put("attributes", attributes)
            .put("state", JSONObject().put("title", "On the way").put("fields", JSONObject("""{"eta": 4, "initials": "RS"}""")))
            .put("ends_at", 2_000L)
            .put("dismiss_at", JSONObject.NULL)
            .put("promoted", false)
        return mapOf("source" to "pushpilot", "pushpilot_live" to live.toString())
    }

    /** JSON as plain Kotlin values, numbers as doubles, so key order does not matter. */
    private fun plain(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
        is Number -> value.toDouble()
        else -> value
    }

    /** True when two JSON values are equal. */
    private fun same(a: Any?, b: Any?) = plain(a) == plain(b)

    /** A `fields` list as the parser's name-to-kind map. */
    private fun kinds(fields: JSONArray): Map<String, String> =
        (0 until fields.length()).map(fields::getJSONObject).associate { it.getString("name") to it.optString("kind", "text") }

    /** Each vector's `z`, and its short JSON deflated here, decode to exactly its long form. */
    @Test
    fun everyVectorDecodesToItsLongForm() {
        assertEquals(4, vectors.size)
        for (vector in vectors) {
            val long = vector.getJSONObject("long")
            val decoded = LiveUpdate.unpack(vector.getString("z"), base64)
            assertTrue(vector.getString("name"), same(decoded, long))
            // The inflated text is the vector's short JSON too.
            assertTrue(vector.getString("name"), same(LiveUpdate.unpack(z(vector.getString("short_json")), base64), long))
        }
    }

    /** The old `fields` and `layout` still parse, to the same result as the compact `z`. */
    @Test
    fun oldAndCompactFormsParseAlike() {
        for (vector in vectors) {
            val long = vector.getJSONObject("long")
            val old = LiveUpdate.parse(step(JSONObject(long.toString()).put("name", "Ride")), base64)!!
            val compact = LiveUpdate.parse(step(JSONObject().put("z", vector.getString("z"))), base64)!!
            assertEquals("Ride", old.name)
            assertNull(compact.name) // `name` is no longer sent
            assertTrue(same(old.layout, long.getJSONObject("layout")))
            assertTrue(same(compact.layout, old.layout))
            assertEquals(kinds(long.getJSONArray("fields")), old.kinds)
            assertEquals(old.kinds, compact.kinds)
            assertEquals(old.url, compact.url)
            assertEquals(old.accent, compact.accent)
        }
    }

    /** `name` stays optional in the old form. */
    @Test
    fun oldFormWithoutNameStillParses() {
        val long = vectors.first { it.getString("name") == "ride" }.getJSONObject("long")
        val live = LiveUpdate.parse(step(JSONObject(long.toString())), base64)!!
        assertNull(live.name)
        assertTrue(same(live.layout, long.getJSONObject("layout")))
    }

    /** A broken `z` on any step gives no update (not shown, no fallback) and never throws. */
    @Test
    fun aBrokenZIsNotShownAndNeverThrows() {
        val good = vectors.first().getString("z")
        val broken = listOf(
            "not base64 !!", // bad base64
            Base64.getEncoder().encodeToString(byteArrayOf(-1, -1, -1, -1)), // not deflate
            Base64.getEncoder().encodeToString(Base64.getDecoder().decode(good).copyOf(10)), // truncated
            z("{\"fields\":[],\"layout\":"), // bad JSON
            z("{\"fields\":[]}"), // no layout
            z("{\"layout\":{\"K\":{\"a\":\"a\"}}}"), // no fields
            z("{\"fields\":{},\"layout\":{}}"), // fields not a list
            "",
        )
        for (z in broken) {
            for (event in listOf("start", "update", "end")) {
                // With plain fields and layout too, which must not be used as a fallback.
                val attributes = JSONObject("""{"fields":[],"layout":{"lock":{"type":"text","text":"x"}}}""").put("z", z)
                assertNull(z, LiveUpdate.parse(step(attributes, event), base64))
            }
        }
    }

    /** With `z` and plain `fields` and `layout` both present, `z` is used. */
    @Test
    fun zWinsOverPlainFieldsAndLayout() {
        val vector = vectors.first { it.getString("name") == "tiny" }
        val attributes = JSONObject()
            .put("z", vector.getString("z"))
            .put("fields", JSONArray("""[{"name":"other","kind":"number"}]"""))
            .put("layout", JSONObject("""{"lock":{"type":"text","text":"plain"}}"""))
        val live = LiveUpdate.parse(step(attributes), base64)!!
        assertTrue(same(live.layout, vector.getJSONObject("long").getJSONObject("layout")))
        assertEquals(emptyMap<String, String>(), live.kinds)
    }

    /** Unknown keys and types pass through; names directly under `defs` and `colors` are kept. */
    @Test
    fun unknownKeysPassThroughAndUserNamesAreKept() {
        // `S` = defs, `K` = lock, `a` = type, `e` = text, `n` = ref, `B` = colors, `b` = color, `t` = align.
        val short = """{"fields":[],"layout":{
            "S":{"a":{"a":"a","e":"x"},"b":{"a":"zz9","b":"#000"}},
            "K":{"a":"e","n":"a","B":{"b":"#fff","color":"#111"},"w":10,"h":20,"d":1,"qq":{"a":"f"},"t":"a"}}}"""
        val expected = JSONObject(
            """{"fields":[],"layout":{
            "defs":{"a":{"type":"text","text":"x"},"b":{"type":"zz9","color":"#000"}},
            "lock":{"type":"use","ref":"a","colors":{"b":"#fff","color":"#111"},"w":10,"h":20,"d":1,"qq":{"type":"row"},"align":"a"}}}""",
        )
        val decoded = LiveUpdate.unpack(z(short), base64)
        assertTrue(decoded.toString(), same(decoded, expected))
    }

    /** A whole `pushpilot_live` data map built from a vector goes through the existing parse entry point. */
    @Test
    fun aFullDataMapFromAVectorRunsThroughParse() {
        val vector = vectors.first { it.getString("name") == "ride" }
        val long = vector.getJSONObject("long")
        val live = LiveUpdate.parse(step(JSONObject().put("z", vector.getString("z")), "update"), base64)
        assertNotNull(live)
        live!!
        assertEquals("a1", live.activityId)
        assertEquals("s1", live.notificationId)
        assertEquals("update", live.event)
        assertEquals("myapp://r/1", live.url)
        assertEquals("#30D158", live.accent)
        assertTrue(same(live.layout, long.getJSONObject("layout")))
        assertEquals(kinds(long.getJSONArray("fields")), live.kinds)
        assertEquals("4", live.fill("{{eta}}"))
        assertEquals("RS · On the way", live.fill("{{initials}} · {{title}}"))
    }
}
