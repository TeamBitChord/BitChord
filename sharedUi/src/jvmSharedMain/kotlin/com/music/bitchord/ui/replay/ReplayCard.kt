package com.music.bitchord.ui.replay

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.music.bitchord.data.model.CARD_ART_PX
import com.music.bitchord.data.model.ROW_ART_PX
import com.music.bitchord.data.model.artworkAt
import com.music.bitchord.ui.theme.rememberArtworkPalette
import java.util.Locale

/**
 * One headline number as a portrait stat card: square artwork on top, the fact
 * below in large type.
 *
 * Every card is exactly [ReplayStatCardWidth] by [ReplayStatCardHeight], so the
 * row reads as one set rather than differently-sized tiles. The body is a
 * diagonal three-stop gradient drawn from the card's own artwork, with a
 * halftone dot screen fading out toward the foot, and a hairline border that
 * keeps the edge defined on loud gradients. Text rides in the palette's own
 * on-background colours over the gradient's deep end, in both themes. No
 * account name: the numbers are the same whoever is signed in, and the share
 * poster already carries the holder where it belongs.
 *
 * Press answers on the way down — a 100ms settle to 0.97 under the finger —
 * because feedback that waits for release feels dead, and this row is opened
 * from the Library's most-visited page.
 */
@Composable
fun ReplayCreditCard(
    label: String,
    value: String,
    detail: String?,
    artworkUrl: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberArtworkPalette(artworkUrl)
    Box(
        modifier = modifier
            .width(ReplayStatCardWidth)
            .height(ReplayStatCardHeight)
            .clip(CardShape)
            .background(
                Brush.linearGradient(
                    colors = listOf(palette.accent, palette.wash, palette.background),
                    start = Offset.Zero,
                    end = Offset.Infinite,
                ),
            )
            .border(1.dp, cardEdge(palette.background), CardShape)
            .then(pressable(onClick)),
    ) {
        HalftoneDots(color = palette.onBackground)
        Column(Modifier.fillMaxSize().padding(10.dp)) {
            if (artworkUrl != null) {
                AsyncImage(
                    model = artworkUrl.artworkAt(CARD_ART_PX),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(ArtShape),
                )
            } else {
                StatInitialFallback(value = value)
            }

            Spacer(Modifier.height(10.dp))

            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = palette.onBackgroundVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = 24.sp,
                    lineHeight = 28.sp,
                ),
                fontWeight = FontWeight.W700,
                color = palette.onBackground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.weight(1f))
            if (detail != null) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.onBackgroundVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * The minutes headline as the row's feature card: the same size as its
 * siblings, but typographic rather than pictorial — a number needs no cover.
 * The figure is set large with tight tracking, and the top artists run under
 * it as a honeycomb of hexagon faces, so the card still shows *whose*
 * listening those minutes are.
 *
 * Everything else is the shared card system — same size, same gradient recipe,
 * same fading halftone, same edge — so it leads the row without leaving it.
 */
@Composable
fun ReplayMinutesCard(
    label: String,
    value: String,
    detail: String?,
    blobs: List<String>,
    artworkUrl: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberArtworkPalette(artworkUrl)
    Box(
        modifier = modifier
            .width(ReplayStatCardWidth)
            .height(ReplayStatCardHeight)
            .clip(CardShape)
            .background(
                Brush.linearGradient(
                    colors = listOf(palette.accent, palette.wash, palette.background),
                    start = Offset.Zero,
                    end = Offset.Infinite,
                ),
            )
            .border(1.dp, cardEdge(palette.background), CardShape)
            .then(pressable(onClick)),
    ) {
        HalftoneDots(color = palette.onBackground)
        Column(Modifier.fillMaxSize().padding(12.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = palette.onBackgroundVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.displaySmall.copy(
                    fontSize = 44.sp,
                    lineHeight = 46.sp,
                    fontWeight = FontWeight.W800,
                    letterSpacing = (-0.02).em,
                ),
                color = palette.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(12.dp))
            ArtistHoneycomb(urls = blobs)
            Spacer(Modifier.weight(1f))
            if (detail != null) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.onBackgroundVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * The top artists as a honeycomb: hexagon faces nested in two staggered rows
 * of three and two, edge to edge, with only the comb's own seams between
 * them. No rings — the hexagons carry the structure on their own.
 */
@Composable
private fun ArtistHoneycomb(urls: List<String>) {
    val faces = urls.take(HoneySlots.size)
    if (faces.isEmpty()) return
    Box(Modifier.fillMaxWidth().height(HoneycombHeight)) {
        faces.forEachIndexed { index, url ->
            val slot = HoneySlots[index]
            AsyncImage(
                model = url.artworkAt(ROW_ART_PX),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .offset(x = slot.x, y = slot.y)
                    .width(HoneyCell)
                    .aspectRatio(HoneyRatio)
                    .clip(HexagonShape),
            )
        }
    }
}

/**
 * A regular pointy-top hexagon with rounded corners, the honeycomb's cell:
 * peaks top and bottom, vertical edges left and right, so staggered rows nest
 * into each other's notches and lock into a grid.
 */
private object HexagonShape : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val w = size.width
        val h = size.height
        val r = with(density) { 7.dp.toPx() }
        val v = arrayOf(
            Offset(w * 0.5f, 0f),
            Offset(w, h * 0.25f),
            Offset(w, h * 0.75f),
            Offset(w * 0.5f, h),
            Offset(0f, h * 0.75f),
            Offset(0f, h * 0.25f),
        )
        fun toward(from: Offset, to: Offset, dist: Float): Offset {
            val d = to - from
            return from + d * (dist / d.getDistance())
        }
        return Outline.Generic(Path().apply {
            v.forEachIndexed { i, vertex ->
                val a = toward(vertex, v[(i + v.size - 1) % v.size], r)
                val b = toward(vertex, v[(i + 1) % v.size], r)
                if (i == 0) moveTo(a.x, a.y) else lineTo(a.x, a.y)
                quadraticTo(vertex.x, vertex.y, b.x, b.y)
            }
            close()
        })
    }
}

/** Honeycomb slots: three cells up top, two nested under their seams. */
private data class HoneySlot(val x: Dp, val y: Dp)

private val HoneyCell = 48.dp

/** Width over height of a regular hexagon. */
private const val HoneyRatio = 0.866f

private val HoneySlots = listOf(
    HoneySlot(x = 0.dp, y = 0.dp),
    HoneySlot(x = 52.dp, y = 0.dp),
    HoneySlot(x = 104.dp, y = 0.dp),
    HoneySlot(x = 26.dp, y = 45.dp),
    HoneySlot(x = 78.dp, y = 45.dp),
)

private val HoneycombHeight = 102.dp

/** Instant press answer: settle to 0.97 on the way down, back on release. */
@Composable
private fun pressable(onClick: () -> Unit): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = tween(100),
        label = "press",
    )
    return Modifier
        .graphicsLayer(scaleX = scale, scaleY = scale)
        .clickable(interactionSource = interaction, onClick = onClick)
}

