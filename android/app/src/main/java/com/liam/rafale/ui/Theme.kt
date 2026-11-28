package com.liam.rafale.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.liam.rafale.Category

object C {
    val bg = Color(0xFF0B0B11)
    val sidebar = Color(0xFF100F19)
    val surface = Color.White.copy(alpha = 0.04f)
    val stroke = Color.White.copy(alpha = 0.08f)
    val text = Color.White.copy(alpha = 0.93f)
    val muted = Color.White.copy(alpha = 0.62f)
    val faint = Color.White.copy(alpha = 0.45f)
    val violet = Color(0xFF8C73FF)
    val cyan = Color(0xFF4DCCFA)
    val amber = Color(0xFFFFC24A)
    val red = Color(0xFFFF6B73)
    val green = Color(0xFF5CDB94)
    val flow = Brush.horizontalGradient(listOf(violet, cyan))
}

val Category.color: Color get() = when (this) {
    Category.VIDEO -> Color(0xFFFF7380)
    Category.MUSIC -> C.cyan
    Category.DOCUMENT -> C.amber
    Category.ARCHIVE -> C.violet
    Category.APP -> Color(0xFF739EFF)
    Category.IMAGE -> C.green
    Category.OTHER -> Color.White.copy(alpha = 0.7f)
}

val Category.icon: ImageVector get() = when (this) {
    Category.VIDEO -> Icons.Rounded.SmartDisplay
    Category.MUSIC -> Icons.Rounded.GraphicEq
    Category.DOCUMENT -> Icons.Rounded.Description
    Category.ARCHIVE -> Icons.Rounded.Inventory2
    Category.APP -> Icons.Rounded.SportsEsports
    Category.IMAGE -> Icons.Rounded.Image
    Category.OTHER -> Icons.Rounded.InsertDriveFile
}

@Composable
fun RafaleTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = C.violet, secondary = C.cyan, background = C.bg, surface = C.sidebar,
            onPrimary = Color.White, onBackground = C.text, onSurface = C.text, error = C.red,
        ),
    ) {
        CompositionLocalProvider(LocalContentColor provides C.text, content = content)
    }
}

/** Fond sombre + halos discrets. */
fun Modifier.backdrop() = this
    .background(C.bg)
    .drawBehind {
        drawRect(Brush.radialGradient(listOf(C.violet.copy(alpha = 0.22f), Color.Transparent),
            center = Offset(0f, 0f), radius = size.maxDimension * 0.7f))
        drawRect(Brush.radialGradient(listOf(C.cyan.copy(alpha = 0.10f), Color.Transparent),
            center = Offset(size.width, size.height * 0.6f), radius = size.maxDimension * 0.6f))
    }

@Composable
fun IconTile(category: Category, size: Dp = 44.dp) {
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * 0.28f))
            .background(category.color.copy(alpha = 0.14f))
            .border(1.dp, category.color.copy(alpha = 0.28f), RoundedCornerShape(size * 0.28f)),
        contentAlignment = Alignment.Center,
    ) { Icon(category.icon, null, tint = category.color, modifier = Modifier.size(size * 0.5f)) }
}

@Composable
fun FlowBar(progress: Float, modifier: Modifier = Modifier, tint: Brush = C.flow, indeterminate: Boolean = false) {
    val animated by animateFloatAsState(progress, tween(250, easing = FastOutSlowInEasing), label = "p")
    val inf = rememberInfiniteTransition(label = "i")
    val shift by inf.animateFloat(0f, 0.7f, infiniteRepeatable(tween(1100), RepeatMode.Reverse), label = "s")
    Box(modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.07f))) {
        if (indeterminate) {
            Box(Modifier.fillMaxWidth(0.3f).fillMaxHeight().offsetFraction(shift).clip(CircleShape).background(tint))
        } else {
            Box(Modifier.fillMaxWidth(animated.coerceAtLeast(0.01f)).fillMaxHeight().clip(CircleShape).background(tint))
        }
    }
}

private fun Modifier.offsetFraction(f: Float) = layout { m, c ->
    val p = m.measure(c)
    layout(c.maxWidth, p.height) { p.place((c.maxWidth * f).toInt(), 0) }
}

@Composable
fun Sparkline(samples: List<Long>, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        if (samples.size < 2) return@Canvas
        val maxV = (samples.maxOrNull() ?: 0L).coerceAtLeast(1L).toFloat()
        val pts = samples.mapIndexed { i, v ->
            Offset(size.width * i / (samples.size - 1), size.height * (1 - v / maxV) * 0.9f + 2f)
        }
        val line = Path().apply { moveTo(pts[0].x, pts[0].y); pts.drop(1).forEach { lineTo(it.x, it.y) } }
        val fill = Path().apply { addPath(line); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
        drawPath(fill, Brush.verticalGradient(listOf(C.violet.copy(alpha = 0.35f), Color.Transparent)))
        drawPath(line, Brush.horizontalGradient(listOf(C.violet, C.cyan)), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        drawCircle(C.cyan, 3.dp.toPx(), pts.last())
    }
}

@Composable
fun PrimaryButton(text: String, icon: ImageVector? = null, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(12.dp)).background(if (enabled) C.flow else Brush.linearGradient(listOf(C.stroke, C.stroke)))
            .then(if (enabled) Modifier.clickableNoRipple(onClick) else Modifier)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            icon?.let { Icon(it, null, tint = Color.White, modifier = Modifier.size(18.dp)) }
            Text(text, color = Color.White, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
fun SecondaryButton(text: String, icon: ImageVector? = null, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(12.dp)).background(C.surface).border(1.dp, C.stroke, RoundedCornerShape(12.dp))
            .clickableNoRipple(onClick).padding(horizontal = 18.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            icon?.let { Icon(it, null, modifier = Modifier.size(18.dp)) }
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
fun RoundIcon(icon: ImageVector, desc: String, tint: Color = C.text, onClick: () -> Unit) {
    // Box plutôt qu'IconButton : IconButton impose 48 dp de zone tactile et déborde sur ses voisins
    Box(
        Modifier.size(40.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.06f)).clickable(onClick = onClick)
            .semantics { contentDescription = desc; role = androidx.compose.ui.semantics.Role.Button },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp)) }
}

fun Modifier.clickableNoRipple(onClick: () -> Unit) = this.clickable(onClick = onClick)
