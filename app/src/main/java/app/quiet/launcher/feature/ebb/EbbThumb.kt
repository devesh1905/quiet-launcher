package app.quiet.launcher.feature.ebb

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A small rounded thumbnail of a waiting or held screenshot (Settings only). */
@Composable
fun EbbThumb(item: EbbItem, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val px = (56 * ctx.resources.displayMetrics.density).toInt()
    val bmp = produceState<Bitmap?>(null, item.mediaId, item.heldPath) {
        value = withContext(Dispatchers.IO) { EbbMedia.thumbnail(ctx.applicationContext, item, px) }
    }.value
    Box(modifier.clip(RoundedCornerShape(6.dp))
        .background(Color.White.copy(alpha = 0.08f))) {
        if (bmp != null) Image(bmp.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

/** Screenshots are private: while this is on screen, the window can't be captured or shown in Recents. */
@Composable
fun EbbSecureWindow() {
    val ctx = LocalContext.current
    DisposableEffect(ctx) {
        val w = ctx.findActivity()?.window
        w?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { w?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** "38 min", "5 h", "3 days". */
fun ebbLeft(ms: Long): String {
    val m = (ms / 60_000L).coerceAtLeast(0)
    return when {
        m < 1 -> "less than a minute"
        m < 60 -> "$m min"
        m < 48 * 60 -> "${(m + 30) / 60} h"
        else -> "${(m + 12 * 60) / (24 * 60)} days"
    }
}

/** "412 MB" */
fun ebbSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "${bytes / (1L shl 20)} MB"
    else -> "${(bytes / 1024).coerceAtLeast(1)} KB"
}
