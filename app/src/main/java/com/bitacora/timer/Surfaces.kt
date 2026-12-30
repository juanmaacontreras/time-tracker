package com.bitacora.timer

import android.content.Context
import android.provider.Settings

/**
 * Todo lo que muestra el estado fuera de la app: notificación, los dos widgets e Inicio.
 * Se refresca entero tras cualquier cambio; nunca sin cambio, porque re-aplicar
 * setChronometer sobre un cronómetro en vivo produce el "flash del número gigante".
 */
object Surfaces {
    private const val PREFS = "bitacora_widget"
    private const val KEY_DRAWN = "drawn"

    // Sincronizado: con dos hilos redibujando a la vez, el que leyó el estado viejo podía
    // dibujar último.
    @Synchronized
    fun refresh(ctx: Context) {
        val sig = signature(ctx)
        Notifs.update(ctx)
        TimerWidget.refresh(ctx)
        ResumenWidget.refresh(ctx)
        InicioProvider.changed(ctx)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DRAWN, sig).apply()
    }

    /**
     * Después de un sync en segundo plano. Aunque no haya traído nada, compara lo dibujado
     * con lo guardado: si otro camino fusionó un "parar" y el proceso murió antes de
     * redibujar, todos los sync siguientes decían "sin cambios" y la notificación seguía
     * corriendo hasta abrir la app.
     */
    fun refreshIfStale(ctx: Context, changed: Boolean) {
        val drawn = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DRAWN, "")
        if (changed || drawn != signature(ctx)) refresh(ctx)
    }

    // El día: los widgets muestran "hoy" y pasada la medianoche seguían con lo de ayer. El
    // arranque del equipo: al reiniciar se va la notificación.
    private fun signature(ctx: Context): String = listOf(
        Store.currentProfileId(ctx), Store.runningActId(ctx), Store.runningStart(ctx), Store.runningPaused(ctx),
        Store.runningChangedAt(ctx), Store.startOfToday(),
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, 0)
    ).joinToString("|")
}
