package com.bitacora.timer

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Sincronización contra Supabase. Todas las funciones públicas hacen red: llamarlas
 * fuera del hilo principal. Todas devuelven true si algo local cambió (hay que redibujar).
 *
 * Cada bucket sigue el mismo ciclo: bajar → fusionar → subir SOLO si el remoto quedó
 * atrás (ver Merge.behind). Nunca subir sin necesidad es la regla más importante desde
 * que existe el push: cada escritura dispara el trigger que despierta a los demás
 * dispositivos.
 */
object Sync {

    const val DEFAULT_TIMEOUT_MS = 12000

    // updated_at de la última fila de cada bucket ya fusionada acá (ver pushNow).
    private val seenAt = ConcurrentHashMap<String, Long>()

    /**
     * Índice de perfiles + perfil activo, los dos a la vez: son buckets distintos, y en
     * fila el cambio del cronómetro (lo que los demás dispositivos están esperando) salía
     * recién después de bajar el índice.
     */
    fun syncNow(ctx: Context, onFail: () -> Unit = { SyncWorker.soon(ctx) }): Boolean {
        var index = false
        val side = Thread { index = syncIndex(ctx) }.apply { start() }
        val data = syncProfile(ctx, onFail = onFail)
        side.join()
        return index || data
    }

    /**
     * Solo el perfil activo. timeoutMs se acorta en el camino del push: al recibir un
     * mensaje FCM el sistema da del orden de 10 segundos antes de poder matar el proceso.
     *
     * onFail: qué hacer si no se pudo hablar con el servidor. Por defecto queda pendiente
     * para apenas vuelva la conexión; antes se perdía en silencio y la notificación seguía
     * mostrando algo que ya no era hasta el SyncWorker de cada hora.
     *
     * El perfil se fija UNA vez, acá: si el usuario cambia de perfil mientras se baja el
     * remoto, Store.merge lo detecta y descarta el ciclo entero (ver su comentario).
     */
    fun syncProfile(
        ctx: Context, timeoutMs: Int = DEFAULT_TIMEOUT_MS, onFail: () -> Unit = { SyncWorker.soon(ctx) }
    ): Boolean {
        val pid = Store.currentProfileId(ctx)
        if (!Config.syncEnabled()) return false
        // La bandeja de Atril es opcional: si no existe o falla la bajada, se sigue sin ella.
        // Se baja a la vez que el bucket del perfil, no antes: la fusión espera a las dos
        // bajadas, así que tarda lo que la más lenta y no la suma.
        var atril: JSONObject? = null
        val side = Thread {
            atril = try { pull(Config.ATRIL_KEY, timeoutMs)?.data } catch (e: Exception) { null }
        }.apply { start() }
        return syncBucket(Config.bucketKey(pid), timeoutMs, onFail) { remote ->
            side.join()
            Store.merge(ctx, pid, remote, atril)?.also { signed(ctx, it.upload) }
        }
    }

    /**
     * Después de una acción del usuario. Si la fila sigue siendo la última que se fusionó
     * acá, se escribe directo, sin bajarla antes: el cambio sale en una ida y vuelta en vez
     * de dos. Si no (otro dispositivo escribió, o el proceso recién arranca), el camino
     * completo de siempre.
     */
    fun syncMine(ctx: Context): Boolean {
        val pid = Store.currentProfileId(ctx)
        val key = Config.bucketKey(pid)
        val at = seenAt[key]
        if (Config.syncEnabled() && at != null) {
            val data = signed(ctx, Store.mergedPayload(ctx, pid))
            if (data != null && (try { push(key, data, at, DEFAULT_TIMEOUT_MS) } catch (e: Exception) { false })) return false
        }
        return syncProfile(ctx)
    }

    /**
     * Un aviso de Live. row es la fila que trajo: la del perfil activo se fusiona ahí mismo,
     * sin salir a bajarla; con cualquier otra, o si no vino, se sincroniza todo. Fusionar una
     * fila vieja o repetida no cambia nada, así que el orden en que lleguen no importa.
     */
    fun receive(ctx: Context, row: JSONObject?): Boolean {
        val pid = Store.currentProfileId(ctx)
        val key = Config.bucketKey(pid)
        val data = row?.optJSONObject("data")
        if (data == null || row.optString("user_key") != key) return syncNow(ctx)
        val result = Store.merge(ctx, pid, data) ?: return false
        saw(key, row.optLong("updated_at", 0L))
        return if (result.upload == null) result.changed else syncProfile(ctx) || result.changed
    }

    // Quién escribió: el servidor no le avisa a este dispositivo de su propio cambio. Fuera
    // del lock de Store, porque Devices toma los dos en el orden inverso.
    private fun signed(ctx: Context, data: JSONObject?) = data?.put("by", Devices.deviceId(ctx))

    /** Deja anotado en el registro de dispositivos cómo llegó un push (ver PushService). */
    fun logPush(ctx: Context, entry: JSONObject) {
        syncBucket(Config.DEVICES_KEY, DEFAULT_TIMEOUT_MS) { remote -> Devices.mergeAndLog(ctx, remote, entry) }
    }

