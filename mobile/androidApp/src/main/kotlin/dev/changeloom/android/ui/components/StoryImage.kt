package dev.changeloom.android.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.crossfade
import dev.changeloom.android.ui.theme.ChangeloomTheme
import dev.changeloom.android.ui.theme.Radius

private const val BANNER_ASPECT_RATIO = 16f / 9f

/**
 * Renders a verified 16:9 third-party article photo. Collapses completely (renders nothing) when
 * [imageUrl] is null/blank or if Coil fails to load it, so cards never show broken placeholders.
 */
@Composable
internal fun StoryImage(
    imageUrl: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    shape: Shape = Radius.md,
) {
    if (imageUrl.isNullOrBlank()) return
    val c = ChangeloomTheme.colors
    val context = LocalContext.current
    val painter = rememberAsyncImagePainter(
        model = ImageRequest.Builder(context)
            .data(imageUrl)
            .crossfade(true)
            .build(),
    )
    val state by painter.state.collectAsStateWithLifecycle()
    if (state is AsyncImagePainter.State.Error) return

    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(BANNER_ASPECT_RATIO)
            .clip(shape)
            .background(c.elevated)
            .border(1.dp, c.line, shape),
    ) {
        Image(
            painter = painter,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}
