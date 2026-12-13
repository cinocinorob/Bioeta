package it.cinocinorob.bioeta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import it.cinocinorob.bioeta.AppViewModel
import it.cinocinorob.bioeta.health.Metric
import it.cinocinorob.bioeta.science.DailyAdvice
import it.cinocinorob.bioeta.science.DayKind
import it.cinocinorob.bioeta.science.Fitness
import it.cinocinorob.bioeta.science.GamePath
import it.cinocinorob.bioeta.science.LoadQuality
import java.util.Locale

/*
 * Schermata Oggi (design 2026-12): una sola cosa da guardare per volta.
 * 1) il compagno con il consiglio e la serie; 2) il percorso attività; 3) tre anelli; 4) la sfida della settimana.
 * Nessun valore inventato: se un dato manca l'anello resta vuoto con «—».
 */

private val Ink = Color(0xFF17181A)

/** Compagno (cuore di BioEtà) con il consiglio del giorno e la serie. */
@Composable
fun CompanionHeroCard(vm: AppViewModel, onOpen: () -> Unit) {
    val p = LocalPalette.current
    val g = vm.game
    LaunchedEffect(g) { vm.syncGame() }
    val pause = vm.activePause
    val mood = when {
        g == null -> moodFor(vm.today.readiness.score, vm.today.readiness.calibrating || !vm.hasAnyHealthPermission)
        pause != null || g.today.goal.rest -> Mood.SLEEPY
        g.today.met -> Mood.HAPPY
        else -> moodFor(vm.today.readiness.score, vm.today.readiness.calibrating)
    }
    val bpm = vm.wearable[Metric.RHR]?.lastOrNull()?.value
    val advice = if (g != null) DailyAdvice.line(g.today, vm.todayEffort, pause)
        else gentleMessage(mood, vm.today.readiness.flags.isNotEmpty()).first
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(p.card).clickable(onClick = onOpen)
            .padding(20.dp).testTag("hero_card"),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeartAvatar(mood, bpm, sizeDp = 76)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Consiglio di oggi · ${if (pause != null) "pausa" else vm.todayEffort.label.lowercase(Locale.ITALIAN)}",
                    style = MaterialTheme.typography.labelMedium, color = p.ink(p.brand), maxLines = 1,
                )
                Text(advice, style = MaterialTheme.typography.titleMedium, color = p.text, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }
        if (g != null && vm.gameOn) {
            val streak = g.dayStreak
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(p.tone(Tint.activity, 0.9f))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(BioIcons.Bolt, null, tint = Tint.activity, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    if (streak > 0) "Serie di $streak ${if (streak == 1) "giorno" else "giorni"}" else "Inizia una serie oggi",
                    style = MaterialTheme.typography.titleSmall, color = p.text, modifier = Modifier.weight(1f), maxLines = 1,
                )
                Text("record ${g.bestDayStreak}", style = MaterialTheme.typography.labelLarge, color = p.ink(Tint.activity), maxLines = 1)
            }
        }
    }
}

/** Percorso attività degli ultimi 10 giorni (passi rispetto alla tua fascia), come anteprima. */
@Composable
fun PathMiniCard(vm: AppViewModel, onOpen: () -> Unit) {
    val p = LocalPalette.current
    vm.game
    val inp = vm.gameInput ?: return
    val path = GamePath.path(inp, 10)
    if (path.isEmpty()) return
    val inside = path.count { it.kind == DayKind.MET || it.kind == DayKind.LIGHT_MET || it.kind == DayKind.REST }
    val done = path.count { it.kind != DayKind.PENDING }.coerceAtLeast(1)
    HealthCard("Percorso attività", BioIcons.Bolt, Tint.good, trailing = "$inside/$done nel percorso", onClick = onOpen,
        modifier = Modifier.testTag("path_mini")) {
        ActivityPath(path, 96, showLabels = true)
    }
}

/** Tre anelli: Recupero, Sonno, Sforzo. */
@Composable
fun TriadRings(vm: AppViewModel, onRecovery: () -> Unit, onSleep: () -> Unit, onEffort: () -> Unit) {
    val rec = vm.today.readiness.score
    val night = vm.today.night
    val sleepScore = vm.today.sleep?.score
    val load = vm.todayDayActivity?.takeIf { it.quality != LoadQuality.UNAVAILABLE }?.load
    val target = vm.targetLoad
    val sleepText = night?.totalSleepMin?.toInt()?.let { "${it / 60}h${"%02d".format(it % 60)}" } ?: "—"
    val effortFrac = if (load != null && target != null && target.high > 0) (load / target.high).toFloat() else 0f
    Row(Modifier.fillMaxWidth().testTag("triad"), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        RingTile("Recupero", rec?.toString() ?: "—", (rec ?: 0) / 100f, Tint.good, Modifier.weight(1f), onRecovery)
        RingTile("Sonno", sleepText, (sleepScore ?: 0) / 100f, Tint.sleep, Modifier.weight(1f), onSleep)
        RingTile("Sforzo", load?.let { String.format(Locale.ITALY, "%.0f", it) } ?: "—", effortFrac, Tint.activity, Modifier.weight(1f), onEffort)
    }
}

