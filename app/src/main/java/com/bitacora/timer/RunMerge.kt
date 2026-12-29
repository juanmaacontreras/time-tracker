package com.bitacora.timer

import org.json.JSONArray
import org.json.JSONObject

/**
 * Un arranque del cronómetro (misma actividad, mismo instante) es UNA sesión, aunque lo
 * hayan parado o pausado dos dispositivos. Espejo de settleRuns en web/index.html; los
 * casos de tests/fixtures/shared.json ("merge") corren contra los dos.
 *
 * Hace falta porque el aviso entre dispositivos puede perderse: la compu paraba a los 5
 * minutos, la notificación del celu seguía corriendo, y pararla ahí a los 10 guardaba una
 * segunda sesión de 10; pausarla revivía un cronómetro ya terminado. "Gana el cambio más
 * nuevo" no alcanza cuando el más nuevo se hizo mirando un estado viejo.
 *
 * Pura, determinística e idempotente: todos los dispositivos llegan a lo mismo, y una
 * segunda pasada no cambia nada.
 */
internal data class Run(
    val actId: String = "",
    val start: Long = 0L,
    val paused: Boolean = false,
    val pausedAt: Long = 0L,
    val pausedAccum: Long = 0L,
    val changedAt: Long = 0L,
) {
    val started get() = actId.isNotEmpty() && start > 0L
    val key get() = "$actId|$start"

    /** Deja este cronómetro en el dataset (los campos run* de Store). */
    fun into(obj: JSONObject) {
        obj.put("runActId", actId).put("runStart", start).put("runPaused", paused)
            .put("runPausedAt", pausedAt).put("runPausedAccum", pausedAccum).put("runChangedAt", changedAt)
    }

    companion object {
        /** El del dataset local. */
        fun of(obj: JSONObject) = Run(
            obj.optString("runActId", ""), obj.optLong("runStart", 0L), obj.optBoolean("runPaused", false),
            obj.optLong("runPausedAt", 0L), obj.optLong("runPausedAccum", 0L), obj.optLong("runChangedAt", 0L))

        /** El bloque "run" del bucket (ver Store.payload). */
        fun remote(r: JSONObject?) = if (r == null) Run() else Run(
            r.optString("actId", ""), r.optLong("start", 0L), r.optBoolean("paused", false),
            r.optLong("pausedAt", 0L), r.optLong("pausedAccum", 0L), r.optLong("changedAt", 0L))
    }
}

internal object RunMerge {
    // Dos now() seguidos de una misma acción, nunca dos toques.
    private const val SAME_INSTANT_MS = 50L

