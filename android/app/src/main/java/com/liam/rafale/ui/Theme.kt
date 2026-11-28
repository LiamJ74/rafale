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
import com.liam.rafale.Downloads
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.platform.LocalContext
import org.json.JSONObject

/** Jeu de couleurs d'un thème, lu depuis docs/themes.json (copié en asset au build). */
@Immutable
data class Palette(
    val id: String, val names: Map<String, String>, val dark: Boolean,
    val bg: Color, val glow: Color, val surface: Color, val stroke: Color,
    val text: Color, val muted: Color, val faint: Color,
    val accentA: Color, val accentB: Color, val onAccent: Color,
    val success: Color, val warning: Color, val danger: Color, val info: Color,
) {
    /** Dégradé d'accent : boutons, progression, sélection. */
    val flow = Brush.horizontalGradient(listOf(accentA, accentB))
    /** Logo : même dégradé, en diagonale comme l'icône du lanceur. */
    val logo = Brush.linearGradient(listOf(accentA, accentB))
    /** Fond des feuilles et dialogues : les cartes (surface) s'y détachent. */
    val sheet get() = bg
    /** Voile léger dérivé du texte (pistes, boutons ronds) : gris clair en Clair, voile clair en sombre. */
    val tint = text.copy(alpha = 0.07f)
    /** Creux dérivé du fond (stepper, segmenté, champ de destination). */
    val well = bg.copy(alpha = 0.6f)
    fun name(lang: String) = names[lang] ?: names["fr"] ?: id
}

object Themes {
    const val AUTO = "auto"
    @Volatile private var cache: List<Palette>? = null

    fun all(c: Context): List<Palette> = cache ?: parse(c.assets.open("themes.json").bufferedReader().use { it.readText() }).also { cache = it }

    private fun parse(json: String): List<Palette> {
        val a = JSONObject(json).getJSONArray("themes")
        return List(a.length()) { i ->
            val o = a.getJSONObject(i)
            fun col(k: String) = Color(android.graphics.Color.parseColor(o.getString(k)))
            val n = o.getJSONObject("name")
            Palette(o.getString("id"), n.keys().asSequence().associateWith { n.getString(it) }, o.getBoolean("dark"),
                col("bg"), col("glow"), col("surface"), col("stroke"), col("text"), col("muted"), col("faint"),
                col("accentA"), col("accentB"), col("onAccent"), col("success"), col("warning"), col("danger"), col("info"))
        }
    }

    /** « Material You » : couleurs du fond d'écran (Android 12+), clair ou sombre selon le système. */
    const val MATERIAL = "material"

    /** « auto » (ou id inconnu) : Nuit si le système est en mode sombre, Clair sinon. */
    fun resolve(c: Context, id: String, systemDark: Boolean): Palette {
        if (id == MATERIAL) return material(c, systemDark)
        val l = all(c)
        return l.firstOrNull { it.id == id } ?: l.first { it.id == if (systemDark) "nuit" else "clair" }
    }

    /**
     * Palette tirée du schéma dynamique. primary et tertiary ont le même ton dans le système tonal M3,
     * donc onPrimary reste lisible sur tout le dégradé. Succès / avertissement repris de Nuit ou Clair.
     */
    fun material(c: Context, dark: Boolean): Palette {
        val s = if (dark) dynamicDarkColorScheme(c) else dynamicLightColorScheme(c)
        val base = all(c).first { it.id == if (dark) "nuit" else "clair" }
        return Palette(
            MATERIAL, mapOf("fr" to "Material You", "en" to "Material You", "es" to "Material You", "pt" to "Material You"), dark,
            bg = s.surface, glow = s.primaryContainer.copy(alpha = if (dark) 0.55f else 0.8f),
            surface = s.surfaceContainer, stroke = s.outlineVariant,
            text = s.onSurface, muted = s.onSurfaceVariant, faint = s.outline,
            accentA = s.primary, accentB = s.tertiary, onAccent = s.onPrimary,
            success = base.success, warning = base.warning, danger = s.error, info = s.secondary,
        )
    }

    /** Hors Compose (notifications, barres système au démarrage). */
    fun current(c: Context) = resolve(c, Downloads.settings.value.theme, c.resources.configuration.isNightModeActive)
}

