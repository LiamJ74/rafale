package com.liam.rafale

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.liam.rafale.ui.*
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

private class Day(val start: Long, var bytes: Long = 0, var count: Int = 0)
private class Slice(val cat: Category, var bytes: Long = 0, var count: Int = 0)

private fun startOfDay(t: Long) = Calendar.getInstance().apply {
    timeInMillis = t; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

/** Statistiques calculées depuis l'historique réel des téléchargements terminés. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StatsScreen(wide: Boolean) {
    val history by Downloads.history.collectAsState()
    var days by remember { mutableIntStateOf(30) }
    var byVolume by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf<Int?>(null) }

    val first = Calendar.getInstance().apply { timeInMillis = startOfDay(System.currentTimeMillis()); add(Calendar.DAY_OF_YEAR, -(days - 1)) }
    val start = first.timeInMillis
    val items = history.filter { it.date >= start }
    // jours calendaires (gère les changements d'heure, contrairement à +24 h)
    val series = remember(items, days) {
        val c = first.clone() as Calendar
        val list = List(days) { Day(c.timeInMillis).also { c.add(Calendar.DAY_OF_YEAR, 1) } }
        val idx = list.associateBy { it.start }
        for (f in items) idx[startOfDay(f.date)]?.let { it.bytes += f.size; it.count++ }
        list
    }
    val slices = remember(items) {
        items.groupBy { Category.of(it.name) }.map { (c, l) -> Slice(c, l.sumOf { it.size }, l.size) }.sortedByDescending { it.bytes }
    }
    val total = items.sumOf { it.size }
    val big = items.maxByOrNull { it.size }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(start = if (wide) 8.dp else 16.dp, end = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Segmented(listOf(7 to stringResource(R.string.stats_7d), 30 to stringResource(R.string.stats_30d), 90 to stringResource(R.string.stats_90d)), days) {
                days = it; selected = null
            }
            Segmented(listOf(true to stringResource(R.string.stats_volume), false to stringResource(R.string.stats_count)), byVolume) { byVolume = it }
        }

        val tiles = listOf<@Composable (Modifier) -> Unit>(
            { StatTile(stringResource(R.string.stats_volume), fmtBytes(total), Icons.Rounded.Download, C.cyan, it) },
            { StatTile(stringResource(R.string.stats_files), "${items.size}", Icons.Rounded.FileCopy, C.violet, it) },
            { StatTile(stringResource(R.string.stats_per_day), fmtBytes(total / days), Icons.Rounded.CalendarMonth, C.amber, it) },
            { StatTile(stringResource(R.string.stats_biggest), big?.let { b -> fmtBytes(b.size) } ?: "–", Icons.Rounded.EmojiEvents, C.green, it, big?.name) },
        )
        if (wide) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { tiles.forEach { it(Modifier.weight(1f)) } }
        else tiles.chunked(2).forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { row.forEach { it(Modifier.weight(1f)) } } }

        Panel(stringResource(if (byVolume) R.string.stats_volume_per_day else R.string.stats_count_per_day)) {
            val sel = selected?.let { series.getOrNull(it) }
            Text(
                sel?.let {
                    SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(it.start) + "  ·  " + fmtBytes(it.bytes) + "  ·  " +
                        pluralStringResource(R.plurals.files_count, it.count, it.count)
                } ?: stringResource(R.string.stats_tap_hint),
                fontSize = 12.sp, color = if (sel != null) C.text else C.faint, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth().height(200.dp)) {
                BarChart(series, byVolume, selected) { selected = if (selected == it) null else it }
                if (items.isEmpty()) Text(stringResource(R.string.stats_empty), fontSize = 13.sp, color = C.muted, modifier = Modifier.align(Alignment.Center))
            }
        }

        Panel(stringResource(R.string.stats_by_type)) {
            if (slices.isEmpty()) {
                Text(stringResource(R.string.stats_empty), fontSize = 13.sp, color = C.muted, modifier = Modifier.padding(vertical = 30.dp).align(Alignment.CenterHorizontally))
            } else {
                val legend = @Composable { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { slices.forEach { LegendRow(it, total, items.size, byVolume) } } }
                if (wide) Row(verticalAlignment = Alignment.CenterVertically) {
                    Donut(slices, byVolume, total, items.size, Modifier.size(180.dp))
                    Spacer(Modifier.width(24.dp))
                    Box(Modifier.weight(1f)) { legend() }
                } else {
                    Donut(slices, byVolume, total, items.size, Modifier.size(170.dp).align(Alignment.CenterHorizontally))
                    Spacer(Modifier.height(16.dp))
                    legend()
                }
            }
        }
        Text(stringResource(R.string.stats_footnote), fontSize = 11.sp, color = C.faint)
    }
}

@Composable
private fun BarChart(series: List<Day>, byVolume: Boolean, selected: Int?, onTap: (Int) -> Unit) {
    val measurer = rememberTextMeasurer()
    val label = TextStyle(color = C.faint, fontSize = 10.sp)
    val dayFmt = remember(series.size) { SimpleDateFormat(if (series.size == 7) "EEE" else "d MMM", Locale.getDefault()) }
    val values = series.map { if (byVolume) it.bytes.toFloat() else it.count.toFloat() }
    val max = (values.maxOrNull() ?: 0f).coerceAtLeast(1f)
    Canvas(Modifier.fillMaxSize().pointerInput(series.size) {
        detectTapGestures { p -> onTap(((p.x / size.width) * series.size).toInt().coerceIn(0, series.size - 1)) }
    }) {
        val bottom = size.height - 18.dp.toPx()
        val top = 14.dp.toPx()
        // repères horizontaux + valeur max
        for (i in 0..3) {
            val y = top + (bottom - top) * i / 3f
            drawLine(C.stroke, Offset(0f, y), Offset(size.width, y), 1f)
        }
        drawText(measurer, if (byVolume) fmtBytes(max.toLong()) else "${max.toInt()}", Offset(0f, 0f), label)
        val slot = size.width / series.size
        val w = (slot * 0.68f).coerceAtLeast(1.5f)
        val r = if (series.size > 30) 1.5.dp.toPx() else 4.dp.toPx()
        values.forEachIndexed { i, v ->
            if (v <= 0f) return@forEachIndexed
            val h = (bottom - top) * v / max
            val x = slot * i + (slot - w) / 2
            drawRoundRect(Brush.verticalGradient(listOf(C.cyan, C.violet), bottom - h, bottom), Offset(x, bottom - h), Size(w, h),
                CornerRadius(r, r), alpha = if (selected == null || selected == i) 1f else 0.45f)
        }
        selected?.let { drawRect(Color.White.copy(alpha = 0.06f), Offset(slot * it, top), Size(slot, bottom - top)) }
        // étiquettes de dates
        val step = when (series.size) { 7 -> 1; 30 -> 5; else -> 15 }
        for (i in series.indices step step) {
            val t = measurer.measure(dayFmt.format(series[i].start), label)
            val x = (slot * i + slot / 2 - t.size.width / 2).coerceIn(0f, size.width - t.size.width)
            drawText(t, topLeft = Offset(x, bottom + 4.dp.toPx()))
        }
    }
}

@Composable
private fun Donut(slices: List<Slice>, byVolume: Boolean, total: Long, count: Int, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val sum = slices.sumOf { if (byVolume) it.bytes.toDouble() else it.count.toDouble() }.coerceAtLeast(1.0)
            val stroke = size.minDimension * 0.17f
            val inset = stroke / 2
            var a = -90f
            for (s in slices) {
                val sweep = (360.0 * (if (byVolume) s.bytes.toDouble() else s.count.toDouble()) / sum).toFloat()
                if (sweep > 0f) drawArc(s.cat.color, a + 1f, (sweep - 2f).coerceAtLeast(0.5f), false, Offset(inset, inset),
                    Size(size.width - stroke, size.height - stroke), style = Stroke(stroke, cap = StrokeCap.Butt))
                a += sweep
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (byVolume) fmtBytes(total) else "$count", fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text(stringResource(if (byVolume) R.string.stats_in_total else R.string.stats_files_lc), fontSize = 11.sp, color = C.muted)
        }
    }
}

@Composable
private fun LegendRow(s: Slice, total: Long, count: Int, byVolume: Boolean) {
    val p = if (byVolume) (if (total > 0) s.bytes.toFloat() / total else 0f) else (if (count > 0) s.count.toFloat() / count else 0f)
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconTile(s.cat, 26.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(s.cat.titleRes), fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                Text("${fmtBytes(s.bytes)}  ·  ${pluralStringResource(R.plurals.files_count, s.count, s.count)}", fontSize = 11.sp, color = C.muted)
                Text("${(p * 100).toInt()} %", fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.width(44.dp), textAlign = androidx.compose.ui.text.style.TextAlign.End)
            }
            Spacer(Modifier.height(5.dp))
            Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.06f))) {
                Box(Modifier.fillMaxWidth(p.coerceAtLeast(0.01f)).fillMaxHeight().clip(CircleShape).background(s.cat.color))
            }
        }
    }
}

@Composable
private fun StatTile(title: String, value: String, icon: ImageVector, tint: Color, modifier: Modifier, note: String? = null) {
    Column(modifier.clip(RoundedCornerShape(14.dp)).background(C.surface).border(1.dp, C.stroke, RoundedCornerShape(14.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            Text(title, fontSize = 12.sp, color = C.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(value, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(note ?: " ", fontSize = 10.sp, color = C.faint, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    }
}

@Composable
private fun Panel(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(C.surface).border(1.dp, C.stroke, RoundedCornerShape(16.dp))
        .padding(16.dp)) {
        Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        content()
    }
}

@Composable
private fun <T> Segmented(options: List<Pair<T, String>>, value: T, onChange: (T) -> Unit) {
    Row(Modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.25f)).border(1.dp, C.stroke, CircleShape).padding(3.dp)) {
        options.forEach { (v, t) ->
            val on = v == value
            Text(t, fontSize = 12.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, color = if (on) C.text else C.muted,
                modifier = Modifier.clip(CircleShape).background(if (on) C.violet.copy(alpha = 0.2f) else Color.Transparent)
                    .clickable { onChange(v) }.padding(horizontal = 11.dp, vertical = 6.dp))
        }
    }
}