@Composable
private fun RingTile(label: String, value: String, fraction: Float, color: Color, modifier: Modifier, onClick: () -> Unit) {
    val p = LocalPalette.current
    Column(
        modifier.clip(RoundedCornerShape(24.dp)).background(p.card).clickable(onClick = onClick)
            .padding(vertical = 14.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ProgressRing(fraction, color, 76, 9) {
            Text(value, style = TextStyle(fontFamily = DisplayFont, fontWeight = FontWeight.Bold, fontSize = if (value.length > 4) 17.sp else 21.sp,
                fontFeatureSettings = TABULAR), color = p.text, maxLines = 1)
        }
        Text(label, style = MaterialTheme.typography.labelLarge, color = p.text, maxLines = 1)
    }
}

/** Sfida della settimana: 150 minuti di attività moderata o intensa (soglia OMS 2020), riquadro scuro. */
@Composable
fun WeekChallengeCard(vm: AppViewModel, onOpen: () -> Unit) {
    val today = java.time.LocalDate.now()
    val week = Fitness.weekActiveMinutes(vm.dayLoads, today)
    val goal = 150
    val left = 7 - today.dayOfWeek.value
    val frac = (week / goal.toFloat()).coerceIn(0f, 1f)
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(Ink).clickable(onClick = onOpen)
            .padding(20.dp).testTag("week_challenge"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("SFIDA DELLA SETTIMANA", style = MaterialTheme.typography.labelMedium, color = Color(0xFFF9B98A), modifier = Modifier.weight(1f), maxLines = 1)
            Text(if (left == 0) "ultimo giorno" else "$left ${if (left == 1) "giorno" else "giorni"} rimasti",
                style = MaterialTheme.typography.labelMedium, color = Color(0xFFC9CACE), maxLines = 1)
        }
        Text("$goal minuti attivi", style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.Bold)
        Box(Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFF3A3C41))) {
            Box(Modifier.fillMaxWidth(frac).height(12.dp).clip(RoundedCornerShape(6.dp)).background(Tint.activity))
        }
        Text(
            if (week >= goal) "Fatta: $week minuti. Ogni minuto in più conta ancora."
            else "$week su $goal · ne mancano ${goal - week}",
            style = MaterialTheme.typography.bodyMedium, color = Color(0xFFDADBDE),
        )
    }
}

/* ---------------- Movimento ---------------- */

/** Percorso attività grande: 30 giorni, con legenda. */
@Composable
fun PathBigCard(vm: AppViewModel) {
    val p = LocalPalette.current
    vm.game
    val inp = vm.gameInput ?: return
    val path = GamePath.path(inp, 30)
    if (path.isEmpty()) return
    val inside = path.count { it.kind == DayKind.MET || it.kind == DayKind.LIGHT_MET || it.kind == DayKind.REST }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(p.card).padding(20.dp).testTag("path_big"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text("Percorso attività", style = MaterialTheme.typography.titleLarge, color = p.text, modifier = Modifier.weight(1f))
            Text("30 giorni", style = MaterialTheme.typography.labelLarge, color = p.text2)
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text("$inside", style = TextStyle(fontFamily = DisplayFont, fontWeight = FontWeight.ExtraBold, fontSize = 44.sp, fontFeatureSettings = TABULAR), color = p.text)
            Spacer(Modifier.width(8.dp))
            Text("giorni nel percorso su ${path.count { it.kind != DayKind.PENDING }}", style = MaterialTheme.typography.bodyMedium, color = p.text2,
                modifier = Modifier.padding(bottom = 8.dp))
        }
        ActivityPath(path, 150, showLabels = true)
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            PathLegendDot(Tint.good, "fatto")
            PathLegendDot(Tint.warn, "mancato")
            PathLegendDot(Tint.sleep, "riposo")
            PathLegendDot(Tint.activity, "oggi")
        }
    }
}

@Composable
private fun PathLegendDot(c: Color, label: String) {
    val p = LocalPalette.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).background(c))
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = p.text2, maxLines = 1)
    }
}

