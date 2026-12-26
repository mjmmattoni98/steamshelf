package dev.steamshelf.ui.personal

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.steamshelf.R
import dev.steamshelf.media.Kind
import dev.steamshelf.media.MediaLocale
import dev.steamshelf.shelf.AnnualRecap
import dev.steamshelf.shelf.AnnualRecapCalculator
import dev.steamshelf.shelf.RecapOptions
import dev.steamshelf.shelf.recapSessionMinutes
import dev.steamshelf.ui.common.SectionCard
import dev.steamshelf.ui.media.deviceMediaLocale
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.Year
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RecapScreen(container: dev.steamshelf.AppContainer, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val recapSavedText = resources.getString(R.string.pf_recap_saved)
    val recapShareText = resources.getString(R.string.pf_recap_share)
    val repository = container.repository
    val shelf by repository.shelf.collectAsStateWithLifecycle()
    val locale = deviceMediaLocale()
    val en = locale == MediaLocale.EN
    val zone = remember { ZoneId.systemDefault() }
    val currentYear = remember { Year.now(zone).value }

    val availableYears = remember(shelf.entries, shelf.sessionHistory.size, shelf.history.size) {
        val years = sortedSetOf(currentYear)
        shelf.entries.values.forEach { e ->
            e.finished?.let { years += Instant.ofEpochMilli(it).atZone(zone).year }
            e.started?.let { years += Instant.ofEpochMilli(it).atZone(zone).year }
            e.runs.forEach { r -> r.finished?.let { years += Instant.ofEpochMilli(it).atZone(zone).year } }
        }
        shelf.history.forEach { if (it.date > 0) years += Instant.ofEpochMilli(it.date).atZone(zone).year }
        shelf.sessionHistory.forEach { years += Instant.ofEpochMilli(it.endedAt).atZone(zone).year }
        years.filter { it in 1970..currentYear }.sortedDescending()
    }
    var year by remember { mutableStateOf(currentYear) }
    var kinds by remember { mutableStateOf(Kind.entries.toSet()) }
    var includeHidden by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }

    val recap by produceState<AnnualRecap?>(null, year, kinds, includeHidden, shelf) {
        value = withContext(Dispatchers.Default) {
            val options = RecapOptions(year, kinds, includeHidden = includeHidden)
            val sessionMinutes = recapSessionMinutes(shelf.sessionHistory, year, zone)
            AnnualRecapCalculator.compute(
                shelf = shelf,
                games = repository.currentItems(),
                tagNames = repository.tagNames.value,
                options = options,
                pagesPerHour = shelf.pagesPerHour ?: 40,
                extraMinutesByKey = sessionMinutes,
                zone = zone,
            )
        }
    }

    val bitmap by produceState<Bitmap?>(null, recap, locale) {
        val current = recap ?: return@produceState
        value = withContext(Dispatchers.Default) { renderRecapBitmap(current, locale) }
    }

    fun pngBytesOf(bmp: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    val scope = rememberCoroutineScope()
    val saveDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri: Uri? ->
        val bmp = bitmap
        if (uri != null && bmp != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    } ?: throw java.io.IOException("Cannot write image")
                    withContext(Dispatchers.Main) { statusText = recapSavedText }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    withContext(Dispatchers.Main) { statusText = e.message }
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.pf_recap)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(stringResource(R.string.pf_recap_local), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            SectionCard(stringResource(R.string.pf_recap)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = {
                        val older = availableYears.firstOrNull { it < year } ?: (year - 1).coerceAtLeast(1900)
                        year = older
                    }) { Text("−") }
                    Text(year.toString(), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = {
                        year = (year + 1).coerceAtMost(currentYear)
                    }, enabled = year < currentYear) { Text("+") }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Kind.entries.forEach { kind ->
                        FilterChip(
                            selected = kind in kinds,
                            onClick = {
                                val next = if (kind in kinds) kinds - kind else kinds + kind
                                kinds = if (next.isEmpty()) Kind.entries.toSet() else next
                            },
                            label = { Text(kind.label(locale)) },
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.shelf_chip_hidden), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = includeHidden, onCheckedChange = { includeHidden = it })
                }
            }

            val bmp = bitmap
            if (bmp != null) {
                Card(Modifier.fillMaxWidth()) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = stringResource(R.string.pf_recap),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth().aspectRatio(1200f / 1500f).clip(RoundedCornerShape(12.dp)),
                    )
                }
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            try {
                                val dir = File(context.cacheDir, "recaps").apply { mkdirs() }
                                val file = File(dir, "omnishelf-recap-$year.png")
                                file.writeBytes(pngBytesOf(bmp))
                                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "image/png"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    putExtra(Intent.EXTRA_SUBJECT, "OmniShelf Recap $year")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                val chooser = Intent.createChooser(share, recapShareText).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(chooser)
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                withContext(Dispatchers.Main) { statusText = e.message }
                            }
                        }
                    },
                ) { Text(stringResource(R.string.pf_recap_share)) }

                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            scope.launch(Dispatchers.IO) {
                                try {
                                    val values = ContentValues().apply {
                                        put(MediaStore.Images.Media.DISPLAY_NAME, "omnishelf-recap-$year.png")
                                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                                        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/OmniShelf")
                                        put(MediaStore.Images.Media.IS_PENDING, 1)
                                    }
                                    val resolver = context.contentResolver
                                    val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                                        ?: throw java.io.IOException("MediaStore insert failed")
                                    try {
                                        resolver.openOutputStream(uri, "wt")?.use { out ->
                                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                                        } ?: throw java.io.IOException("MediaStore write failed")
                                        values.clear()
                                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                                        resolver.update(uri, values, null, null)
                                    } catch (e: Exception) {
                                        resolver.delete(uri, null, null)
                                        throw e
                                    }
                                    withContext(Dispatchers.Main) { statusText = recapSavedText }
                                } catch (e: Exception) {
                                    if (e is CancellationException) throw e
                                    withContext(Dispatchers.Main) { statusText = e.message }
                                }
                            }
                        } else {
                            saveDocument.launch("omnishelf-recap-$year.png")
                        }
                    },
                ) { Text(stringResource(R.string.pf_recap_save)) }
            } else {
                CircularProgressIndicator()
            }

            if (statusText != null) {
                Text(statusText.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

/** Local 1200x1500 PNG renderer matching RecapSvg's palette and never drawing private notes. */
private fun renderRecapBitmap(recap: AnnualRecap, locale: MediaLocale): Bitmap {
    val en = locale == MediaLocale.EN
    val bmp = Bitmap.createBitmap(1200, 1500, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f }
    val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL) }
    val bold = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }

    fun color(hex: String) = Color.parseColor(hex)
    fun roundRect(l: Float, t: Float, r: Float, b: Float, hex: String, radius: Float = 24f, border: String? = null) {
        fill.style = Paint.Style.FILL
        fill.color = color(hex)
        val rect = RectF(l, t, r, b)
        c.drawRoundRect(rect, radius, radius, fill)
        if (border != null) {
            stroke.color = color(border)
            c.drawRoundRect(rect, radius, radius, stroke)
        }
    }
    fun text(s: String, x: Float, y: Float, size: Float, hex: String, isBold: Boolean = false, maxWidth: Float = 1024f) {
        val p = if (isBold) bold else txt
        p.textSize = size
        p.color = color(hex)
        var out = s
        while (out.length > 1 && p.measureText(out) > maxWidth) out = out.dropLast(1)
        if (out != s) out = out.dropLast(1).trimEnd() + "…"
        c.drawText(out, x, y, p)
    }

    val bg = "#0B1220"
    val panel = "#111C30"
    val card = "#15233B"
    val border = "#273A5C"
    val track = "#1E2E4A"
    val fg = "#F3F6FC"
    val muted = "#A8B6CE"
    val teal = "#2DD4BF"
    val gold = "#FBBF24"
    val violet = "#A78BFA"

    fill.style = Paint.Style.FILL
    fill.color = color(bg)
    c.drawRect(0f, 0f, 1200f, 1500f, fill)
    fill.color = color("#142B3D"); c.drawCircle(1120f, 90f, 210f, fill)
    fill.color = color("#221D3D"); c.drawCircle(70f, 1420f, 190f, fill)
    roundRect(44f, 36f, 1112f, 1428f, panel, 36f, border)

    text("OmniShelf · Recap ${recap.year}", 88f, 110f, 46f, fg, true)
    text(if (en) "Annual recap · Your year in stories" else "Resumen anual · Tu año en historias", 88f, 154f, 24f, muted)
    roundRect(88f, 168f, 228f, 172f, teal, 2f)
    roundRect(234f, 168f, 304f, 172f, gold, 2f)
    roundRect(310f, 168f, 355f, 172f, violet, 2f)

    // Hero numbers
    roundRect(76f, 190f, 1124f, 386f, card, 24f, border)
    text(if (en) "TIME TRACKED THIS YEAR" else "TIEMPO DE ESTE AÑO", 116f, 232f, 18f, teal, true)
    text(recap.hoursTotal.toString(), 116f, 316f, 86f, fg, true)
    text((if (en) "hours (" else "horas (") + recap.minutesTracked + (if (en) " min tracked)" else " min registrados)"), 116f, 356f, 22f, muted)

    text(if (en) "TITLES COMPLETED" else "TÍTULOS TERMINADOS", 644f, 232f, 18f, gold, true)
    text(recap.finishedCount.toString(), 644f, 316f, 86f, fg, true)
    text(
        if (en) "${recap.firstTimeCount} first time · ${recap.repeatCount} again" else "${recap.firstTimeCount} primera vez · ${recap.repeatCount} otras veces",
        644f, 356f, 21f, muted, maxWidth = 450f,
    )

    // Profile
    roundRect(76f, 404f, 1124f, 592f, card, 24f, border)
    val profileTitle = if (en) recap.profileTitleEn.ifBlank { recap.profileTitle } else recap.profileTitle
    val profileDesc = if (en) recap.profileDescriptionEn.ifBlank { recap.profileDescription } else recap.profileDescription
    text(profileTitle, 112f, 466f, 36f, violet, true)
    val words = profileDesc.split(Regex("\\s+"))
    var line = ""
    var ly = 512f
    for (w in words) {
        val candidate = if (line.isEmpty()) w else "$line $w"
        txt.textSize = 23f
        if (txt.measureText(candidate) > 968f && line.isNotEmpty()) {
            text(line, 112f, ly, 23f, muted)
            line = w
            ly += 32f
            if (ly > 576f) break
        } else {
            line = candidate
        }
    }
    if (line.isNotEmpty() && ly <= 576f) text(line, 112f, ly, 23f, muted)

    // Month bars
    roundRect(76f, 610f, 1124f, 906f, card, 24f, border)
    text(if (en) "MONTH BY MONTH" else "MES A MES", 112f, 650f, 18f, teal, true)
    val maxMonth = recap.monthMinutes.maxOrNull()?.coerceAtLeast(1) ?: 1
    val initials = if (en) listOf("J", "F", "M", "A", "M", "J", "J", "A", "S", "O", "N", "D")
        else listOf("E", "F", "M", "A", "M", "J", "J", "A", "S", "O", "N", "D")
    for (i in 0 until 12) {
        val x = 112f + i * 82f
        roundRect(x, 680f, x + 54f, 844f, track, 8f)
        val value = recap.monthMinutes.getOrElse(i) { 0 }
        val barH = if (value <= 0) 0f else (value.toFloat() / maxMonth * 156f).coerceAtLeast(8f)
        if (barH > 0f) roundRect(x, 844f - barH, x + 54f, 844f, if (recap.mostActiveMonth == i + 1) gold else teal, 8f)
        text(initials[i], x + 19f, 878f, 22f, muted, true, maxWidth = 40f)
    }

    // Two top lists
    roundRect(76f, 924f, 588f, 1230f, card, 24f, border)
    text(if (en) "TOP RATED" else "MEJOR VALORADOS", 108f, 966f, 18f, gold, true)
    recap.topRated.take(4).forEachIndexed { i, item ->
        text("${i + 1}. ${item.title}", 108f, 1012f + i * 52f, 24f, fg, maxWidth = 448f)
    }

    roundRect(612f, 924f, 1124f, 1230f, card, 24f, border)
    text(if (en) "MOST TIME SPENT" else "MÁS TIEMPO DEDICADO", 644f, 966f, 18f, violet, true)
    recap.mostTimeSpent.take(4).forEachIndexed { i, item ->
        val hours = if (item.hours > 0) "${item.hours} h" else "${item.minutes} min"
        text("${i + 1}. ${item.title} · $hours", 644f, 1012f + i * 52f, 23f, fg, maxWidth = 448f)
    }

    // Bottom facts + private footer
    roundRect(76f, 1248f, 1124f, 1382f, card, 24f, border)
    val facts = buildList {
        if (recap.topGenres.isNotEmpty()) add(recap.topGenres.take(3).joinToString(" · "))
        if (recap.episodesCompletedOrWatched > 0) add((if (en) "Episodes: " else "Episodios: ") + recap.episodesCompletedOrWatched)
        if (recap.pagesRead > 0) add((if (en) "Pages: " else "Páginas: ") + recap.pagesRead)
    }.joinToString("   |   ").ifBlank { recap.profileTitle }
    text(facts, 108f, 1324f, 24f, muted, maxWidth = 984f)
    text(if (en) "Generated locally · Nothing uploaded" else "Generado localmente · Sin subir datos", 88f, 1410f, 20f, muted)
    return bmp
}
