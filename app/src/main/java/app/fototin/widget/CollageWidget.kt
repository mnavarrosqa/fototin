package app.fototin.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.Preferences
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.provideContent
import androidx.glance.currentState
import androidx.glance.layout.Box
import androidx.glance.layout.ContentScale
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import app.fototin.data.Photo
import app.fototin.data.PhotoPool
import app.fototin.data.WidgetSource
import app.fototin.data.collageSelection
import app.fototin.ui.MainActivity
import app.fototin.ui.PhotoViewerActivity

/** Widget con 2 a 6 fotos a la vez, en distintos diseños. */
class CollageWidget : GlanceAppWidget() {

    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            val prefs = currentState<Preferences>()
            val source = WidgetSource.from(prefs[WidgetKeys.SOURCE])
            val pool = PhotoPool.resolve(context, source)
            if (pool.isEmpty()) {
                EmptyWidget(if (source is WidgetSource.FromAlbum) "Este álbum está vacío" else "Elegí tus fotos")
            } else {
                val style = CollageStyle.from(prefs[WidgetKeys.COLLAGE_STYLE])
                val photos = collageSelection(pool, prefs[WidgetKeys.PHOTO_IDS], style.clampCount(prefs[WidgetKeys.COUNT] ?: DEFAULT_COUNT))
                val captions = photos.map { PhotoPool.caption(it, source, prefs[WidgetKeys.SHOW_DATE] ?: false) }
                fun view(photo: Photo) = actionStartActivity<PhotoViewerActivity>(
                    actionParametersOf(
                        ActionParameters.Key<String>(PhotoViewerActivity.EXTRA_PHOTO_ID) to photo.id,
                        ActionParameters.Key<String>(PhotoViewerActivity.EXTRA_SOURCE) to source.key,
                    ),
                )
                val tapAction = TapAction.from(prefs[WidgetKeys.TAP])
                val tap = when (tapAction) {
                    TapAction.NEXT -> actionRunCallback<NextPhotoAction>()
                    TapAction.VIEW -> view(photos.first())
                    TapAction.OPEN_APP -> actionStartActivity<MainActivity>()
                }
                // Para verla en grande, cada foto abre la suya.
                val perPhoto = if (tapAction == TapAction.VIEW) photos.map { view(it) } else emptyList()
                Collage(photos, style, captions, tap, perPhoto)
            }
        }
    }

    @Composable
    private fun Collage(
        photos: List<Photo>,
        style: CollageStyle,
        captions: List<String?>,
        tap: Action,
        perPhoto: List<Action>,
    ) {
        val context = LocalContext.current
        val size = LocalSize.current
        val density = context.resources.displayMetrics.density
        // La clave incluye la foto entera: si cambia su encuadre, hay que redibujar.
        // Junto con el dibujo quedan las posiciones de las fotos que se pudieron abrir: si alguna
        // falla, las leyendas y los toques siguen correspondiendo a la foto correcta.
        val (bitmap, shown) = remember(photos, style, captions, size) {
            val w = (size.width.value * density).toInt()
            val h = (size.height.value * density).toInt()
            val loaded = photos.indices.mapNotNull { i ->
                WidgetSupport.load(photos[i], maxOf(w, h) / 2 + 1)?.let { i to it }
            }
            val sources = loaded.map { it.second }
            val corner = WidgetSupport.launcherCornerDp(context, fallback = 20f)
            val drawn = runCatching {
                CollageStyler.render(sources, style, w, h, density, corner, loaded.map { captions.getOrNull(it.first) }, seedOf(photos))
            }.getOrNull()
            sources.forEach { s -> s.bitmap.recycle() }
            drawn to loaded.map { it.first }
        }
        if (bitmap == null || shown.isEmpty()) {
            EmptyWidget("No se pudieron mostrar las fotos")
            return
        }
        Box(modifier = GlanceModifier.fillMaxSize()) {
            Image(
                provider = ImageProvider(bitmap),
                contentDescription = "Collage de ${shown.size} fotos",
                contentScale = ContentScale.Fit,
                modifier = GlanceModifier.fillMaxSize().clickable(tap),
            )
            if (perPhoto.isNotEmpty()) {
                val regions = CollageStyler.tapRegions(
                    style, shown.size,
                    (size.width.value * density).toInt(), (size.height.value * density).toInt(), density,
                )
                val w = size.width.value
                val h = size.height.value
                regions.zip(shown.mapNotNull { perPhoto.getOrNull(it) }).forEach { (r, action) ->
                    // La caja de afuera ubica la zona con márgenes; la de adentro es la que se toca.
                    Box(
                        modifier = GlanceModifier.fillMaxSize().padding(
                            start = (r.left * w).dp, top = (r.top * h).dp,
                            end = ((1f - r.right) * w).dp, bottom = ((1f - r.bottom) * h).dp,
                        ),
                    ) {
                        Box(modifier = GlanceModifier.fillMaxSize().clickable(action)) {}
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_COUNT = 3

        /** Las polaroids se inclinan distinto según las fotos, pero siempre igual para las mismas. */
        fun seedOf(photos: List<Photo>): Int = photos.firstOrNull()?.id?.hashCode() ?: 0
    }
}

class CollageWidgetReceiver : GlanceAppWidgetReceiver() {

    override val glanceAppWidget: GlanceAppWidget = CollageWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        RotationScheduler.schedule(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        RotationScheduler.refreshAsync(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        RotationScheduler.cancelIfUnused(context)
    }
}
