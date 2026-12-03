package app.fototin.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.fototin.data.PhotoPool
import app.fototin.data.Settings
import app.fototin.data.WidgetSource
import app.fototin.data.collageSelection
import app.fototin.data.pickNext
import app.fototin.data.isDue
import app.fototin.data.rotateOne
import java.util.Calendar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** Pasa el widget de una foto a la siguiente. */
suspend fun advancePhoto(context: Context, glanceId: GlanceId) {
    val shuffle = Settings(context).shuffle
    updateAppWidgetState(context, glanceId) { prefs ->
        val ids = PhotoPool.resolve(context, WidgetSource.from(prefs[WidgetKeys.SOURCE])).map { it.id }
        if (ids.isEmpty()) return@updateAppWidgetState
        val current = listOfNotNull(prefs[WidgetKeys.PHOTO_ID]?.takeIf { it in ids } ?: ids.first())
        val (next, seen) = pickNext(ids, current, prefs[WidgetKeys.SEEN].orEmpty(), 1, shuffle)
        prefs[WidgetKeys.PHOTO_ID] = next.first()
        prefs[WidgetKeys.SEEN] = seen
        prefs[WidgetKeys.LAST_CHANGE] = System.currentTimeMillis()
    }
    FotoWidget().update(context, glanceId)
}

/** Cambia las fotos de un collage: todas juntas o de a una, según cómo esté configurado. */
suspend fun advanceCollage(context: Context, glanceId: GlanceId) {
    val shuffle = Settings(context).shuffle
    updateAppWidgetState(context, glanceId) { prefs ->
        val pool = PhotoPool.resolve(context, WidgetSource.from(prefs[WidgetKeys.SOURCE]))
        if (pool.isEmpty()) return@updateAppWidgetState
        val style = CollageStyle.from(prefs[WidgetKeys.COLLAGE_STYLE])
        val count = style.clampCount(prefs[WidgetKeys.COUNT] ?: CollageWidget.DEFAULT_COUNT)
        val current = collageSelection(pool, prefs[WidgetKeys.PHOTO_IDS], count).map { it.id }
        val ids = pool.map { it.id }
        if (prefs[WidgetKeys.ROTATE_ONE] == true) {
            // De a una: el collage se va renovando de a poco.
            val (next, slot, seen) = rotateOne(ids, current, prefs[WidgetKeys.SLOT] ?: 0, prefs[WidgetKeys.SEEN].orEmpty(), shuffle)
            prefs[WidgetKeys.PHOTO_IDS] = next.joinToString(",")
            prefs[WidgetKeys.SLOT] = slot
            prefs[WidgetKeys.SEEN] = seen
        } else {
            val (next, seen) = pickNext(ids, current, prefs[WidgetKeys.SEEN].orEmpty(), count, shuffle)
            prefs[WidgetKeys.PHOTO_IDS] = next.joinToString(",")
            prefs[WidgetKeys.SEEN] = seen
        }
        prefs[WidgetKeys.LAST_CHANGE] = System.currentTimeMillis()
    }
    CollageWidget().update(context, glanceId)
}

/** Se ejecuta al tocar un widget: avanza según de qué tipo sea. */
class NextPhotoAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val manager = GlanceAppWidgetManager(context)
        if (glanceId in manager.getGlanceIds(CollageWidget::class.java)) {
            advanceCollage(context, glanceId)
        } else {
            advancePhoto(context, glanceId)
        }
    }
}

/**
 * Cambia las fotos de los widgets a los que les toca. Cada widget puede tener su propio intervalo;
 * el trabajo corre al ritmo del más corto y avanza solo los que ya cumplieron el suyo.
 */
class RotateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val manager = GlanceAppWidgetManager(context)
        val global = Settings(context).intervalMinutes
        val now = System.currentTimeMillis()
        listOf(false, true).forEach { collage ->
            val type = if (collage) CollageWidget::class.java else FotoWidget::class.java
            manager.getGlanceIds(type).forEach { id ->
                val prefs = getAppWidgetState(context, PreferencesGlanceStateDefinition, id)
                val minutes = prefs[WidgetKeys.INTERVAL] ?: global
                val last = prefs[WidgetKeys.LAST_CHANGE]
                if (last == null) {
                    // Recién puesto: el intervalo se cuenta desde ahora, no cambia enseguida.
                    if (minutes > 0) updateAppWidgetState(context, id) { it[WidgetKeys.LAST_CHANGE] = now }
                } else if (isDue(minutes, last, now)) {
                    if (collage) advanceCollage(context, id) else advancePhoto(context, id)
                }
            }
        }
        return Result.success()
    }
}


/**
 * Redibuja los widgets una vez por día, pasada la medianoche. Así los Recuerdos cambian de día
 * aunque la rotación automática esté apagada.
 */
class DailyRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        WidgetSupport.updateAll(applicationContext)
        return Result.success()
    }
}

object RotationScheduler {
    private const val WORK_NAME = "rotate_photos"
    private const val DAILY_WORK_NAME = "daily_refresh"

    fun schedule(context: Context) {
        scheduleDaily(context)
        // El trabajo corre al ritmo del intervalo más corto entre Ajustes y los de cada widget.
        val settings = Settings(context)
        val minutes = listOf(settings.intervalMinutes, settings.shortestWidgetInterval).filter { it > 0 }.minOrNull() ?: 0
        if (minutes <= 0) {
            cancel(context)
            return
        }
        val request = PeriodicWorkRequestBuilder<RotateWorker>(minutes.toLong(), TimeUnit.MINUTES).build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    /** Recalcula el intervalo más corto entre los widgets (por ejemplo, al configurar uno) y reprograma. */
    suspend fun refresh(context: Context) {
        val manager = GlanceAppWidgetManager(context)
        val intervals = listOf(FotoWidget::class.java, CollageWidget::class.java).flatMap { type ->
            manager.getGlanceIds(type).mapNotNull { id ->
                getAppWidgetState(context, PreferencesGlanceStateDefinition, id)[WidgetKeys.INTERVAL]
            }
        }
        Settings(context).shortestWidgetInterval = intervals.filter { it > 0 }.minOrNull() ?: 0
        schedule(context)
    }

    /** Como [refresh], desde un receiver: al borrar un widget, el ritmo se ajusta a los que quedan. */
    fun refreshAsync(context: Context) {
        val app = context.applicationContext
        CoroutineScope(Dispatchers.Default).launch { runCatching { refresh(app) } }
    }

    private fun scheduleDaily(context: Context) {
        val now = Calendar.getInstance()
        val next = (now.clone() as Calendar).apply {
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 5)
            set(Calendar.SECOND, 0)
        }
        val request = PeriodicWorkRequestBuilder<DailyRefreshWorker>(1, TimeUnit.DAYS)
            .setInitialDelay(next.timeInMillis - now.timeInMillis, TimeUnit.MILLISECONDS)
            .build()
        // KEEP: si ya está programado, no correr la hora cada vez que se abre la app.
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(DAILY_WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** Cancela la rotación si ya no queda ningún widget (de foto ni collage) en la pantalla. */
    fun cancelIfUnused(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val remaining = listOf(FotoWidgetReceiver::class.java, CollageWidgetReceiver::class.java)
            .sumOf { manager.getAppWidgetIds(ComponentName(context, it)).size }
        if (remaining == 0) {
            cancel(context)
            WorkManager.getInstance(context).cancelUniqueWork(DAILY_WORK_NAME)
        }
    }
}
