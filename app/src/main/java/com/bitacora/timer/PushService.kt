package com.bitacora.timer

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONObject

/**
 * Recibe los push. Los del cronómetro lo traen adentro (RunMerge.ring), en ids y horas, sin
 * ningún nombre: se muestra apenas llega, sin salir a la red, que con la app cerrada puede
 * tardar o estar cortada. Los demás son un "timbre": avisan que algo cambió en el bucket de
 * este perfil. En los dos casos después se baja la fila entera.
 *
 * A propósito NO se muestra ninguna notificación propia acá: lo único que hace el push
 * es refrescar la notificación del cronómetro y los widgets que ya existen, en silencio.
 */
class PushService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        // El token rota solo a veces (reinstalación, borrado de datos, restore). Si no
        // se re-registra, el dispositivo deja de recibir push en silencio.
        val ctx = applicationContext
        Thread { Sync.syncDevices(ctx, token) }.start()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val ctx = applicationContext

        // Defensa por si un push llega dirigido a otro perfil (la Edge Function ya
        // filtra por perfil, pero el token puede haber cambiado de perfil justo entre
        // que se armó el envío y llegó acá). Sin esto se haría un pull al pedo.
        val target = message.data["profileId"] ?: ""
        if (target.isNotEmpty() && target != Store.currentProfileId(ctx)) return

        val got = System.currentTimeMillis()
        val ring = message.data["ring"]?.let { try { JSONObject(it) } catch (e: Exception) { null } }
        if (ring != null && Store.ring(ctx, Store.currentProfileId(ctx), ring)) Surfaces.refresh(ctx)
        val shown = System.currentTimeMillis()

        // Presupuesto de tiempo: el sistema da del orden de 10 segundos antes de poder
        // matar el proceso, por eso este camino usa un timeout más corto que el normal
        // de 12s. Si igual no llega, queda pendiente para apenas haya conexión
        // (SyncWorker.soon) — el push es best-effort por diseño y nunca es la única vía.
        //
        // Solo se redibuja si llegó algo nuevo.
        Surfaces.refreshIfStale(ctx, Sync.syncProfile(ctx, PUSH_TIMEOUT_MS))
        if (ring == null) return
        Devices.log(ctx, report(ctx, message, got, shown))
        Sync.syncDevices(ctx, "")
    }

    // Tiempos en ms y con qué prioridad llegó. Google baja a normal los avisos urgentes de una
    // app si no terminan en algo que se ve, y ahí el teléfono los demora: pasa sin error alguno.
    private fun report(ctx: Context, m: RemoteMessage, got: Long, shown: Long) = JSONObject()
        .put("got", got).put("late", got - m.sentTime).put("shown", shown - got).put("synced", System.currentTimeMillis() - got)
        .put("high", m.priority == RemoteMessage.PRIORITY_HIGH).put("wasHigh", m.originalPriority == RemoteMessage.PRIORITY_HIGH)
        .put("free", ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName))
        .apply {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return@apply
            put("limited", ctx.getSystemService(ActivityManager::class.java).isBackgroundRestricted)
            put("bucket", ctx.getSystemService(UsageStatsManager::class.java).appStandbyBucket)
        }

    companion object {
        private const val PUSH_TIMEOUT_MS = 7000
    }
}