val LocalPalette = staticCompositionLocalOf<Palette> { error("RafaleTheme manquant") }

/** Thème courant. Dans un Canvas / drawBehind, le lire avant (`val p = C`). */
val C: Palette @Composable @ReadOnlyComposable get() = LocalPalette.current

val Category.color: Color @Composable @ReadOnlyComposable get() = when (this) {
    Category.VIDEO -> if (C.dark) Color(0xFFFF7380) else Color(0xFFC2185B)
    Category.MUSIC -> C.info
    Category.DOCUMENT -> C.warning
    Category.ARCHIVE -> C.accentA
    Category.APP -> if (C.dark) Color(0xFF739EFF) else Color(0xFF3557C8)
    Category.IMAGE -> C.success
    Category.OTHER -> C.muted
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
    val settings by Downloads.settings.collectAsState()
    val p = Themes.resolve(LocalContext.current, settings.theme, isSystemInDarkTheme())
    val scheme = if (p.dark) darkColorScheme() else lightColorScheme()
    MaterialTheme(
        colorScheme = scheme.copy(
            primary = p.accentA, onPrimary = p.onAccent, secondary = p.accentB, onSecondary = p.onAccent,
            background = p.bg, onBackground = p.text, surface = p.surface, onSurface = p.text,
            surfaceVariant = p.surface, onSurfaceVariant = p.muted, outline = p.faint, outlineVariant = p.stroke,
            surfaceContainerLowest = p.surface, surfaceContainerLow = p.surface, surfaceContainer = p.surface,
            surfaceContainerHigh = p.surface, surfaceContainerHighest = p.surface,
            error = p.danger, onError = p.bg,
        ),
    ) {
        CompositionLocalProvider(LocalPalette provides p, LocalContentColor provides p.text, content = content)
    }
}

/** Barres système transparentes, icônes claires sur thème sombre et foncées sur thème clair. */
fun ComponentActivity.systemBars(dark: Boolean) {
    val t = android.graphics.Color.TRANSPARENT
    val style = if (dark) SystemBarStyle.dark(t) else SystemBarStyle.light(t, t)
    enableEdgeToEdge(style, style)
}

/** Fond du thème + halos discrets (couleur glow). */
@Composable
fun Modifier.backdrop(): Modifier {
    val p = C
    return background(p.bg).drawBehind {
        drawRect(Brush.radialGradient(listOf(p.glow, Color.Transparent),
            center = Offset(0f, 0f), radius = size.maxDimension * 0.7f))
        drawRect(Brush.radialGradient(listOf(p.glow.copy(alpha = 0.5f), Color.Transparent),
            center = Offset(size.width, size.height * 0.6f), radius = size.maxDimension * 0.6f))
    }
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
    Box(modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(C.tint)) {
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
    val p = C
    Canvas(modifier) {
        if (samples.size < 2) return@Canvas
        val maxV = (samples.maxOrNull() ?: 0L).coerceAtLeast(1L).toFloat()
        val pts = samples.mapIndexed { i, v ->
            Offset(size.width * i / (samples.size - 1), size.height * (1 - v / maxV) * 0.9f + 2f)
        }
        val line = Path().apply { moveTo(pts[0].x, pts[0].y); pts.drop(1).forEach { lineTo(it.x, it.y) } }
        val fill = Path().apply { addPath(line); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
        drawPath(fill, Brush.verticalGradient(listOf(p.accentA.copy(alpha = 0.35f), Color.Transparent)))
        drawPath(line, Brush.horizontalGradient(listOf(p.accentA, p.accentB)), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        drawCircle(p.accentB, 3.dp.toPx(), pts.last())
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
        val fg = if (enabled) C.onAccent else C.muted
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            icon?.let { Icon(it, null, tint = fg, modifier = Modifier.size(18.dp)) }
            Text(text, color = fg, style = MaterialTheme.typography.labelLarge)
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
        Modifier.size(40.dp).clip(CircleShape).background(C.tint).clickable(onClick = onClick)
            .semantics { contentDescription = desc; role = androidx.compose.ui.semantics.Role.Button },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp)) }
}

fun Modifier.clickableNoRipple(onClick: () -> Unit) = this.clickable(onClick = onClick)
