package com.bitacora.timer

import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/**
 * El cronómetro para Inicio (la pantalla de inicio propia, `~/projects/inicio`) y para nadie
 * más: qué corre, qué actividades hay y qué mandar para tocarlo. Lo que pasa por acá está en
 * tests/fixtures/inicio.json, el mismo archivo en los dos repos, probado en los dos.
 *
 * Los toques son los mismos PendingIntent del widget, y no una orden directa: Android 12+
 * solo deja arrancar RunService en segundo plano tras un toque en algo que está en pantalla,
 * y ahí lo que está en pantalla es Inicio.
 */
class InicioProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (!fromInicio(ctx)) throw SecurityException("solo para Inicio")
        val action = when (method) {
            "state" -> { catchUp(ctx); return Bundle().apply { putString("state", Store.forInicio(ctx).toString()) } }
            "start" -> TimerWidget.ACTION_START
            "pause" -> TimerWidget.ACTION_PAUSE
            "stop" -> TimerWidget.ACTION_STOP
            else -> return null
        }
        // El id va también en data: sin eso, dos actividades compartirían el mismo PendingIntent.
        // Por la cola rápida de Android: la otra la traba cualquier app por minutos (visto en el celu, 2026-12-30).
        val intent = Intent(ctx, TimerWidget::class.java).setAction(action).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        if (method == "start") intent.setData(Uri.fromParts("bitacora", arg ?: return null, null)).putExtra("actId", arg)
        return Bundle().apply {
            putParcelable("touch", PendingIntent.getBroadcast(ctx, 300, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
    }

    /**
     * Mirar el inicio también pone al día. El push depende de una conexión de Google que puede
     * quedar muerta sin que el teléfono lo note hasta que la revisa, cada 5 o 6 minutos (visto
     * el 2026-12-30: ver docs/gotchas.md). Se contesta ya con lo guardado y, si la bajada trae
     * algo, Surfaces.refresh le avisa a Inicio. Leer no dispara ningún push.
     */
    private fun catchUp(ctx: Context) {
        val now = SystemClock.elapsedRealtime()
        synchronized(InicioProvider) {
            if (caughtUpAt != 0L && now - caughtUpAt < FRESH_MS) return
            caughtUpAt = now
        }
        val app = ctx.applicationContext
        Thread { Surfaces.refreshIfStale(app, Sync.syncProfile(app, TIMEOUT_MS) {}) }.start()
    }

    private fun fromInicio(ctx: Context): Boolean = Build.VERSION.SDK_INT >= 28 && callingPackage == INICIO &&
        ctx.packageManager.hasSigningCertificate(INICIO, KEY.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
            PackageManager.CERT_INPUT_SHA256)

    override fun query(uri: Uri, columns: Array<String>?, where: String?, args: Array<String>?, order: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, where: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?) = 0

    companion object {
        const val AUTHORITY = "com.bitacora.timer.inicio"
        const val INICIO = "com.inicio.app"
        const val KEY = "7027921c60efc169eac7673c8196bf547a54456377b95f84784c34bd39c8f782"
        const val CHANGED = "com.inicio.app.CHANGED"
        private const val FRESH_MS = 10_000L
        private const val TIMEOUT_MS = 7000
        private var caughtUpAt = 0L

        /** Avisa que cambió algo, no qué: el que lo escucha tiene que venir a preguntar, y solo se le contesta a Inicio. */
        fun changed(ctx: Context) =
            ctx.sendBroadcast(Intent(CHANGED).setPackage(INICIO).addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtra("from", AUTHORITY))

        /** La última usada primero; las que nunca se usaron, al final y en el orden en que están. Pura (tests compartidos). */
        internal fun state(obj: JSONObject, today: Long, now: Long): JSONObject {
            val last = Store.lastEndByActivity(obj, now)
            val spent = Store.msByActivity(obj, today, Long.MAX_VALUE, now)
            val icons = HashMap<String, String>()
            each(obj.getJSONArray("categories")) { if (!it.optBoolean("deleted", false)) icons[it.getString("id")] = it.optString("icon", "") }
            val acts = ArrayList<JSONObject>()
            each(obj.getJSONArray("activities")) { if (!it.optBoolean("deleted", false) && !it.optBoolean("archived", false)) acts.add(it) }
            val out = JSONObject()
            val run = obj.optString("runActId", "")
            if (run.isNotEmpty()) out.put("running", JSONObject().put("id", run)
                .put("elapsed", Store.elapsedMs(obj, now)).put("paused", obj.optBoolean("runPaused", false)))
            return out.put("activities", JSONArray(acts.sortedByDescending { last[it.getString("id")] ?: 0L }.map {
                val id = it.getString("id")
                JSONObject().put("id", id).put("name", it.optString("name")).put("icon", icons[it.optString("type", "")] ?: "")
                    .put("today", (spent[id] ?: 0L) / 1000)
            }))
        }

        private fun each(arr: JSONArray, what: (JSONObject) -> Unit) { for (i in 0 until arr.length()) what(arr.getJSONObject(i)) }
    }
}
