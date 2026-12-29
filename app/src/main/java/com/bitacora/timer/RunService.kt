package com.bitacora.timer

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Servicio en primer plano que vive mientras el cronómetro corre, sosteniendo la MISMA
 * notificación de siempre (Notifs). Le da a la app lo que Android le niega en segundo
 * plano: la conexión de Live abierta. Así un "parar" hecho en la compu llega al celu en
 * menos de un segundo, sin depender del push, que tarda y a veces no llega — y mientras no
 * llegaba, la notificación seguía contando y pararla ahí guardaba tiempo de más.
 *
 * En pausa no corre: la notificación queda suelta y los cambios vuelven a llegar por push.
 * Una pausa puede durar horas y no vale la batería.
 *
 * Nadie lo para desde afuera: Notifs.update lo llama con follow() ante cada cambio y él
 * decide (stopService antes de que llegue a startForeground hace caer la app). Todo su
 * estado se toca solo desde el hilo principal.
 */
class RunService : Service() {
    private var awake: PowerManager.WakeLock? = null
    private var profile = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        current = this
        show()
        return START_STICKY
    }

    override fun onDestroy() {
        release()
        if (current === this) current = null
        super.onDestroy()
    }

    private fun show() {
        val shown = Notifs.build(this)
        val runs = shown != null && !Store.runningPaused(this)
        // startForeground va siempre, aunque ya no haya nada que mostrar: el sistema lo
        // exige a todo servicio pedido con startForegroundService.
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val allowed = try {
            ServiceCompat.startForeground(this, Notifs.ID, shown ?: Notifs.blank(this), type)
            true
        } catch (e: Exception) { false }  // Android 12+ puede negarlo si lo revive el sistema
        if (runs && allowed) { listen(); return }

        release()
        if (current === this) current = null
        if (allowed) ServiceCompat.stopForeground(this,
            if (shown != null) ServiceCompat.STOP_FOREGROUND_DETACH else ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun listen() {
        // Con la pantalla apagada el procesador se duerme y la conexión se cae por falta de
        // latidos. El tope es por si queda corriendo olvidado toda la noche.
        if (awake == null) awake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bitacora:cronometro")
            .apply { setReferenceCounted(false); acquire(MAX_AWAKE_MS) }
        val pid = Store.currentProfileId(this)
        if (pid == profile) return
        profile = pid
        val app = applicationContext
        Live.start(Live.RUN, pid) { row ->
            Thread { Surfaces.refreshIfStale(app, Sync.receive(app, row)) }.start()
        }
    }

    private fun release() {
        Live.stop(Live.RUN)
        profile = ""
        awake?.let { if (it.isHeld) it.release() }
        awake = null
    }

    companion object {
        private const val MAX_AWAKE_MS = 4 * 3600_000L
        private val main = Handler(Looper.getMainLooper())
        @SuppressLint("StaticFieldLeak")  // se suelta en show() y en onDestroy()
        private var current: RunService? = null

        /** El cronómetro cambió: arranca el servicio si corre algo, o que se ponga al día. */
        fun follow(ctx: Context) {
            val app = ctx.applicationContext
            main.post {
                val service = current
                if (service != null) return@post service.show()
                if (Store.runningActId(app).isEmpty() || Store.runningPaused(app)) return@post
                // En segundo plano Android 12+ solo lo permite tras un toque del usuario o un
                // push urgente. Si no, queda la notificación común, como antes.
                try { ContextCompat.startForegroundService(app, Intent(app, RunService::class.java)) } catch (e: Exception) {}
            }
        }
    }
}
