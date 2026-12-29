package com.bitacora.timer

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** El cronómetro que viene adentro de un push: se toma solo si no puede perder nada de acá. */
class RingTest {
    private val t = 1_800_000_000_000L

    private fun session(id: String, act: String, start: Long, end: Long, at: Long = end) = JSONObject()
        .put("id", id).put("actId", act).put("start", start).put("end", end).put("updatedAt", at).put("deleted", false)

    private fun data(run: Run, vararg sessions: JSONObject) = JSONObject()
        .put("activities", JSONArray().put(JSONObject().put("id", "a").put("updatedAt", 1)).put(JSONObject().put("id", "b").put("updatedAt", 1)))
        .put("sessions", JSONArray(sessions.toList())).put("categories", JSONArray()).also { run.into(it) }

    private fun ring(run: Run, vararg sessions: JSONObject) = JSONObject().put("sessions", JSONArray(sessions.toList()))
        .put("run", JSONObject().put("actId", run.actId).put("start", run.start).put("paused", run.paused)
            .put("pausedAt", run.pausedAt).put("pausedAccum", run.pausedAccum).put("changedAt", run.changedAt))

    private fun live(d: JSONObject) = (0 until d.getJSONArray("sessions").length())
        .map { d.getJSONArray("sessions").getJSONObject(it) }.filter { !it.optBoolean("deleted") }

    private val a = Run("a", t, changedAt = t)

    @Test fun arranca() {
        val d = data(Run())
        assertTrue(RunMerge.ring(d, ring(a)))
        assertEquals(a, Run.of(d))
        assertFalse("repetido no cambia nada", RunMerge.ring(d, ring(a)))
    }

    @Test fun pausa() {
        val d = data(a)
        val paused = a.copy(paused = true, pausedAt = t + 60_000, changedAt = t + 60_000)
        assertTrue(RunMerge.ring(d, ring(paused)))
        assertEquals(paused, Run.of(d))
        assertFalse("uno viejo que llega tarde no la saca", RunMerge.ring(d, ring(a)))
    }

    @Test fun para() {
        val d = data(a)
        assertTrue(RunMerge.ring(d, ring(Run(changedAt = t + 300_000), session("s", "a", t, t + 300_000))))
        assertEquals("", Run.of(d).actId)
        assertEquals(1, live(d).size)
    }

    // Lo que paró allá es otra cosa: si se tomara, lo que corre acá se perdería.
    @Test fun parar_otra_cosa_espera_la_fila() {
        val d = data(Run("b", t + 1000, changedAt = t + 1000))
        assertFalse(RunMerge.ring(d, ring(Run(changedAt = t + 300_000), session("s", "a", t, t + 300_000))))
        assertFalse(RunMerge.ring(d, ring(Run(changedAt = t + 300_000))))
        assertEquals("b", Run.of(d).actId)
    }

    @Test fun arrancar_otra_cosa_espera_la_fila() {
        val d = data(a)
        assertFalse(RunMerge.ring(d, ring(Run("b", t + 60_000, changedAt = t + 60_000))))
        assertEquals(a, Run.of(d))
    }

    // El aviso atrasado de un arranque que acá ya se paró no lo revive.
    @Test fun lo_parado_no_revive() {
        val d = data(Run(changedAt = t + 300_000), session("s", "a", t, t + 300_000))
        RunMerge.ring(d, ring(a.copy(paused = true, pausedAt = t + 400_000, changedAt = t + 400_000)))
        assertEquals("", Run.of(d).actId)
        assertEquals(1, live(d).size)
    }

    @Test fun vacio() = assertFalse(RunMerge.ring(data(a), JSONObject()))
}
