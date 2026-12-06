// SPDX-License-Identifier: AGPL-3.0-or-later

package app.concat.editor.ui.editor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.concat.editor.api.PackageInfo
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Immutable bundled artwork shared by both the shelf and the full catalogue.
// A bounded cache avoids decoding every card again when the user scrolls back.
private val cardCache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
}
private val visualKinds = setOf("effect", "filter", "transition")
private val assetId = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

/** A still from the real desktop renderer, independent of timeline selection.
 * Audio packages and unbundled packages use an honest kind-specific glyph.
 */
@Composable
internal fun PackageArtwork(pkg: PackageInfo) {
    val assets = LocalContext.current.assets
    val bundledVisual = pkg.kind in visualKinds && assetId.matches(pkg.id)
    // Remember by identity, so a recycled tile never displays another effect.
    key(pkg.id, pkg.kind, assets) {
        val bitmap by produceState<Bitmap?>(if (bundledVisual) cardCache.get(pkg.id) else null, pkg.id, pkg.kind, assets) {
            if (bundledVisual) {
                value = withContext(Dispatchers.IO) {
                    cardCache.get(pkg.id) ?: try {
                        assets.open("${pkg.id}.jpg").use { BitmapFactory.decodeStream(it) }
                            ?.also { cardCache.put(pkg.id, it) }
                    } catch (_: IOException) {
                        null
                    }
                }
            } else {
                value = null
            }
        }
        val image = bitmap
        if (image != null) {
            Image(image.asImageBitmap(), contentDescription = null,
                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            ConcatIcon(
                when (pkg.kind) {
                    "audio" -> ConcatIcons.Waveform
                    "filter" -> ConcatIcons.Filter
                    "transition" -> ConcatIcons.Transition
                    else -> ConcatIcons.Sparkle
                },
                tint = ConcatColors.fgMuted, size = 26.dp,
            )
        }
    }
}