    /**
     * mine y theirs son los dos cronómetros antes de fusionar; obj ya tiene las sesiones y
     * actividades fusionadas y al cronómetro ganador. Devuelve true si cambió algo.
     */
    fun settle(obj: JSONObject, mine: Run, theirs: Run): Boolean {
        val arr = obj.getJSONArray("sessions")
        val sessions = (0 until arr.length()).map { arr.getJSONObject(it) }
        val won = if (theirs.changedAt > mine.changedAt) theirs else mine
        val lost = if (won === mine) theirs else mine
        var changed = false

        // 1. Se paró sin saber de una pausa hecha en el otro lado: ese rato no cuenta. El
        //    que paró sabía de updatedAt - end de pausa; si supiera de la otra, sería más.
        for (r in listOf(mine, theirs)) {
            if (!r.started) continue
            for (s in sessions) {
                val at = s.optLong("updatedAt", 0L)
                val end = s.optLong("end", 0L)
                if (dead(s) || keyOf(s) != r.key || at < r.changedAt) continue
                if (at - end > r.pausedAccum + SAME_INSTANT_MS) continue
                val real = (if (r.paused) r.pausedAt else at) - r.pausedAccum
                if (real > r.start && real < end - SAME_INSTANT_MS) {
                    s.put("end", real).put("updatedAt", at + 1)
                    changed = true
                }
            }
        }

        // 2. Una sola sesión por arranque: queda la más corta, que es la del que paró
        //    primero (a igual fin, la de menor id). Si esa la borró el usuario, las otras
        //    se van con ella.
        val byHand = sessions.filter { !it.optString("id").startsWith(AtrilImport.SESSION_PREFIX) }
        val first = HashMap<String, JSONObject>()
        for (s in byHand) {
            val f = first[keyOf(s)]
            if (f == null || s.optLong("end") < f.optLong("end") ||
                (s.optLong("end") == f.optLong("end") && s.optString("id") < f.optString("id"))) first[keyOf(s)] = s
        }
        for (s in byHand) {
            if (dead(s) || first[keyOf(s)] === s) continue
            s.put("deleted", true).put("updatedAt", s.optLong("updatedAt", 0L) + 1)
            changed = true
        }

        // 3. Qué queda corriendo. Un arranque que ya tiene su sesión terminó, y no revive.
        fun alive(r: Run) = r.started && !first.containsKey(r.key)
        var run = won
        if (won.started && !alive(won)) {
            run = if (alive(lost)) lost else Run()
        } else if (!won.started && alive(lost)) {
            // El "parar" más nuevo era de OTRO arranque, anterior: la notificación vieja no
            // corta lo que se arrancó después en otro dispositivo.
            if (known(obj, lost) && byHand.any {
                    Math.abs(it.optLong("updatedAt", 0L) - won.changedAt) <= SAME_INSTANT_MS && it.optLong("start") < lost.start
                }) run = lost
        } else if (won.started && won.key == lost.key && won.paused && lost.pausedAccum >= won.pausedAccum) {
            // Se pausó sin saber de una pausa anterior del otro lado: vale la primera.
            val pausedAt = if (lost.paused) minOf(won.pausedAt, lost.pausedAt) else won.pausedAt
            if (pausedAt != won.pausedAt || lost.pausedAccum != won.pausedAccum)
                run = won.copy(pausedAt = pausedAt, pausedAccum = lost.pausedAccum)
        } else if (won.started && alive(lost) && won.key != lost.key) {
            // Se arrancó otra cosa sin saber que esto corría: se corta ahí y se guarda, en
            // vez de perder el rato. El id sale del arranque, así todos guardan la misma.
            val real = (if (lost.paused) minOf(lost.pausedAt, won.start) else won.start) - lost.start - lost.pausedAccum
            if (known(obj, lost) && real >= 1000L) {
                arr.put(JSONObject()
                    .put("id", "run-${lost.actId}-${lost.start}").put("actId", lost.actId)
                    .put("start", lost.start).put("end", lost.start + real)
                    .put("updatedAt", won.changedAt).put("deleted", false))
                changed = true
            }
        }
        if (run !== won) {
            run.copy(changedAt = won.changedAt + 1).into(obj)
            changed = true
        }
        return changed
    }

    /**
     * El cronómetro que vino adentro de un push: { run, sessions: [lo que se cerró con ese
     * cambio] }. Sirve para mostrarlo sin esperar la red; la fila entera se baja después. Por
     * eso solo se toma lo que se entiende con ese pedacito, sin riesgo de perder algo de acá:
     * lo que arranca si acá no corre otra cosa, y el fin de lo mismo que corre acá con su
     * sesión. El resto espera a la fila. Devuelve true si cambió algo.
     */
    fun ring(obj: JSONObject, ring: JSONObject): Boolean {
        val mine = Run.of(obj)
        val theirs = Run.remote(ring.optJSONObject("run"))
        if (theirs.changedAt <= mine.changedAt) return false
        val closed = ring.optJSONArray("sessions") ?: JSONArray()
        val clear = if (theirs.started) !mine.started || mine.key == theirs.key
            else mine.started && (0 until closed.length()).any { keyOf(closed.getJSONObject(it)) == mine.key }
        return clear && Store.mergeData(obj, ring)
    }

    private fun dead(s: JSONObject) = s.optBoolean("deleted", false)
    private fun keyOf(s: JSONObject) = s.optString("actId") + "|" + s.optLong("start")

    private fun known(obj: JSONObject, r: Run): Boolean {
        val acts: JSONArray = obj.getJSONArray("activities")
        return (0 until acts.length()).any {
            val a = acts.getJSONObject(it)
            a.optString("id") == r.actId && !a.optBoolean("deleted", false)
        }
    }
}
