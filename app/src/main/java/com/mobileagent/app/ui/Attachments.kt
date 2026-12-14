package com.mobileagent.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private val imageExt = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")
private val videoExt = setOf("mp4", "webm", "mov", "mkv")

fun openWithApp(ctx: Context, f: File) {
    try {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val ext = f.extension.lowercase()
        val type = if (ext == "apk") "application/vnd.android.package-archive"
        else MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(Intent.createChooser(i, f.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        Toast.makeText(ctx, "No app can open this file", Toast.LENGTH_SHORT).show()
    }
}

/** First frame of a video, scaled down. */
internal fun videoThumb(path: String, target: Int = 480): ImageBitmap? {
    val r = android.media.MediaMetadataRetriever()
    return try {
        r.setDataSource(path)
        val frame = r.getFrameAtTime(0) ?: return null
        val scale = target.toFloat() / maxOf(frame.width, frame.height)
        val bmp = if (scale < 1f) android.graphics.Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt().coerceAtLeast(1), (frame.height * scale).toInt().coerceAtLeast(1), true) else frame
        bmp.asImageBitmap()
    } catch (e: Exception) {
        null
    } finally {
        try { r.release() } catch (e: Exception) { /* ignore */ }
    }
}

internal fun decodeThumb(path: String, target: Int = 480): ImageBitmap? = try {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, opts)
    var sample = 1
    while (opts.outWidth / (sample * 2) >= target && opts.outHeight / (sample * 2) >= target) sample *= 2
    BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
} catch (e: Exception) {
    null
}

/** Generated images as thumbnails, other files (videos) as open chips. Tapping opens the file. */
@Composable
fun AttachmentRow(paths: List<String>) {
    val ctx = LocalContext.current
    Row(
        Modifier.horizontalScroll(rememberScrollState()).padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (p in paths) {
            val f = File(p)
            val ext = f.extension.lowercase()
            if (ext in imageExt) {
                val bmp by produceState<ImageBitmap?>(null, p) { value = withContext(Dispatchers.IO) { decodeThumb(p) } }
                Box(
                    Modifier.size(160.dp).clip(ControlShape)
                        .background(AgentColors.Card)
                        .border(1.dp, AgentColors.Hairline, ControlShape)
                        .clickable { openWithApp(ctx, f) },
                    contentAlignment = Alignment.Center,
                ) {
                    val b = bmp
                    if (b != null) {
                        Image(b, contentDescription = f.name, contentScale = ContentScale.Crop, modifier = Modifier.size(160.dp))
                    } else {
                        Text(f.name, style = MetaStyle, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(8.dp))
                    }
                }
            } else {
                Row(
                    Modifier.background(AgentColors.Card, ControlShape)
                        .border(1.dp, AgentColors.Hairline, ControlShape)
                        .clickable { openWithApp(ctx, f) }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (ext in videoExt) Icons.Outlined.PlayCircle else Icons.Outlined.Description,
                        null, tint = AgentColors.Text2, modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(f.name, style = CodeStyle, color = AgentColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
