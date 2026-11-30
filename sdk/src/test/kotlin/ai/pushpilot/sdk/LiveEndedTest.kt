package ai.pushpilot.sdk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** A notification kept after its activity ended: timers and timed progress stop at the end's time. */
class LiveEndedTest {
    private val endMs = 1_800_000_000_000L

    /** A step of kind [event] sent at [endMs], with a start 100 s before and a target 300 s after it. */
    private fun live(event: String): LiveUpdate = LiveUpdate.parse(
        mapOf(
            "source" to "pushpilot",
            "pushpilot_live" to """{"activity_id":"a","event":"$event","timestamp":$endMs,"ends_at":1800000900,
                "attributes":{"notification_id":"n","fields":[],"layout":{}},
                "state":{"title":"T","fields":{"from":1799999900,"to":1800000300}}}""",
        ),
    )!!

    /** What a timer block shows for [event] when it is drawn [lateMs] after the step was sent. */
    private fun timer(event: String, block: String, lateMs: Long): String? {
        val step = live(event)
        return LiveText(step, false, step.drawnAt(endMs + lateMs)).timer(JSONObject(block))
    }

    @Test
    fun timersStopAtTheEnd() {
        val down = """{"field":"to"}"""
        val up = """{"field":"from","mode":"up"}"""
        for (late in listOf(0L, 90_000L)) {
            assertEquals("05:00", timer("end", down, late))
            assertEquals("01:40", timer("end", up, late))
            assertEquals("5 min", timer("end", """{"field":"to","format":"minutes"}""", late))
        }
        assertEquals("03:30", timer("update", down, 90_000))
        assertEquals("03:10", timer("update", up, 90_000))
    }

    @Test
    fun timedProgressStopsAtTheEnd() {
        val bar = JSONObject("""{"from":"from","to":"to"}""")
        val end = live("end")
        assertEquals(0.25, end.fraction(bar, end.drawnAt(endMs + 100_000)), 0.0001)
        val update = live("update")
        assertEquals(0.5, update.fraction(bar, update.drawnAt(endMs + 100_000)), 0.0001)
    }
}