/**
 * La tua scalata: ogni giorno passato nel percorso (obiettivo raggiunto o riposo consigliato) vale 100 m di quota.
 * Tappe fisse a 0, 15, 30, 50 e 80 giorni. È una regola di gioco dichiarata, non una misura fisiologica.
 */
@Composable
fun ClimbCard(vm: AppViewModel) {
    val p = LocalPalette.current
    vm.game
    val inp = vm.gameInput ?: return
    val days = GamePath.path(inp, 365).count { it.kind == DayKind.MET || it.kind == DayKind.LIGHT_MET || it.kind == DayKind.REST }
    val stages = listOf(0 to "Campo base", 15 to "Rifugio", 30 to "Passo", 50 to "Cresta", 80 to "Vetta")
    val idx = stages.indexOfLast { days >= it.first }
    val next = stages.getOrNull(idx + 1)
    val blue = Color(0xFF2457C5)
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(p.card).padding(20.dp).testTag("climb_card"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text("La tua scalata", style = MaterialTheme.typography.titleLarge, color = p.text, modifier = Modifier.weight(1f))
            Text("Quota ${"%,d".format(Locale.ITALY, days * 100)} m", style = MaterialTheme.typography.labelLarge, color = blue)
        }
        androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(110.dp)) {
            val w = size.width; val h = size.height
            // profilo: le tappe salgono da sinistra a destra
            val xs = listOf(0.02f, 0.27f, 0.52f, 0.76f, 0.97f).map { it * w }
            val ys = listOf(0.88f, 0.66f, 0.46f, 0.26f, 0.08f).map { it * h }
            val fill = androidx.compose.ui.graphics.Path().apply {
                moveTo(0f, h); xs.indices.forEach { lineTo(xs[it], ys[it]) }; lineTo(w, h * 0.14f); lineTo(w, h); close()
            }
            drawPath(fill, Color(0xFFE7EEFB))
            // tratto fatto (pieno) e da fare (punteggiato)
            val frac = if (next == null) 1f else {
                val a = stages[idx].first; val b = next.first
                (idx + (days - a).toFloat() / (b - a)) / (stages.size - 1)
            }
            val doneX = xs.first() + (xs.last() - xs.first()) * frac
            fun yAt(x: Float): Float {
                val i = (1 until xs.size).first { x <= xs[it] || it == xs.size - 1 }
                val t = ((x - xs[i - 1]) / (xs[i] - xs[i - 1])).coerceIn(0f, 1f)
                return ys[i - 1] + (ys[i] - ys[i - 1]) * t
            }
            val line = androidx.compose.ui.graphics.Path().apply { moveTo(xs[0], ys[0]); xs.indices.filter { xs[it] <= doneX }.forEach { lineTo(xs[it], ys[it]) }; lineTo(doneX, yAt(doneX)) }
            val todo = androidx.compose.ui.graphics.Path().apply { moveTo(doneX, yAt(doneX)); xs.indices.filter { xs[it] > doneX }.forEach { lineTo(xs[it], ys[it]) } }
            drawPath(todo, blue, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 6f, cap = androidx.compose.ui.graphics.StrokeCap.Round,
                pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(4f, 18f))))
            drawPath(line, blue, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 10f, cap = androidx.compose.ui.graphics.StrokeCap.Round,
                join = androidx.compose.ui.graphics.StrokeJoin.Round))
            xs.indices.forEach { i ->
                val reached = i <= idx
                drawCircle(if (reached) blue else Color.White, 11f, androidx.compose.ui.geometry.Offset(xs[i], ys[i]))
                if (!reached) drawCircle(blue, 11f, androidx.compose.ui.geometry.Offset(xs[i], ys[i]), style = androidx.compose.ui.graphics.drawscope.Stroke(5f))
            }
            drawCircle(Color.White, 20f, androidx.compose.ui.geometry.Offset(doneX, yAt(doneX)))
            drawCircle(Tint.good, 14f, androidx.compose.ui.geometry.Offset(doneX, yAt(doneX)))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            stages.forEachIndexed { i, s ->
                Text(s.second, style = MaterialTheme.typography.labelSmall, color = if (i == idx) p.text else p.text3,
                    fontWeight = if (i == idx) FontWeight.ExtraBold else FontWeight.Medium, maxLines = 1)
            }
        }
        Text(
            if (next == null) "Sei in vetta: $days giorni nel percorso nell'ultimo anno."
            else "Ogni giorno nel percorso vale 100 m. Ancora ${next.first - days} ${if (next.first - days == 1) "giorno" else "giorni"} per: ${next.second}.",
            style = MaterialTheme.typography.bodyMedium, color = p.text2,
        )
    }
}