    /** Solo el índice de perfiles (pantalla de selección, renombres y temas). */
    fun syncIndex(ctx: Context): Boolean =
        syncBucket(Config.INDEX_KEY, DEFAULT_TIMEOUT_MS) { remote -> ProfileStore.merge(ctx, remote) }

    /**
     * Registra este dispositivo en el bucket de tokens.
     *
     * El orden importa y es la parte delicada: primero se BAJA el registro remoto y se
     * fusiona, y recién después se registra el token local. Así, si el servidor marcó
     * esta entrada como borrada — cosa que hace la Edge Function cuando FCM le contesta
     * que el token está muerto —, la app se entera y se vuelve a registrar. Al revés el
     * dispositivo nunca se enteraría de esa baja y el push quedaría roto, en silencio.
     * Devices.mergeAndRegister hace las dos cosas en ese orden.
     */
    fun syncDevices(ctx: Context, token: String) {
        syncBucket(Config.DEVICES_KEY, DEFAULT_TIMEOUT_MS) { remote -> Devices.mergeAndRegister(ctx, remote, token) }
    }

    private fun syncBucket(
        userKey: String, timeoutMs: Int, onFail: () -> Unit = {}, merge: (JSONObject?) -> MergeResult?
    ): Boolean {
        if (!Config.syncEnabled()) return false
        var changed = false
        try {
            repeat(TRIES) {
                // Si falla la bajada no se sube nada: subir a ciegas pisaría la fila remota
                // con una versión que no incluye lo que otros dispositivos subieron.
                val row = pull(userKey, timeoutMs)
                val result = merge(row?.data) ?: return changed
                changed = changed || result.changed
                if (row != null) saw(userKey, row.at)
                if (result.upload == null || push(userKey, result.upload, row?.at, timeoutMs)) return changed
            }
        } catch (e: Exception) {}
        // No se pierde nada: el remoto sigue atrás y el próximo ciclo lo detecta y sube.
        onFail()
        return changed
    }

    private const val TRIES = 5

    private fun saw(userKey: String, at: Long) {
        seenAt.merge(userKey, at) { a, b -> maxOf(a, b) }
    }

    // ---------- red ----------

    // Un solo cliente para todo (también Live): reusa la conexión abierta en vez de negociar
    // una nueva por pedido, que en datos móviles era buena parte de la demora.
    internal val http by lazy { OkHttpClient() }
    private val JSON = "application/json".toMediaType()

    private class Row(val data: JSONObject?, val at: Long)

    private fun url(query: String) = Config.SUPABASE_URL.trimEnd('/') + "/rest/v1/buckets?" + query
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun call(req: Request.Builder, timeoutMs: Int): JSONArray {
        req.header("apikey", Config.SUPABASE_KEY)
        if (Config.SUPABASE_KEY.startsWith("eyJ")) req.header("Authorization", "Bearer ${Config.SUPABASE_KEY}")
        val client = http.newBuilder().callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS).build()
        client.newCall(req.build()).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("buckets ${r.code}")
            return JSONArray(r.body!!.string())
        }
    }

    /** null = el bucket todavía no existe. Cualquier error de red o HTTP lanza excepción. */
    private fun pull(userKey: String, timeoutMs: Int): Row? {
        val arr = call(Request.Builder().url(url("user_key=eq.${enc(userKey)}&select=data,updated_at")), timeoutMs)
        return if (arr.length() == 0) null
        else arr.getJSONObject(0).let { Row(it.optJSONObject("data"), it.optLong("updated_at", 0L)) }
    }

    /**
     * Escribe SOLO si la fila sigue siendo la que se bajó (at: su updated_at; null = no
     * existía). Bajar, fusionar y subir son tres pasos: antes, si otro dispositivo escribía
     * en el medio, la subida le borraba el cambio hasta que ese dispositivo volviera a
     * subirlo. Devuelve false si alguien escribió antes: hay que volver a bajar y fusionar.
     * Espejo de push en web/index.html.
     */
    private fun push(userKey: String, data: JSONObject, at: Long?, timeoutMs: Int): Boolean {
        val stamp = maxOf(Store.now(), (at ?: 0L) + 1)
        val row = JSONObject().put("data", data).put("updated_at", stamp)
        val req = if (at == null) Request.Builder().url(url("on_conflict=user_key&select=updated_at"))
            .header("Prefer", "resolution=ignore-duplicates,return=representation")
            .post(JSONArray().put(row.put("user_key", userKey)).toString().toRequestBody(JSON))
        else Request.Builder().url(url("user_key=eq.${enc(userKey)}&updated_at=eq.$at&select=updated_at"))
            .header("Prefer", "return=representation")
            .patch(row.toString().toRequestBody(JSON))
        if (call(req, timeoutMs).length() == 0) return false
        saw(userKey, stamp)
        return true
    }
}
