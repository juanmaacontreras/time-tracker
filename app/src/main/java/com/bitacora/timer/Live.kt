package com.bitacora.timer

import android.os.Handler
import android.os.Looper
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Supabase Realtime mientras la app está en pantalla o hay algo corriendo. Espejo de
 * `Live` en web/index.html: mismo protocolo (Phoenix vsn 2.0.0, cada mensaje es un array
 * [join_ref, ref, topic, event, payload]). El aviso trae la fila que cambió y la recibe
 * Sync.receive, que sabe fusionar y descartar lo de otro perfil.
 *
 * Por qué además del push: el push pasa por trigger → Edge Function → FCM → teléfono,
 * tarda 3-4 s y a veces no llega. Un WebSocket directo llega en menos de 1 s.
 *
 * En segundo plano Android no deja sostener una conexión abierta salvo con un servicio en
 * primer plano: eso es RunService, que vive mientras el cronómetro corre — justo cuando
 * perderse un "parar" deja la notificación contando de más. Sin nada corriendo y con la
 * app cerrada, la vía es el push.
 *
 * Por eso hay dos que pueden pedirlo a la vez, SCREEN y RUN. La conexión es una sola y
 * los avisos van a la pantalla si está; al cerrarla los sigue recibiendo RunService.
 *
 * Todo el estado se toca solo desde el hilo principal: los callbacks de OkHttp llegan
 * en sus propios hilos y se pasan al main con `main.post`.
 */
object Live {
    @Volatile var ok = false
        private set

    private val client by lazy {
        // readTimeout 0: un WebSocket pasa mucho tiempo sin recibir nada y eso es normal.
        // El ping de OkHttp detecta una conexión muerta sin aviso (cambio de red, NAT).
        Sync.http.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }
    private val main = Handler(Looper.getMainLooper())

    private var ws: WebSocket? = null
    private var keys: List<String> = emptyList()

    const val SCREEN = 0
    const val RUN = 1
    private class Want(val keys: List<String>, val onRow: (JSONObject?) -> Unit)
    private val wants = java.util.TreeMap<Int, Want>()
    private val active get() = wants.isNotEmpty()
    private var ref = 0
    private var topic = ""
    private var retry = 0

    private const val HEARTBEAT_MS = 25000L  // Phoenix corta un socket callado 60 s

    private val heartbeat = object : Runnable {
        override fun run() {
            send(null, "phoenix", "heartbeat", JSONObject())
            main.postDelayed(this, HEARTBEAT_MS)
        }
    }
    private val reconnect = Runnable { connect() }

    /** Los buckets del perfil activo: el suyo, el índice de perfiles y la bandeja de Atril. */
    fun bucketsOf(profileId: String) = listOf(Config.INDEX_KEY, Config.bucketKey(profileId), Config.ATRIL_KEY)

    /**
     * Escucha los buckets de ese perfil y llama a onRow (en el main) cuando cambian, con la
     * fila nueva, o con null si hay que salir a buscar.
     */
    fun start(who: Int, profileId: String, onRow: (JSONObject?) -> Unit) {
        if (!Config.syncEnabled()) return
        wants[who] = Want(bucketsOf(profileId), onRow)
        apply()
    }

    /** Suelta onRow: este objeto es global y no debe retener la Activity ni el servicio. */
    fun stop(who: Int) {
        if (wants.remove(who) != null) apply()
    }

    private fun apply() {
        val want = wants.firstEntry()?.value ?: return close()
        if (want.keys == keys && ws != null) return
        keys = want.keys
        if (ws != null) join() else connect()
    }

    private fun close() {
        main.removeCallbacks(heartbeat)
        main.removeCallbacks(reconnect)
        ws?.close(1000, null)
        ws = null
        topic = ""
        ok = false
    }

    private fun connect() {
        if (!active) return
        ws?.cancel()
        val url = Config.SUPABASE_URL + "/realtime/v1/websocket?apikey=" +
            URLEncoder.encode(Config.SUPABASE_KEY, "UTF-8") + "&vsn=2.0.0"
        topic = ""
        ws = client.newWebSocket(Request.Builder().url(url).build(), Listener())
    }

    // Cada socket tiene su propio listener y todo callback chequea que siga siendo el
    // actual: los avisos tardíos de un socket ya descartado se ignoran.
    private class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            main.post {
                if (ws !== webSocket) return@post
                join()
                main.removeCallbacks(heartbeat)
                main.postDelayed(heartbeat, HEARTBEAT_MS)
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            // Se parsea en este hilo: la fila entera pesa y en el main se notaría.
            val m = try { JSONArray(text) } catch (e: Exception) { return }
            main.post { if (ws === webSocket) handle(webSocket, m) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            main.post { if (ws === webSocket) drop(webSocket) }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            main.post { if (ws === webSocket) drop(webSocket) }
        }
    }

    private fun handle(socket: WebSocket, m: JSONArray) {
        if (m.optString(2) != topic) return
        val event = m.optString(3)
        val payload = m.optJSONObject(4)
        // Un rechazo de la suscripción reconecta con espera creciente (la web antes no lo
        // hacía y quedaba en el sondeo lento hasta recargar la página).
        val failed = (event == "phx_reply" || event == "system") &&
            payload != null && payload.optString("status") != "ok"
        when {
            failed -> drop(socket)
            event == "system" && payload != null -> {
                // Suscripción confirmada: el reintento vuelve a empezar de 1 s, y se
                // sincroniza una vez por lo que haya cambiado sin conexión.
                val wasOk = ok
                ok = true
                retry = 0
                if (!wasOk) ring(null)
            }
            event == "postgres_changes" -> {
                ok = true
                ring(payload?.optJSONObject("data")?.optJSONObject("record"))
            }
        }
    }

    private fun ring(row: JSONObject?) {
        wants.firstEntry()?.value?.onRow?.invoke(row)
    }

    private fun drop(socket: WebSocket) {
        socket.cancel()
        ws = null
        ok = false
        main.removeCallbacks(heartbeat)
        if (!active) return
        // retry se resetea recién con la suscripción confirmada, no al abrir el socket:
        // si el servidor acepta la conexión y rechaza la suscripción, reintentaría cada
        // 1 s para siempre. Espera: 1 s, 2 s, 4 s... hasta 60 s.
        val wait = minOf(60000L, 1000L shl minOf(retry, 6))
        retry++
        main.removeCallbacks(reconnect)
        main.postDelayed(reconnect, wait)
    }

    private fun join() {
        if (topic.isNotEmpty()) send(null, topic, "phx_leave", JSONObject())
        ok = false
        ref++
        topic = "realtime:bitacora-$ref"
        val changes = JSONArray()
        for (k in keys) {
            changes.put(JSONObject()
                .put("event", "*").put("schema", "public").put("table", "buckets")
                .put("filter", "user_key=eq.$k"))
        }
        val config = JSONObject()
            .put("broadcast", JSONObject().put("self", false))
            .put("presence", JSONObject().put("key", "").put("enabled", false))
            .put("postgres_changes", changes)
            .put("private", false)
        send(ref.toString(), topic, "phx_join", JSONObject().put("config", config))
    }

    private fun send(joinRef: String?, topic: String, event: String, payload: JSONObject) {
        val msg = JSONArray()
            .put(joinRef ?: JSONObject.NULL)
            .put((++ref).toString())
            .put(topic).put(event).put(payload)
        ws?.send(msg.toString())
    }
}