/** A hairline that keeps the card's edge defined on loud gradients. */
private fun cardEdge(background: Color): Color =
    if (background.luminance() < 0.5f) Color.White.copy(alpha = 0.25f)
    else Color.Black.copy(alpha = 0.12f)

/**
 * A halftone dot screen over the card's gradient: staggered rows whose opacity
 * falls off toward the foot, like ink running out down a printed poster. The
 * grain gathers behind the artwork and clears where the text sits. One pass,
 * no animation — it is paper, not an effect.
 */
@Composable
private fun HalftoneDots(color: Color) {
    Canvas(Modifier.fillMaxSize()) {
        val step = 9.dp.toPx()
        val radius = 1.3.dp.toPx()
        var y = step / 2f
        var row = 0
        while (y < size.height) {
            // Offset every other row by half a step: the stagger is what reads
            // as print rather than as a grid.
            var x = step / 2f + if (row % 2 == 1) step / 2f else 0f
            // Opacity decreases down the card, fading to nothing at the foot.
            val alpha = 0.22f * (1f - y / size.height)
            while (x < size.width) {
                drawCircle(color = color.copy(alpha = alpha), radius = radius, center = Offset(x, y))
                x += step
            }
            y += step
            row++
        }
    }
}

/** The letter a coverless card stands in for, on its own word's colour. */
@Composable
private fun StatInitialFallback(value: String) {
    val hue = (value.hashCode().toFloat() % 360f + 360f) % 360f
    val color = Color.hsl(hue, 0.55f, 0.45f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(ArtShape)
            .background(Brush.linearGradient(listOf(color, color.copy(alpha = 0.55f)))),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = value.take(1).uppercase(Locale.ROOT),
            style = MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.W800,
            color = Color.White,
        )
    }
}

/**
 * A rank badge. Number one is the accent; the rest are quiet, because a chart
 * where every position shouts has no first place.
 */
@Composable
fun RankBadge(rank: Int, accent: Color, modifier: Modifier = Modifier) {
    Text(
        text = rank.toString(),
        style = if (rank == 1) {
            MaterialTheme.typography.titleLarge
        } else {
            MaterialTheme.typography.titleMedium
        },
        fontWeight = FontWeight.W800,
        color = if (rank == 1) accent else Color.White.copy(alpha = 0.45f),
        modifier = modifier.width(28.dp),
    )
}

/**
 * A stand-in cover for a row that has no artwork — a genre, which is a word
 * rather than a release. Its initial on a colour derived from the word itself,
 * so the same genre is the same colour every time the page is opened.
 */
@Composable
fun InitialTile(text: String, size: Dp, shape: Shape) {
    val hue = (text.hashCode().toFloat() % 360f + 360f) % 360f
    val color = Color.hsl(hue, 0.55f, 0.45f)
    Box(
        Modifier
            .size(size)
            .clip(shape)
            .background(Brush.linearGradient(listOf(color, color.copy(alpha = 0.55f)))),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text.take(1).uppercase(Locale.ROOT),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.W800,
            color = Color.White,
        )
    }
}

/** Stat tile width: two read side by side with a third peeking. */
val ReplayStatCardWidth = 176.dp

/** Fixed with [ReplayStatCardWidth]: every card is exactly the same size. */
val ReplayStatCardHeight = 280.dp

private val CardShape = RoundedCornerShape(16.dp)
private val ArtShape = RoundedCornerShape(12.dp)
