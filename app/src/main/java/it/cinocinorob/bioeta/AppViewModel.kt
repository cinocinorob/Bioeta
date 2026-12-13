package it.cinocinorob.bioeta

import it.cinocinorob.bioeta.data.SyncState
import it.cinocinorob.bioeta.data.SyncStatus
import it.cinocinorob.bioeta.data.WorkoutStats
import it.cinocinorob.bioeta.data.WorkoutStore
import it.cinocinorob.bioeta.science.*
import androidx.glance.appwidget.updateAll
import it.cinocinorob.bioeta.widget.BioWidget
import it.cinocinorob.bioeta.widget.WidgetData
import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.health.connect.client.HealthConnectClient
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import it.cinocinorob.bioeta.data.BioAgeEngine
import it.cinocinorob.bioeta.data.Plausibility
import it.cinocinorob.bioeta.data.Analytes
import it.cinocinorob.bioeta.data.AutoBackup
import it.cinocinorob.bioeta.data.Sex
import it.cinocinorob.bioeta.data.DayScores
import it.cinocinorob.bioeta.data.Scoring
import it.cinocinorob.bioeta.data.ScoringInputs
import it.cinocinorob.bioeta.data.HealthCache
import it.cinocinorob.bioeta.data.HealthSnapshot
import it.cinocinorob.bioeta.data.HealthSync
import it.cinocinorob.bioeta.data.DayInputs
import it.cinocinorob.bioeta.data.Ledger
import it.cinocinorob.bioeta.data.LedgerEntry
import it.cinocinorob.bioeta.data.LedgerStore
import it.cinocinorob.bioeta.data.ScoreChange
import it.cinocinorob.bioeta.assistant.CitationCheck
import it.cinocinorob.bioeta.assistant.Claude
import it.cinocinorob.bioeta.assistant.Prompt
import it.cinocinorob.bioeta.science.BloodPressure
import it.cinocinorob.bioeta.science.BpReading
import it.cinocinorob.bioeta.science.BpSummary
import it.cinocinorob.bioeta.science.DailyValue
import it.cinocinorob.bioeta.science.DayLoad
import it.cinocinorob.bioeta.science.Fitness
import it.cinocinorob.bioeta.science.Journal
import it.cinocinorob.bioeta.science.JournalEntry
import it.cinocinorob.bioeta.science.TagEffect
import it.cinocinorob.bioeta.science.TargetLoad
import it.cinocinorob.bioeta.science.ExerciseLoad
import it.cinocinorob.bioeta.science.Insight
import it.cinocinorob.bioeta.science.Readiness
import it.cinocinorob.bioeta.science.ScoreResult
import it.cinocinorob.bioeta.science.SleepNight
import it.cinocinorob.bioeta.science.SleepScore
import it.cinocinorob.bioeta.science.InsightEngine
import it.cinocinorob.bioeta.science.InsightInput
import it.cinocinorob.bioeta.data.LabStore
import it.cinocinorob.bioeta.data.LabValue
import it.cinocinorob.bioeta.data.ReportParser
import it.cinocinorob.bioeta.data.ReportText
import it.cinocinorob.bioeta.data.GameStore
import it.cinocinorob.bioeta.data.DoctorReport
import it.cinocinorob.bioeta.data.Panel
import it.cinocinorob.bioeta.data.PhenoPoint
import it.cinocinorob.bioeta.data.Profile
import it.cinocinorob.bioeta.health.DailyPoint
import it.cinocinorob.bioeta.health.HealthRepo
import it.cinocinorob.bioeta.health.Metric
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val store = LabStore(app)
    val health = HealthRepo(app)

    var panels by mutableStateOf(store.loadPanels())
        private set
    var profile by mutableStateOf(store.loadProfile())
        private set
    var hcStatus by mutableIntStateOf(health.sdkStatus())
        private set
    var granted by mutableStateOf<Set<String>>(emptySet())
        private set
    /** Fotografia salvata dell'ultima lettura: l'app si apre già con i dati (vedi HealthCache). */
    private val healthCache = HealthCache(app)
    private var snapshot: HealthSnapshot = healthCache.load()

    var wearable by mutableStateOf<Map<Metric, List<DailyPoint>>>(snapshot.wearable)
        private set
    var loading by mutableStateOf(false)
        private set
    /** Ultimo dato scritto dall'orologio in Connessione Salute (null = nessuno o non leggibile). */
    var lastWearable by mutableStateOf<java.time.Instant?>(snapshot.lastWearable)
        private set
    var message by mutableStateOf<String?>(null)

    val phenoSeries: List<PhenoPoint> get() = BioAgeEngine.series(panels, profile)

    val hcAvailable: Boolean get() = hcStatus == HealthConnectClient.SDK_AVAILABLE
    val hasAnyHealthPermission: Boolean get() = granted.any { it in health.permissions && it != HealthRepo.HISTORY_PERMISSION }

    private var refreshJob: kotlinx.coroutines.Job? = null

    private var lastFull = 0L

    /** Momento dell'ultima lettura riuscita da Connessione Salute (mostrato nella dashboard). */
    var lastRefresh by mutableStateOf<java.time.Instant?>(snapshot.lastRefresh)
        private set

    /**
     * Lettura in due fasi:
     * 1) veloce (≈1 s): passi e attività di oggi, ultime 3 notti, ultimo dato dell'orologio → la schermata
     *    Oggi si riempie subito;
     * 2) completa: storico 120 giorni, sonno 75 giorni, carico cardiaco 28 giorni (può richiedere decine
     *    di secondi; ripetuta al massimo ogni 10 minuti, o subito se interrotta).
     * Prima la fase veloce arrivava solo alla fine della completa: se l'app veniva chiusa a metà,
     * passi e sonno di oggi non comparivano mai.
     */
    fun refreshHealth(force: Boolean = false) {
        hcStatus = health.sdkStatus()
        if (!hcAvailable) return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            loading = true
            try {
                granted = health.granted()
                if (hasAnyHealthPermission) {
                    val sync = HealthSync(health)
                    // Lettura incrementale: i cambiamenti dall'ultimo token decidono se serve rileggere tutto
                    val (needFull, changes) = sync.decide(snapshot, force)
                    snapshot = sync.quick(snapshot).let { s -> if (changes != null && !changes.expired && changes.newToken != null) s.copy(changesToken = changes.newToken) else s }
                    applySnapshot(snapshot)
                    // Allenamenti e minuti attivi/carico di oggi già nella fase veloce
                    quietly { syncSessions() }
                    quietly { refreshToday() }
                    quietly { refreshNutrition() }
                    quietly { refreshBp() }
                    quietly { updateLedger() }
                    quietly { syncGame() }
                    saveSnapshot()
                    updateWidget()
                    if (needFull) {
                        snapshot = sync.full(snapshot, granted)
                        applySnapshot(snapshot)
                        refreshFitness()
                        quietly { updateLedger() }
                        quietly { syncGame() }
                        saveSnapshot()
                        updateWidget()
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "Lettura da Connessione Salute non riuscita: ${e.message}"
            } finally {
                loading = false
            }
        }
    }

    private fun applySnapshot(s: HealthSnapshot) {
        wearable = s.wearable
        sleepNights = s.nights
        exercises = s.exercises
        if (s.todayDate == java.time.LocalDate.now()) todayActivity = s.today
        lastWearable = s.lastWearable
        lastRefresh = s.lastRefresh
    }

    private suspend fun saveSnapshot() {
        val s = snapshot.copy(today = todayActivity ?: snapshot.today, todayDate = if (todayActivity != null) java.time.LocalDate.now() else snapshot.todayDate)
        snapshot = s
        withContext(Dispatchers.IO) { runCatching { healthCache.save(s) } }
    }

    /** Ultimo aggiornamento eseguito in background (null se mai). */
    val lastBackgroundSync: java.time.Instant? get() = healthCache.load().lastBackground

    /** Esegue un passo opzionale: gli errori non bloccano il resto, la cancellazione sì. */
    private inline fun quietly(block: () -> Unit) {
        try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
    }

    /** Aggiorna il widget della schermata Home con i valori correnti. */
    private suspend fun updateWidget() {
        runCatching {
            val t = today
            WidgetData.save(
                getApplication<Application>(),
                readiness = t.readiness.score, sleep = t.sleep?.score,
                steps = todayActivity?.steps, stepGoal = (if (gameOn) game?.today?.goal?.target else null) ?: Fitness.stepGoal(profile.ageAt(java.time.LocalDate.now())),
                load = todayLoad?.load, day = dayScore.score,
            )
            BioWidget().updateAll(getApplication<Application>())
        }
    }

    /** Interrompe le letture quando l'app va in secondo piano (Connessione Salute le rifiuterebbe). */
    fun stopReads() { refreshJob?.cancel(); loading = false }

    fun onPermissionsResult(@Suppress("UNUSED_PARAMETER") result: Set<String>) = refreshHealth(force = true)

    fun savePanel(p: Panel) {
        panels = (panels.filter { it.id != p.id } + p).sortedBy { it.date }
        store.savePanels(panels)
        autoBackupNow()
    }

    fun deletePanel(id: String) {
        panels = panels.filter { it.id != id }
        store.savePanels(panels)
        autoBackupNow()
    }

    fun updateProfile(p: Profile) {
        profile = p
        store.saveProfile(p)
        autoBackupNow()
    }

    // ---------------- Backup automatico ----------------

    val backup = AutoBackup(app)
    var backupFolder by mutableStateOf(backup.folderName())
        private set
    var lastBackup by mutableStateOf(backup.lastBackup)
        private set
    var backupError by mutableStateOf(backup.lastError)
        private set

    fun setBackupFolder(uri: Uri) {
        backup.setFolder(uri)
        backupFolder = backup.folderName()
        autoBackupNow(announce = true)
    }

    fun disableBackupFolder() {
        backup.clearFolder()
        backupFolder = null
        backupError = null
    }

    fun autoBackupNow(announce: Boolean = false) {
        if (backup.folderUri == null) return
        val json = backupJson().toString(2)
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { backup.write(json) }
            lastBackup = backup.lastBackup
            backupError = backup.lastError
            if (announce) message = if (ok) "Backup salvato in \"${backupFolder ?: "cartella"}\"." else "Backup non riuscito: ${backupError}"
        }
    }

    fun exportTo(uri: Uri) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use {
                        it.write(backupJson().toString(2).toByteArray())
                    }
                }.isSuccess
            }
            message = if (ok) "Backup esportato (${panels.size} prelievi)." else "Esportazione non riuscita."
        }
    }

    /** Backup completo: dati locali + archivio ECG (file in Base64). */
    private fun backupJson(): JSONObject = LabStore.toJson(panels, profile, bpReadings, journal).put("ecg", ecgStore.backupJson(ecgRecords)).put("game", gameStore.toJson())

    // ---------------- Archivio ECG (PDF esportati dall'app ECG di Google Health / Fitbit) ----------------

    private val ecgStore = it.cinocinorob.bioeta.data.EcgStore(app)
    var ecgRecords by mutableStateOf(ecgStore.load())
        private set
    /** Chiesta l'apertura dell'archivio ECG (dopo un import da condivisione). */
    var openEcgRequest by mutableStateOf(false)

    fun ecgFile(r: EcgRecord): java.io.File = ecgStore.file(r)

    /** Import di un ECG scelto dall'utente: il testo del PDF dà data, risultato e frequenza. */
    fun importEcg(uri: Uri) {
        viewModelScope.launch {
            importing = true
            try {
                val app = getApplication<Application>()
                val bytes = withContext(Dispatchers.IO) { app.contentResolver.openInputStream(uri)?.use { it.readBytes() } } ?: error("File non leggibile")
                val isPdf = bytes.size > 4 && String(bytes, 0, 4) == "%PDF"
                val text = withContext(Dispatchers.IO) { runCatching { ReportText.extract(app, uri, null).text }.getOrDefault("") }
                addEcg(bytes, isPdf, text)
            } catch (e: Exception) {
                message = "Impossibile leggere l'ECG: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                importing = false
            }
        }
    }

    private suspend fun addEcg(bytes: ByteArray, isPdf: Boolean, text: String) {
        val p = EcgParser.parse(text)
        val r = EcgRecord(
            java.util.UUID.randomUUID().toString(), p.time ?: java.time.LocalDateTime.now().withSecond(0).withNano(0),
            p.result, p.heartRate, if (isPdf) "pdf" else "image", parsed = p.result != EcgResult.UNKNOWN,
        )
        ecgRecords = withContext(Dispatchers.IO) { ecgStore.add(r, bytes, ecgRecords) }
        message = if (r.result == EcgResult.UNKNOWN) "ECG archiviato: indica tu il risultato mostrato dall'app ECG."
            else "ECG del ${EcgStats.fmt(r.time)} archiviato: ${r.result.label.lowercase()}."
        autoBackupNow()
    }

    fun setEcgResult(r: EcgRecord, result: EcgResult) {
        ecgRecords = ecgRecords.map { if (it.id == r.id) it.copy(result = result, parsed = false) else it }
        ecgStore.save(ecgRecords)
    }

    fun deleteEcg(r: EcgRecord) {
        ecgRecords = ecgStore.delete(r, ecgRecords)
    }

    /**
     * File condiviso con BioEtà da un'altra app (es. «Esporta PDF» dell'ECG): se il testo è un referto ECG va
     * nell'archivio ECG, altrimenti è trattato come referto di analisi del sangue.
     */
    fun importShared(uri: Uri) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val text = withContext(Dispatchers.IO) { runCatching { ReportText.extract(app, uri, null).text }.getOrNull() }
            if (text != null && EcgParser.looksLikeEcg(text)) {
                val bytes = withContext(Dispatchers.IO) { app.contentResolver.openInputStream(uri)?.use { it.readBytes() } }
                if (bytes == null) { message = "File non leggibile."; return@launch }
                addEcg(bytes, bytes.size > 4 && String(bytes, 0, 4) == "%PDF", text)
                openEcgRequest = true
            } else importReport(uri)
        }
    }

    // ---------------- Import referti (PDF / foto) ----------------

    data class ImportDraft(val panel: Panel, val notes: List<String>, val foundKeys: Set<String>)

    var importDraft by mutableStateOf<ImportDraft?>(null)
    var passwordFor by mutableStateOf<Uri?>(null)
    var passwordWasWrong by mutableStateOf(false)
        private set
    var importing by mutableStateOf(false)
        private set

    fun importReport(uri: Uri, password: String? = null) {
        viewModelScope.launch {
            importing = true
            try {
                val ex = withContext(Dispatchers.IO) {
                    ReportText.extract(getApplication<Application>(), uri, password)
                }
                val r = ReportParser.parse(ex.text)
                passwordFor = null
                if (r.values.isEmpty()) {
                    message = if (ex.text.isBlank()) "Nessun testo leggibile nel file."
                    else "Nessun valore riconosciuto. Puoi inserirli a mano con \"Inserisci\"."
                    return@launch
                }
                val notes = buildList {
                    add("${r.values.size} valori riconosciuti${if (ex.usedOcr) " tramite OCR (verifica con più attenzione)" else ""}.")
                    if (r.date == null) add("Data del prelievo non trovata: impostata a oggi, correggila.")
                    val unknownUnit = r.values.values.filter { !it.unitRecognized }
                        .mapNotNull { Analytes.get(it.key)?.name }
                    if (unknownUnit.isNotEmpty()) add("Unità non indicata nel referto per: ${unknownUnit.joinToString(", ")} (assunta quella standard).")
                    addAll(r.notes)
                }
                importDraft = ImportDraft(
                    panel = Panel(
                        date = r.date ?: java.time.LocalDate.now(),
                        lab = r.lab ?: "",
                        note = "Importato da referto",
                        values = r.values.mapValues { LabValue(it.value.value, it.value.belowLimit) },
                    ),
                    notes = notes,
                    foundKeys = r.values.keys,
                )
            } catch (e: ReportText.PasswordRequired) {
                passwordWasWrong = e.wrongPassword
                passwordFor = uri
            } catch (e: Exception) {
                message = "Impossibile leggere il referto: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                importing = false
            }
        }
    }

    private var journalImport: List<JournalEntry> = emptyList()

    fun importFrom(uri: Uri) {
        // Se l'utente sceglie un referto (PDF/immagine) invece di un backup, lo indirizza all'import referti
        val type = getApplication<Application>().contentResolver.getType(uri) ?: ""
        if (type == "application/pdf" || type.startsWith("image/")) {
            importReport(uri)
            return
        }
        viewModelScope.launch {
            val parsed = withContext(Dispatchers.IO) {
                runCatching {
                    val text = getApplication<Application>().contentResolver.openInputStream(uri)!!
                        .bufferedReader().use { it.readText() }
                    val root = JSONObject(text)
                    journalImport = LabStore.journalFromJson(root)
                    Triple(LabStore.panelsFromJson(root), LabStore.profileFromJson(root), LabStore.bpFromJson(root))
                }.getOrNull()
            }
            if (parsed == null) {
                message = "File non valido: qui si importa il backup .json. Per i referti PDF usa Analisi → Importa referto."
                return@launch
            }
            val (imported, prof, bpImported) = parsed
            // Archivio ECG nel backup (se presente)
            withContext(Dispatchers.IO) {
                runCatching {
                    val root = JSONObject(getApplication<Application>().contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
                    root.optJSONArray("ecg")?.let { ecgRecords = ecgStore.restore(it, ecgRecords) }
                    root.optJSONObject("game")?.let { g -> gameStore.restore(g) }
                }
            }
            if (journalImport.isNotEmpty()) {
                val dates = journalImport.map { it.date }.toSet()
                journal = (journal.filter { it.date !in dates } + journalImport).sortedBy { it.date }
                store.saveJournal(journal)
            }
            if (bpImported.isNotEmpty()) {
                val bpIds = bpImported.map { it.id }.toSet()
                bpReadings = (bpReadings.filter { it.id !in bpIds } + bpImported).sortedBy { it.time }
                store.saveBp(bpReadings)
            }
            // Unione per id: i prelievi importati sostituiscono quelli con lo stesso id
            val ids = imported.map { it.id }.toSet()
            panels = (panels.filter { it.id !in ids } + imported).sortedBy { it.date }
            store.savePanels(panels)
            if (prof != null && profile.birthDate == null) updateProfile(prof)
            frozenWeeks = gameStore.loadWeeks(); badgeDates = gameStore.loadBadges(); bestStreakSaved = gameStore.bestStreak(); pauses = gameStore.loadPauses()
            autoBackupNow()
            message = "Ripristinati ${imported.size} prelievi."
        }
    }


    // ---------------- Insight basati su evidenze ----------------

    val insights: List<Insight>
        get() {
            val today = java.time.LocalDate.now()
            val cutoff = today.minusMonths(18)
            val recentPanels = panels.filter { !it.date.isBefore(cutoff) }.sortedByDescending { it.date }
            fun latest(k: String): LabValue? = recentPanels.firstNotNullOfOrNull { p -> Plausibility.usable(p, k) }
            val egfr = recentPanels.firstNotNullOfOrNull { BioAgeEngine.egfr(it, profile) }
            fun rec(m: Metric): Double? = wearable[m]?.takeIf { it.isNotEmpty() }?.let { HealthRepo.summarize(m, it).recent }
            val vo2 = profile.vo2Manual ?: wearable[Metric.VO2]?.filter { it.date.isAfter(today.minusDays(30)) }
                ?.map { it.value }?.takeIf { it.isNotEmpty() }?.average()
            val last = phenoSeries.lastOrNull()?.takeIf { !it.panel.date.isBefore(cutoff) }
            return InsightEngine.build(
                InsightInput(
                    age = profile.ageAt(today),
                    male = profile.sex == Sex.M,
                    ldl = latest("ldl")?.value,
                    hdl = latest("hdl")?.value,
                    tg = latest("tg")?.value,
                    glucose = latest(Analytes.GLUCOSE)?.value,
                    hba1c = latest("hba1c")?.value,
                    crp = latest(Analytes.CRP)?.value,
                    crpBelowLimit = latest(Analytes.CRP)?.belowLimit == true,
                    egfr = egfr,
                    vitD = latest("vitd")?.value,
                    homocys = latest("homocys")?.value,
                    lpa = latest("lpa")?.value,
                    rhr7d = rec(Metric.RHR),
                    sleep7d = rec(Metric.SLEEP),
                    steps7d = rec(Metric.STEPS),
                    vo2 = vo2,
                    phenoDelta = last?.let { it.result.phenoAge - it.age },
                    bp = bpSummary?.takeIf { java.time.Duration.between(bpAll.last().time, java.time.LocalDateTime.now()).toDays() <= 60 },
                )
            )
        }

    // ---------------- Assistente (Claude + PubMed) ----------------

    data class ChatMsg(
        val fromUser: Boolean,
        val text: String,
        val citations: CitationCheck.Report? = null,
        val cost: String? = null,
        val isError: Boolean = false,
    )

    private val secrets = app.getSharedPreferences("secrets", android.content.Context.MODE_PRIVATE)
    private val settings = app.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)

    var apiKey by mutableStateOf(secrets.getString("api_key", "") ?: "")
        private set
    var model by mutableStateOf(settings.getString("model", Claude.MODELS.first().first) ?: Claude.MODELS.first().first)
        private set
    var disclaimerAccepted by mutableStateOf(settings.getBoolean("disclaimer_v1", false))
        private set
    var chat by mutableStateOf<List<ChatMsg>>(emptyList())
        private set
    var thinking by mutableStateOf(false)
        private set
    var thinkingStep by mutableStateOf<String?>(null)
        private set

    /** Contesto pseudonimizzato inviato all'assistente (API o app Claude). */
    fun assistantContext(): String {
        val t = today
        val recovery = buildString {
            append("Punteggi BioEtà di oggi (algoritmo trasparente dell'app, non validato clinicamente):\n")
            append("- Sonno: ${t.sleep?.score ?: "n.d."}; Prontezza: ${t.readiness.score ?: "in calibrazione"}\n")
            (t.sleep?.contributors.orEmpty() + t.readiness.contributors).forEach { c ->
                append("- ${c.label}: ${c.score ?: "n.d."}/100 — ${c.detail}\n")
            }
            t.readiness.flags.forEach { append("- Avviso: $it\n") }
        }
        val bp = bpSummary
        val extra = buildString {
            append(recovery)
            if (bp != null) {
                append("\nPressione arteriosa domiciliare (media ultimi 7 giorni, primo giorno escluso): ${bp.meanSys.toInt()}/${bp.meanDia.toInt()} mmHg su ${bp.n} misure in ${bp.days} giorni")
                bp.morning?.let { append("; mattino ${it.first.toInt()}/${it.second.toInt()}") }
                bp.evening?.let { append("; sera ${it.first.toInt()}/${it.second.toInt()}") }
                bp.trendSys?.let { append("; tendenza sistolica ${String.format(java.util.Locale.ITALY, "%+.1f", it)} mmHg/mese") }
                append("; categoria ESC 2024 domiciliare: ${bp.category.label}\n")
            }
        }
        val fit = buildString {
            val tl = todayLoad
            if (dayLoads.isNotEmpty()) {
                append("\nAttività (dalla frequenza cardiaca): carico cardiaco di oggi ${tl?.load?.toInt() ?: "n.d."} (obiettivo ${targetLoad?.let { "${it.low.toInt()}–${it.high.toInt()}" } ?: "non ancora calcolabile"}); ")
                append("minuti attivi questa settimana ${Fitness.weekActiveMinutes(dayLoads, java.time.LocalDate.now())}/150 (OMS); ")
                append("carico medio 28 giorni ${dayLoads.map { it.load }.average().toInt()}\n")
            }
            todayActivity?.let { append("Passi oggi ${it.steps}\n") }
            val recentJ = journal.filter { it.date.isAfter(java.time.LocalDate.now().minusDays(7)) }
            if (recentJ.isNotEmpty()) append("Diario ultimi 7 giorni: " + recentJ.joinToString("; ") { e -> "${e.date}: umore ${e.mood ?: "-"}, energia ${e.energy ?: "-"}, ${e.tags.joinToString(", ")}" } + "\n")
            tagEffects.forEach { append("Associazione personale: ${it.tag} → prontezza del giorno dopo ${it.diff.toInt()} punti (n=${it.nWith}/${it.nWithout})\n") }
        }
        return Prompt.context(profile, panels, wearable, extra + fit)
    }

    // ---- Modalità gratuita: domanda inviata all'app Claude dell'utente ----
    /**
     * Tema grafico (predefinito: segue il sistema). Chiave nuova «theme_v2»: il nuovo design nasce chiaro e la scelta
     * fatta con il design precedente (predefinito scuro) non viene riportata.
     */
    var themeMode by mutableStateOf(runCatching { it.cinocinorob.bioeta.ui.ThemeMode.valueOf(settings.getString("theme_v2", "SYSTEM") ?: "SYSTEM") }.getOrDefault(it.cinocinorob.bioeta.ui.ThemeMode.SYSTEM))
        private set

    // ---------------- Report per il medico ----------------

    /** Crea il PDF per il medico con i dati attuali (sul telefono; si condivide solo se l'utente lo sceglie). */
    suspend fun buildDoctorReport(): java.io.File {
        val today = java.time.LocalDate.now()
        val loc = java.util.Locale.ITALY
        fun f(v: Double, d: Int = 0) = String.format(loc, "%.${d}f", v)
        val dfm = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.ITALIAN)
        val sections = mutableListOf<DoctorReport.Section>()
        // Pressione
        val bp = bpSummary
        val bpLines = mutableListOf<String>()
        if (bp == null) bpLines += "Nessuna misura registrata."
        else {
            bpLines += "Media domiciliare ${f(bp.meanSys)}/${f(bp.meanDia)} mmHg su ${bp.n} misure in ${bp.days} giorni (${bp.from.format(dfm)} – ${bp.to.format(dfm)}), primo giorno escluso come da protocollo ESH 2023."
            bpLines += "Categoria (soglie domiciliari ESC 2024): ${bp.category.label}" + if (bp.provisional) " — provvisoria: protocollo incompleto (servono ≥ 3 giorni e ≥ 12 misure)." else "."
            bp.morning?.let { (s, d) -> bpLines += "Mattino ${f(s)}/${f(d)} mmHg" + (bp.evening?.let { (s2, d2) -> " · sera ${f(s2)}/${f(d2)} mmHg" } ?: "") }
            bp.interArm?.let { a -> bpLines += "Differenza sistolica media tra le braccia: ${f(a)} mmHg" + (bp.higherArm?.let { h -> " (più alta a $h)" } ?: "") + "." }
            bpAll.takeLast(14).reversed().forEach { r ->
                bpLines += "${r.time.format(java.time.format.DateTimeFormatter.ofPattern("d MMM HH:mm", java.util.Locale.ITALIAN))}  ${r.sys}/${r.dia} mmHg" +
                    (r.pulse?.let { p -> " · FC $p" } ?: "") + (if (r.arm.isNotBlank()) " · braccio ${r.arm}" else "") + (if (r.source.isNotEmpty()) " · ${r.source}" else "")
            }
        }
        sections += DoctorReport.Section("Pressione arteriosa", bpLines)
        // ECG
        val ecg = ecgRecords.filter { r -> r.time.toLocalDate().isAfter(today.minusYears(1)) }
        sections += DoctorReport.Section("ECG a una derivazione (app ECG Google Health / Fitbit)",
            if (ecg.isEmpty()) listOf("Nessun ECG in archivio negli ultimi 12 mesi.")
            else ecg.map { r -> "${r.time.format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy HH:mm", java.util.Locale.ITALIAN))}  ${r.result.label}" + (r.heartRate?.let { h -> " · $h bpm" } ?: "") + (if (r.parsed) "" else " (risultato indicato dall'utente)") } +
                "I PDF originali sono disponibili nell'app e si possono condividere a parte.")
        // Esami
        val last = panels.maxByOrNull { p -> p.date }
        val labLines = mutableListOf<String>()
        if (last == null) labLines += "Nessun referto in archivio."
        else {
            labLines += "Prelievo del ${last.date.format(dfm)}" + (if (last.lab.isNotBlank()) " · ${last.lab}" else "") + ":"
            last.values.entries.sortedBy { e -> Analytes.get(e.key)?.name ?: e.key }.forEach { (k, v) ->
                val a = Analytes.get(k)
                labLines += "${a?.name ?: k}: ${if (v.belowLimit) "<" else ""}${f(v.value, a?.decimals ?: 1)} ${a?.units?.firstOrNull()?.label ?: ""}"
            }
            phenoSeries.lastOrNull()?.let { ph -> labLines += "Età biologica stimata (PhenoAge, Levine 2018): ${f(ph.result.phenoAge, 1)} anni, età anagrafica ${f(ph.age, 1)} (stima statistica, non diagnostica)." }
        }
        sections += DoctorReport.Section("Esami del sangue", labLines)
        // Andamenti
        fun mean(m: Metric, from: Long, to: Long) = wearable[m].orEmpty().filter { pt -> pt.date.isAfter(today.minusDays(from)) && !pt.date.isAfter(today.minusDays(to)) }
            .map { pt -> pt.value }.takeIf { l -> l.size >= 5 }?.average()
        val tr = mutableListOf<String>()
        mean(Metric.RHR, 30, 0)?.let { v -> tr += "FC a riposo: ${f(v, 1)} bpm (media 30 giorni)" + (mean(Metric.RHR, 90, 30)?.let { o -> ", nei 60 giorni prima ${f(o, 1)} bpm" } ?: "") + "." }
        mean(Metric.HRV, 30, 0)?.let { v -> tr += "HRV (RMSSD notturna): ${f(v)} ms (media 30 giorni)" + (mean(Metric.HRV, 90, 30)?.let { o -> ", prima ${f(o)} ms" } ?: "") + "." }
        sleepNights.filter { n -> n.date.isAfter(today.minusDays(30)) }.takeIf { l -> l.size >= 5 }?.let { l ->
            val m = l.map { n -> n.totalSleepMin }.average().toInt(); tr += "Sonno: ${m / 60} h ${"%02d".format(m % 60)} a notte (media 30 giorni, ${l.size} notti)." }
        mean(Metric.STEPS, 30, 0)?.let { v -> tr += "Passi: ${String.format(loc, "%,.0f", v)} al giorno (media 30 giorni)." }
        dayActivities.filter { d -> d.date.isAfter(today.minusDays(28)) }.takeIf { l -> l.size >= 14 }?.let { l -> tr += "Minuti attivi (OMS, vigorosi ×2): ${l.sumOf { d -> d.activeMinutes } * 7 / l.size} a settimana." }
        (profile.vo2Manual ?: mean(Metric.VO2, 30, 0))?.let { v -> tr += "VO₂max: ${f(v, 1)} mL/kg/min" + (if (profile.vo2Manual != null) " (misurato)." else " (stima dell'orologio).") }
        wearable[Metric.WEIGHT].orEmpty().let { w ->
            w.lastOrNull()?.let { l -> tr += "Peso: ${f(l.value, 1)} kg il ${l.date.format(dfm)}" + (w.firstOrNull { pt -> pt.date.isAfter(today.minusDays(90)) }?.takeIf { fst -> fst.date != l.date }?.let { fst -> ", ${String.format(loc, "%+.1f", l.value - fst.value)} kg in 90 giorni" } ?: "") + "." }
        }
        sections += DoctorReport.Section("Andamenti dall'orologio", tr.ifEmpty { listOf("Dati dell'orologio non disponibili.") })
        sections += DoctorReport.Section("Note", listOf(
            "Valori misurati a domicilio e da dispositivi indossabili di consumo (non dispositivi medici, salvo l'ECG se indicato dal produttore); le stime (età biologica, VO₂max dell'orologio) hanno un'incertezza di alcune unità.",
            "App di origine dei dati (Connessione Salute): " + ((syncStatus?.origins.orEmpty() + hrOriginsSeen.keys.map { k -> health.originLabel(k) }).distinct().ifEmpty { listOf("non rilevate") }.joinToString(", ")) + ".",
            "Metodi e fonti: documento METHODS di BioEtà.",
        ))
        val age = profile.ageAt(today)?.let { a -> "${a.toInt()} anni" } ?: "età non indicata"
        val data = DoctorReport.Data(profile.name.ifBlank { "Paziente" }, "$age · ${if (profile.sex == Sex.M) "uomo" else "donna"}", today, sections)
        return withContext(Dispatchers.IO) { DoctorReport.write(getApplication(), data) }
    }

    // ---------------- Home personalizzabile e cielo (idee da Sonar) ----------------

    var homeOrder by mutableStateOf(
        (settings.getString("home_order", null)?.split(",")?.filter { k -> k in HOME_SECTIONS } ?: emptyList())
            .let { l -> l + HOME_SECTIONS.keys.filter { k -> k !in l } },
    )
        private set
    var homeHidden by mutableStateOf(settings.getStringSet("home_hidden", emptySet())!!.toSet())
        private set

    fun setHomeSectionVisible(k: String, on: Boolean) {
        homeHidden = if (on) homeHidden - k else homeHidden + k
        settings.edit().putStringSet("home_hidden", homeHidden).apply()
    }

    fun moveHomeSection(k: String, d: Int) {
        val l = homeOrder.toMutableList(); val i = l.indexOf(k); val j = i + d
        if (i < 0 || j !in l.indices) return
        l[i] = l[j]; l[j] = k
        homeOrder = l
        settings.edit().putString("home_order", l.joinToString(",")).apply()
    }

    fun resetHomeLayout() {
        homeOrder = HOME_SECTIONS.keys.toList(); homeHidden = emptySet()
        settings.edit().remove("home_order").remove("home_hidden").apply()
    }

    /** Sfondo «cielo» che cambia con l'ora del giorno (come gli sfondi di Sonar). */
    var skyOn by mutableStateOf(settings.getBoolean("sky", true))
        private set

    fun enableSky(on: Boolean) { skyOn = on; settings.edit().putBoolean("sky", on).apply() }

    /** Colori dal telefono (Material You). Predefinito: palette pastello di BioEtà. */
    var dynamicColor by mutableStateOf(settings.getBoolean("dynamic_color", false))
        private set

    fun enableDynamicColor(on: Boolean) { dynamicColor = on; settings.edit().putBoolean("dynamic_color", on).apply() }

    fun selectTheme(m: it.cinocinorob.bioeta.ui.ThemeMode) {
        themeMode = m
        settings.edit().putString("theme_v2", m.name).apply()
    }

    var assistantMode by mutableStateOf(settings.getString("assistant_mode", "free") ?: "free")
        private set
    var pastedReport by mutableStateOf<CitationCheck.Report?>(null)
        private set
    var checkingPaste by mutableStateOf(false)
        private set

    fun selectAssistantMode(m: String) {
        assistantMode = m
        settings.edit().putString("assistant_mode", m).apply()
    }

    fun freePrompt(question: String): String = Prompt.forClaudeApp(assistantContext(), question)

    fun checkPastedAnswer(text: String) {
        if (text.isBlank()) return
        checkingPaste = true
        viewModelScope.launch {
            pastedReport = withContext(Dispatchers.IO) { CitationCheck.checkPasted(text) }
            checkingPaste = false
        }
    }

    fun clearPasted() { pastedReport = null }

    fun saveApiKey(k: String) {
        apiKey = k.trim()
        secrets.edit().putString("api_key", apiKey).apply()
    }

    fun selectModel(m: String) {
        model = m
        settings.edit().putString("model", m).apply()
    }

    fun acceptDisclaimer() {
        disclaimerAccepted = true
        settings.edit().putBoolean("disclaimer_v1", true).apply()
    }

    fun clearChat() { chat = emptyList() }

    fun ask(question: String) {
        val q = question.trim()
        if (q.isEmpty() || thinking || apiKey.isBlank()) return
        val ctx = assistantContext()
        // Solo coppie domanda/risposta complete, per mantenere l'alternanza user/assistant
        val prior = chat.zipWithNext().filter { (u, a) -> u.fromUser && !a.fromUser && !a.isError }
            .flatMap { listOf(it.first, it.second) }
        chat = chat + ChatMsg(true, q)
        thinking = true
        thinkingStep = "Analisi della domanda…"
        viewModelScope.launch {
            try {
                val history = buildList {
                    // Il contesto con i dati viene anteposto alla prima domanda della conversazione
                    prior.forEachIndexed { i, m ->
                        val t = if (i == 0 && m.fromUser) ctx + "\nDOMANDA: " + m.text else m.text
                        add((if (m.fromUser) "user" else "assistant") to t)
                    }
                    add("user" to (if (prior.isEmpty()) ctx + "\nDOMANDA: " + q else q))
                }
                val answer = withContext(Dispatchers.IO) {
                    Claude(apiKey, model).ask(Prompt.SYSTEM, history) { step ->
                        thinkingStep = when (step) {
                            is Claude.Step.Searching -> "Ricerca su PubMed: ${step.query}"
                            is Claude.Step.Reading -> "Lettura abstract PMID ${step.pmid}"
                        }
                    }
                }
                thinkingStep = "Verifica delle citazioni su PubMed…"
                val report = withContext(Dispatchers.IO) { CitationCheck.check(answer.text, answer.consulted) }
                val (pin, pout) = if (model.contains("opus")) 4.0 to 20.0 else 2.0 to 10.0
                val usd = answer.inputTokens / 1e6 * pin + answer.outputTokens / 1e6 * pout
                chat = chat + ChatMsg(
                    false, answer.text, report,
                    cost = String.format(java.util.Locale.ITALY, "%,d token · ≈ %.3f $", answer.inputTokens + answer.outputTokens, usd),
                )
            } catch (e: Exception) {
                chat = chat + ChatMsg(false, e.message ?: "Errore di rete", isError = true)
            } finally {
                thinking = false
                thinkingStep = null
            }
        }
    }


    // ---------------- Sonno e Prontezza ----------------

    var sleepNights by mutableStateOf<List<SleepNight>>(snapshot.nights)
        private set
    var exercises by mutableStateOf<List<ExerciseLoad>>(snapshot.exercises)
        private set

    val missingRecoveryPermissions: Boolean
        get() = hcAvailable && hasAnyHealthPermission && health.permissions.any { it !in granted && it != HealthRepo.HISTORY_PERMISSION }

    private val scoringInputs: ScoringInputs
        get() = ScoringInputs(wearable, sleepNights, exercises, dayLoads, profile)

    fun sleepFor(date: java.time.LocalDate): Pair<SleepNight, ScoreResult>? = Scoring.sleepFor(date, scoringInputs)

    fun scoresFor(date: java.time.LocalDate): DayScores = Scoring.scoresFor(date, scoringInputs)

    // Cache: ricalcola solo quando cambiano i dati di ingresso
    private var cacheKey: List<Any?>? = null
    private var cacheHistory: List<DayScores> = emptyList()

    /** Ultimi 60 giorni di punteggi, dal più vecchio (per il confronto con la propria storia). */
    val scoreHistory60: List<DayScores>
        get() {
            val key = listOf(sleepNights, exercises, wearable, dayLoads, profile, java.time.LocalDate.now())
            if (key != cacheKey) {
                cacheHistory = Scoring.history(java.time.LocalDate.now(), 60, scoringInputs)
                cacheKey = key
            }
            return cacheHistory
        }

    /** Ultimi 14 giorni, dal più vecchio. */
    val recoveryHistory: List<DayScores> get() = scoreHistory60.takeLast(14)

    /** Rango del sonno di stanotte tra le notti dei 60 giorni precedenti (null con meno di 14 notti). */
    val sleepPercentile: Int?
        get() = today.sleep?.score?.let { s -> Personal.percentile(s, scoreHistory60.dropLast(1).mapNotNull { it.sleep?.score }) }

    val readinessPercentile: Int?
        get() = today.readiness.score?.let { s -> Personal.percentile(s, scoreHistory60.dropLast(1).mapNotNull { it.readiness.score }) }

    val today: DayScores get() = recoveryHistory.last()



    // ---------------- Funzioni aggiuntive (orario sonno, parametri vitali, andamento carico, settimana) ----------------

    val bedtimeGuide: BedtimeGuide?
        get() = Bedtime.guide(sleepNights, java.time.LocalDate.now(), profile.ageAt(java.time.LocalDate.now()))

    // ---------------- Radar malessere e parametri vitali notturni ----------------

    private var radarKey: List<Any?>? = null
    private var radarCache: RadarResult? = null

    /** Segni precoci di malessere dalla notte (vedi science/Radar.kt per metodo e limiti). */
    val radar: RadarResult
        get() {
            val today = java.time.LocalDate.now()
            val key = listOf(wearable, sleepNights, dayLoads, journal, today)
            radarCache?.let { if (key == radarKey) return it }
            fun s(m: Metric) = wearable[m].orEmpty().map { DailyValue(it.date, it.value) }
            val series = linkedMapOf(
                Signals.RHR to s(Metric.RHR),
                Signals.SLEEP_HR to sleepNights.mapNotNull { n -> n.avgHr?.let { DailyValue(n.date, it) } },
                Signals.HRV to s(Metric.HRV),
                Signals.RESP to s(Metric.RESP),
                Signals.SPO2 to s(Metric.SPO2),
                Signals.TEMP to s(Metric.SKIN_TEMP),
            ).filterValues { it.isNotEmpty() }
            val r = IllnessRadar.assess(
                series, today,
                loads = dayLoads.filter { it.coveredMinutes > 0 }.map { DailyValue(it.date, it.load) },
                eveningTags = journalFor(today.minusDays(1)).tags,
            )
            radarKey = key; radarCache = r
            return r
        }

    /** Parametri vitali della notte rispetto al proprio intervallo abituale (stessa valutazione del radar). */
    val vitals: VitalsReport
        get() {
            val r = radar
            val list = r.signals.map { e ->
                val st = when {
                    e.value == null -> VitalState.NO_DATA
                    e.z == null -> VitalState.IN_RANGE
                    e.z >= 2.0 -> VitalState.HIGH
                    e.z <= -2.0 -> VitalState.LOW
                    else -> VitalState.IN_RANGE
                }
                Vital(e.spec.label, e.spec.unit, e.value, e.low, e.high, st, e.spec.decimals)
            }
            val n = r.signals.count { it.outOfRange }
            return VitalsReport(list, n, if (r.level == RadarLevel.CALIBRATING) r.detail else r.detail)
        }

    // ---------------- Registro dei punteggi: ogni cambiamento di un giorno passato ha un motivo ----------------

    private val ledgerStore = LedgerStore(app)
    var scoreChanges by mutableStateOf(ledgerStore.load().changes)
        private set

    private fun dayInputs(d: java.time.LocalDate): DayInputs {
        fun w(m: Metric) = wearable[m].orEmpty().lastOrNull { it.date == d }?.value
        val z = zoneId()
        return DayInputs(
            sleepMin = sleepNights.firstOrNull { it.date == d }?.totalSleepMin?.let { kotlin.math.round(it).toInt() },
            hrv = w(Metric.HRV)?.let { kotlin.math.round(it).toInt() },
            rhr = w(Metric.RHR)?.let { kotlin.math.round(it).toInt() },
            resp10 = w(Metric.RESP)?.let { kotlin.math.round(it * 10).toInt() },
            workouts = displaySessions.count { it.start.atZone(z).toLocalDate() == d },
            load = dayLoads.firstOrNull { it.date == d && it.coveredMinutes > 0 }?.load?.let { kotlin.math.round(it).toInt() },
        )
    }

    private suspend fun updateLedger() {
        val today = java.time.LocalDate.now()
        val now = java.time.Instant.now()
        val fresh = scoreHistory60.filter { it.date.isAfter(today.minusDays(30)) }.map { d ->
            LedgerEntry(d.date, d.sleep?.score, d.readiness.score, dayInputs(d.date), final = d.date.isBefore(today))
        }
        val st = withContext(Dispatchers.IO) { ledgerStore.load() }
        val found = Ledger.diff(st.entries, fresh, today, now)
        val changes = (found + st.changes).filter { it.at.isAfter(now.minus(java.time.Duration.ofDays(14))) }.take(40)
        withContext(Dispatchers.IO) { ledgerStore.save(LedgerStore.State(fresh.associateBy { it.date }, changes)) }
        scoreChanges = changes
    }

    /** Cambiamenti segnalati nelle ultime 24 ore (mostrati in Home). */
    val recentChanges: List<ScoreChange>
        get() = scoreChanges.filter { it.at.isAfter(java.time.Instant.now().minus(java.time.Duration.ofHours(24))) }

    // ---------------- Umore: andamento e associazioni ----------------

    val moodPoints: List<MoodPoint>
        get() = journal.mapNotNull { e -> e.mood?.let { MoodPoint(e.date, it.toDouble()) } }.sortedBy { it.date }

    /** Associazioni tra umore del giorno e dati dell'orologio (solo con ≥ 14 coppie; vedi science/MoodTrend.kt). */
    val moodAssociations: List<Pair<String, MoodAssoc?>>
        get() {
            val mood = moodPoints.associate { it.date to it.value }
            fun pairs(x: Map<java.time.LocalDate, Double>, lagDays: Long = 0) =
                mood.mapNotNull { (d, m) -> x[d.minusDays(lagDays)]?.let { it to m } }
            val sleep = sleepNights.associate { it.date to it.totalSleepMin / 60.0 }
            val hrv = wearable[Metric.HRV].orEmpty().associate { it.date to it.value }
            val rec = scoreHistory60.mapNotNull { d -> d.readiness.score?.let { d.date to it.toDouble() } }.toMap()
            val active = dayActivities.associate { it.date to it.activeMinutes.toDouble() }
            return listOf(
                "Ore di sonno (notte prima)" to MoodTrend.assoc("sonno", pairs(sleep)),
                "HRV del mattino" to MoodTrend.assoc("hrv", pairs(hrv)),
                "Recupero" to MoodTrend.assoc("recupero", pairs(rec)),
                "Minuti attivi del giorno prima" to MoodTrend.assoc("attivi", pairs(active, 1)),
            )
        }

    /** Giorni con umore e almeno uno dei dati dell'orologio (per dire quanto manca alle associazioni). */
    val moodPairedDays: Int
        get() {
            val nights = sleepNights.map { it.date }.toSet()
            return moodPoints.count { it.date in nights }
        }

    // ---------------- Fatica percepita (session-RPE) ----------------

    var rpe by mutableStateOf<Map<String, Int>>(emptyMap())
        private set

    fun setRpe(id: String, value: Int) {
        rpe = rpe + (id to value)
        val snap = rpe
        viewModelScope.launch(Dispatchers.IO) { workoutStore.saveRpe(snap) }
    }

    /** Allenamento concluso nelle ultime 36 ore (≥ 10 min) ancora da votare. */
    val pendingRpe: Session?
        get() {
            val now = java.time.Instant.now()
            return displaySessions.firstOrNull { s ->
                s.end.isBefore(now) && s.end.isAfter(now.minus(java.time.Duration.ofHours(36))) && s.minutes >= 10 && s.id !in rpe
            }
        }

    val rpeSummary: SessionRpe.Summary?
        get() {
            val z = zoneId()
            val rated = displaySessions.mapNotNull { s ->
                rpe[s.id]?.takeIf { it >= 0 }?.let { SessionRpe.Rated(s.start.atZone(z).toLocalDate(), it, s.minutes) }
            }
            return if (rated.isEmpty()) null else SessionRpe.summary(rated, java.time.LocalDate.now(z))
        }

    val loadTrend: LoadTrend get() = LoadTrendCalc.compute(dayLoads, java.time.LocalDate.now())

    val weekStats: List<WeekStat>
        get() {
            val today = java.time.LocalDate.now()
            val h = recoveryHistory
            val thisW = h.filter { it.date.isAfter(today.minusDays(7)) }
            val lastW = h.filter { !it.date.isAfter(today.minusDays(7)) }
            fun nightsIn(a: Long, b: Long) = sleepNights.filter { it.date.isAfter(today.minusDays(b)) && !it.date.isAfter(today.minusDays(a)) }
            fun stepsIn(a: Long, b: Long) = wearable[Metric.STEPS].orEmpty().filter { it.date.isAfter(today.minusDays(b)) && !it.date.isAfter(today.minusDays(a)) }.map { it.value }
            fun loadsIn(a: Long, b: Long) = dayLoads.filter { it.date.isAfter(today.minusDays(b)) && !it.date.isAfter(today.minusDays(a)) }
            return listOf(
                WeekStat("Recupero medio", WeekSummary.avg(thisW.mapNotNull { it.readiness.score?.toDouble() }), WeekSummary.avg(lastW.mapNotNull { it.readiness.score?.toDouble() }), "", 0, true),
                WeekStat("Punteggio sonno", WeekSummary.avg(thisW.mapNotNull { it.sleep?.score?.toDouble() }), WeekSummary.avg(lastW.mapNotNull { it.sleep?.score?.toDouble() }), "", 0, true),
                WeekStat("Sonno per notte", WeekSummary.avg(nightsIn(0, 7).map { it.totalSleepMin / 60 }), WeekSummary.avg(nightsIn(7, 14).map { it.totalSleepMin / 60 }), "h", 1, null),
                WeekStat("Passi al giorno", WeekSummary.avg(stepsIn(1, 8)), WeekSummary.avg(stepsIn(8, 15)), "", 0, true),
                WeekStat("Minuti attivi", loadsIn(0, 7).takeIf { it.isNotEmpty() }?.sumOf { it.activeMinutes }?.toDouble(), loadsIn(7, 14).takeIf { it.isNotEmpty() }?.sumOf { it.activeMinutes }?.toDouble(), "min", 0, true),
            )
        }

    // ---------------- Pressione arteriosa ----------------

    var bpReadings by mutableStateOf(store.loadBp())
        private set

    fun addBp(r: BpReading) {
        bpReadings = (bpReadings.filter { it.id != r.id } + r).sortedBy { it.time }
        store.saveBp(bpReadings)
        autoBackupNow()
    }

    fun deleteBp(id: String) {
        bpReadings = bpReadings.filter { it.id != id }
        store.saveBp(bpReadings)
        autoBackupNow()
    }

    /** Misure lette da Connessione Salute (es. bracciali Omron, Withings): sola lettura, non salvate in locale. */
    var bpFromHealth by mutableStateOf<List<BpReading>>(emptyList())
        private set

    /** Tutte le misure: inserite a mano + da Connessione Salute, senza doppioni (stesso minuto e stessi valori). */
    val bpAll: List<BpReading>
        get() = (bpReadings + bpFromHealth).distinctBy { Triple(it.time.withSecond(0).withNano(0), it.sys, it.dia) }.sortedBy { it.time }

    private suspend fun refreshBp() {
        health.readBloodPressure(365)?.let { bpFromHealth = it }
    }

    val bpSummary: BpSummary? get() = BloodPressure.summarize(bpAll)


    // ---------------- Fitness ----------------

    var todayActivity by mutableStateOf<HealthRepo.TodayActivity?>(snapshot.today.takeIf { snapshot.todayDate == java.time.LocalDate.now() })
        private set
    private val workoutStore = WorkoutStore(app)
    init { rpe = workoutStore.loadRpe() }
    private val storedWorkouts = workoutStore.load()

    /** Allenamenti importati (archivio locale idempotente, vedi WorkoutStore). */
    var sessions by mutableStateOf(storedWorkouts.first)
        private set
    var syncStatus by mutableStateOf(storedWorkouts.second)
        private set
    var syncing by mutableStateOf(false)
        private set
    /** Statistiche cardiache per allenamento (id → stats), calcolate dalla FC. */
    var workoutStats by mutableStateOf<Map<String, WorkoutStats>>(emptyMap())
        private set

    /** Allenamenti senza doppioni tra app diverse, dal più recente. */
    val displaySessions: List<Session> get() = ActivityEngine.dedupe(sessions)

    /** Ultimi 35 giorni di attività (minuti attivi misurati/stimati, carico cardiaco), dal più vecchio. */
    private val initialDays = workoutStore.loadDays()?.takeIf { it.version == ACTIVITY_ALGO_VERSION }
    var dayActivities by mutableStateOf(initialDays?.days ?: emptyList())
        private set

    /**
     * FC a riposo di riferimento per carico e minuti attivi, stabilizzata: resta quella usata per lo storico
     * finché la media dei 30 giorni non si sposta di almeno 2 bpm. Così oggi e i giorni in cache sono calcolati
     * con lo stesso riferimento e i valori passati non cambiano a ogni apertura per spostamenti di decimi di bpm.
     */
    private var activityRest: Double? = initialDays?.rest
    private fun stableRest(): Double {
        val cur = restHrRef
        val prev = activityRest
        val r = if (prev != null && kotlin.math.abs(prev - cur) < 2.0) prev else cur
        activityRest = r
        return r
    }
    val dayLoads: List<DayLoad> get() = dayActivities.map { it.toDayLoad() }
    val todayDayActivity: DayActivity? get() = dayActivities.lastOrNull { it.date == java.time.LocalDate.now() }

    var fitnessLoading by mutableStateOf(false)
        private set

    /** FC a riposo di riferimento per la riserva cardiaca: media 30 gg, altrimenti FC notturna, altrimenti 60. */
    val restHrRef: Double
        get() {
            val today = java.time.LocalDate.now()
            val rhr = wearable[Metric.RHR].orEmpty().filter { it.date.isAfter(today.minusDays(30)) }.map { it.value }
            if (rhr.size >= 5) return rhr.average()
            val night = sleepNights.mapNotNull { it.minHr }.takeLast(14)
            return if (night.size >= 5) night.average() else 60.0
        }

    /**
     * Sincronizzazione degli allenamenti (idempotente): legge 90 giorni (30 senza permesso storico)
     * e sostituisce in archivio il contenuto della stessa finestra.
     */
    suspend fun syncSessions() {
        syncing = true
        try {
            val r = health.readSessions(90)
            if (!r.permitted) {
                syncStatus = syncStatus.copy(state = SyncState.NO_PERMISSION, lastSync = java.time.Instant.now(), errors = listOf("Permesso «Allenamenti» non concesso in Connessione Salute."))
            } else if (r.error != null) {
                // In caso di errore l'archivio NON viene toccato: niente perdita di allenamenti già importati
                syncStatus = syncStatus.copy(state = SyncState.ERROR, lastSync = java.time.Instant.now(), errors = listOf(r.error))
            } else {
                sessions = WorkoutStore.merge(sessions, r.sessions, r.from, r.to)
                val inWindow = sessions.filter { !it.start.isBefore(r.from) }
                val deduped = ActivityEngine.dedupe(inWindow)
                syncStatus = SyncStatus(
                    state = SyncState.OK, lastSync = java.time.Instant.now(), windowDays = r.days,
                    sessionsInWindow = deduped.size, duplicatesRemoved = inWindow.size - deduped.size,
                    origins = inWindow.map { health.originLabel(it.origin) }.distinct(),
                )
            }
            withContext(Dispatchers.IO) { workoutStore.save(sessions, syncStatus) }
        } finally {
            syncing = false
        }
    }

    /** Sincronizzazione manuale completa (allenamenti + tutti i dati). */
    fun syncNow() = refreshHealth(force = true)

    private fun zoneId() = java.time.ZoneId.systemDefault()

    /** Fonte della FC per minuti attivi e carico (nome del pacchetto); null = scelta automatica. */
    var hrSourcePref by mutableStateOf(settings.getString("hr_source", null))
        private set

    /** Fonti di FC trovate nell'ultima lettura: pacchetto → minuti di FC usati da quella fonte. */
    var hrOriginsSeen by mutableStateOf<Map<String, Int>>(emptyMap())
        private set

    /** true se nell'ultimo aggiornamento almeno un giorno non è stato letto (si mostra il valore precedente). */
    var activityReadFailed by mutableStateOf(false)
        private set

    fun setHrSource(pkg: String?) {
        hrSourcePref = pkg
        settings.edit().apply { if (pkg == null) remove("hr_source") else putString("hr_source", pkg) }.apply()
        viewModelScope.launch { quietly { refreshFitness() } }
    }

    /** Dati grezzi di un intervallo di giorni; null = lettura non riuscita. */
    private class RawRange(val hr: List<HrSample>?, val steps: List<it.cinocinorob.bioeta.science.StepChunk>?) {
        val ok get() = hr != null && steps != null
    }

    /** Una lettura per FC e una per i passi su tutto l'intervallo (con 10 min di margine per interpolare). */
    private suspend fun readRange(from: java.time.LocalDate, to: java.time.LocalDate): RawRange {
        val zone = zoneId()
        val a = from.atStartOfDay(zone).toInstant(); val b = to.plusDays(1).atStartOfDay(zone).toInstant()
        val hr = health.heartRateOrNull(a.minusSeconds(600), b.plusSeconds(600))
        val steps = if (hr == null) null else health.stepChunksOrNull(a, b)
        return RawRange(hr, steps)
    }

    /** Calcolo di un giorno dai dati grezzi già letti. Restituisce anche i minuti per fonte. */
    private fun computeFromRaw(d: java.time.LocalDate, raw: RawRange, rest: Double, now: Long): Pair<DayActivity, Map<String, Int>> {
        val zone = zoneId()
        val a = d.atStartOfDay(zone).toInstant().minusSeconds(600); val b = d.plusDays(1).atStartOfDay(zone).toInstant().plusSeconds(600)
        val series = ActivityEngine.reconcile(raw.hr.orEmpty().filter { it.time >= a && it.time < b }, hrSourcePref)
        val cad = ActivityEngine.cadenceByMinute(raw.steps.orEmpty().filter { it.end.isAfter(a) && it.start.isBefore(b) })
        val age = profile.ageAt(java.time.LocalDate.now()) ?: 40.0
        val day = ActivityEngine.day(d, zone, series.byMinute, displaySessions, rest, age, profile.sex == Sex.M, cad, series.primary, now)
        return day to series.minutesByOrigin
    }

    /** Solo oggi: per mostrare subito minuti attivi e carico di oggi nella fase veloce. */
    private suspend fun refreshToday() {
        val today = java.time.LocalDate.now(zoneId())
        val raw = readRange(today, today)
        if (!raw.ok) {
            // Lettura non riuscita: si tiene il valore già mostrato (segnato come non aggiornato), mai zero
            activityReadFailed = true
            dayActivities = dayActivities.map { if (it.date == today) it.copy(stale = true) else it }
            return
        }
        val rest = stableRest()
        val (day, origins) = withContext(Dispatchers.Default) { computeFromRaw(today, raw, rest, java.time.Instant.now().epochSecond) }
        if (origins.isNotEmpty()) hrOriginsSeen = (hrOriginsSeen.keys + origins.keys).associateWith { maxOf(hrOriginsSeen[it] ?: 0, origins[it] ?: 0) }
        dayActivities = (dayActivities.filter { it.date != today } + day).sortedBy { it.date }
    }

    /**
     * Storico dei minuti attivi e del carico ([ACTIVITY_DAYS] giorni).
     * - Riuso della cache solo per giorni calcolati DOPO la loro fine (+6 h per la sincronizzazione
     *   dell'orologio; +48 h se l'orologio era poco indossato): prima un giorno calcolato a metà giornata
     *   poteva restare in cache per sempre senza i minuti del pomeriggio.
     * - Letture a blocchi di 7 giorni (una per FC e una per i passi) invece di due per giorno: molte meno
     *   richieste a Connessione Salute, che oltre un certo numero di richieste le rifiuta per un po'.
     * - Se un blocco non si legge, quei giorni mantengono il valore precedente (segnato come non aggiornato)
     *   invece di diventare zero.
     */
    private suspend fun refreshFitness() {
        todayActivity = runCatching { health.todayActivity() }.getOrNull() ?: todayActivity
        runCatching { health.hourlyStepsHistory(56) }.getOrNull()?.let { h -> if (h.isNotEmpty()) hourlyHistory = h }
        val age = profile.ageAt(java.time.LocalDate.now()) ?: 40.0
        fitnessLoading = true
        try {
            val rest = stableRest()
            val zone = zoneId()
            val cache = withContext(Dispatchers.IO) { workoutStore.loadDays() }
            val valid = cache != null && cache.version == ACTIVITY_ALGO_VERSION && kotlin.math.abs(cache.rest - rest) < 2.0 &&
                kotlin.math.abs(cache.age - age) < 1.0 && cache.hrSource == hrSourcePref
            val reuse = if (valid) cache!!.days.associateBy { it.date } else emptyMap()
            val previous = (cache?.days.orEmpty() + dayActivities).associateBy { it.date }
            val today = java.time.LocalDate.now(zone)
            val sessionDays = displaySessions.flatMap { s ->
                val a = s.start.atZone(zone).toLocalDate(); val b = s.end.atZone(zone).toLocalDate()
                generateSequence(a) { it.plusDays(1) }.takeWhile { !it.isAfter(b) }.toList()
            }.toSet()
            // Un allenamento sincronizzato in ritardo deve comparire: i giorni con allenamenti si ricalcolano sempre
            fun reusable(d: java.time.LocalDate, c: DayActivity) = ActivityEngine.cacheReusable(c, zone, d in sessionDays)
            val days = (ACTIVITY_DAYS - 1 downTo 0).map { today.minusDays(it.toLong()) }
            val need = days.filter { d -> reuse[d]?.let { !reusable(d, it) } ?: true }
            val blocks = mutableListOf<MutableList<java.time.LocalDate>>()
            for (d in need) {
                val last = blocks.lastOrNull()
                if (last != null && last.last().plusDays(1) == d && last.size < 7) last += d else blocks += mutableListOf(d)
            }
            val computed = HashMap<java.time.LocalDate, DayActivity>()
            val origins = HashMap<String, Int>()
            val recentSamples = mutableListOf<HrSample>()
            val readDays = HashSet<java.time.LocalDate>()
            val since = java.time.Instant.now().minus(java.time.Duration.ofDays(14))
            val recentSessions = displaySessions.filter { it.start.isAfter(since) }
            var failed = false
            val now = java.time.Instant.now().epochSecond
            for (blk in blocks) {
                val raw = readRange(blk.first(), blk.last())
                if (!raw.ok) { failed = true; continue }
                withContext(Dispatchers.Default) {
                    for (d in blk) {
                        val (day, o) = computeFromRaw(d, raw, rest, now)
                        computed[d] = day; readDays += d
                        o.forEach { (k, v) -> origins.merge(k, v, Int::plus) }
                    }
                    recentSamples += raw.hr.orEmpty().filter { smp ->
                        recentSessions.any { s -> !smp.time.isBefore(s.start.minusSeconds(300)) && smp.time.isBefore(s.end.plusSeconds(300)) }
                    }
                }
            }
            val out = days.mapNotNull { d -> computed[d] ?: reuse[d]?.takeIf { reusable(d, it) } ?: previous[d]?.copy(stale = true) }
            dayActivities = out
            activityReadFailed = failed
            if (origins.isNotEmpty()) hrOriginsSeen = origins
            withContext(Dispatchers.IO) { workoutStore.saveDays(rest, age, out, hrSourcePref) }
            refreshWorkoutStats(recentSessions, recentSamples, readDays)
        } finally {
            fitnessLoading = false
        }
    }

    /**
     * FC media/massima, copertura, zone e carico degli allenamenti degli ultimi 14 giorni, dai campioni già
     * letti per lo storico (nessuna lettura in più). Allenamenti di giorni non letti: statistiche precedenti.
     */
    private fun refreshWorkoutStats(sessions: List<Session>, samples: List<HrSample>, readDays: Set<java.time.LocalDate>) {
        val age = profile.ageAt(java.time.LocalDate.now()) ?: 40.0
        val male = profile.sex == Sex.M
        val rest = stableRest()
        val maxHr = Fitness.hrMax(age)
        val zone = zoneId()
        val out = HashMap<String, WorkoutStats>()
        for (s in sessions) {
            if (s.start.atZone(zone).toLocalDate() !in readDays) { workoutStats[s.id]?.let { out[s.id] = it }; continue }
            val near = samples.filter { !it.time.isBefore(s.start.minusSeconds(300)) && it.time.isBefore(s.end.plusSeconds(300)) }
            val series = ActivityEngine.reconcile(near, hrSourcePref).byMinute
            val a = Math.floorDiv(s.start.epochSecond, 60L); val b = Math.floorDiv(s.end.epochSecond + 59, 60L)
            val inSession = series.filterKeys { it in a until b }
            val zones = Zone.entries.associateWith { 0 }.toMutableMap()
            var load = 0.0
            inSession.values.forEach { bpm ->
                val f = Fitness.hrr(bpm, rest, maxHr)
                val z = Fitness.zoneOf(f); zones[z] = zones.getValue(z) + 1
                if (f >= Zone.LIGHT.lo) load += Fitness.trimpMinute(f, male)
            }
            out[s.id] = WorkoutStats(
                avgHr = inSession.values.takeIf { it.isNotEmpty() }?.average(),
                maxHr = near.filter { it.time >= s.start && it.time <= s.end }.maxOfOrNull { it.bpm },
                hrCoverage = if (b > a) inSession.size.toDouble() / (b - a) else 0.0,
                load = if (inSession.isEmpty()) null else load, zoneMinutes = zones,
            )
        }
        workoutStats = out
    }

    val todayLoad: DayLoad? get() = dayLoads.lastOrNull { it.date == java.time.LocalDate.now() }

    val targetLoad: TargetLoad?
        get() = Fitness.target(dayLoads, java.time.LocalDate.now(), today.readiness.score, profile.sex == Sex.M)

    // ---------------- Diario ----------------

    var journal by mutableStateOf(store.loadJournal())
        private set

    fun journalFor(d: java.time.LocalDate): JournalEntry = journal.firstOrNull { it.date == d } ?: JournalEntry(d)

    fun saveJournal(e: JournalEntry) {
        journal = (journal.filter { it.date != e.date } + e).sortedBy { it.date }
        store.saveJournal(journal)
        autoBackupNow()
    }

    // ---------------- Diario in stile WHOOP: voci seguite, completamento, serie ----------------

    /** Voci del diario seguite (chiavi del catalogo o «custom:…»). */
    var journalTracked by mutableStateOf<List<String>>(
        settings.getString("journal_items", null)?.split("\u001F")?.filter { it.isNotBlank() } ?: JournalCatalog.ITEMS.filter { it.default }.map { it.key }
    )
        private set

    fun setTracked(key: String, on: Boolean) {
        journalTracked = if (on) (journalTracked + key).distinct() else journalTracked - key
        settings.edit().putString("journal_items", journalTracked.joinToString("\u001F")).apply()
    }

    fun addCustomItem(label: String) {
        val l = label.trim().take(40)
        if (l.isNotEmpty()) setTracked("custom:$l", true)
    }

    val trackedItems: List<JItem> get() = journalTracked.map { JournalCatalog.resolve(it) }

    /** Schermata di benvenuto (benessere, non dispositivo medico; privacy) vista e accettata. */
    var welcomeAccepted by mutableStateOf(settings.getBoolean("welcome_v1", false))
        private set

    fun acceptWelcome() {
        welcomeAccepted = true
        settings.edit().putBoolean("welcome_v1", true).apply()
    }

    /** Promemoria serale del diario (notifica solo se le risposte di oggi non sono complete). */
    var journalReminderOn by mutableStateOf(settings.getBoolean(it.cinocinorob.bioeta.data.JournalReminder.KEY_ON, false))
        private set
    var journalReminderMin by mutableIntStateOf(settings.getInt(it.cinocinorob.bioeta.data.JournalReminder.KEY_TIME, it.cinocinorob.bioeta.data.JournalReminder.DEFAULT_MIN))
        private set

    fun setJournalReminder(on: Boolean, minutes: Int = journalReminderMin) {
        journalReminderOn = on; journalReminderMin = minutes
        settings.edit().putBoolean(it.cinocinorob.bioeta.data.JournalReminder.KEY_ON, on).putInt(it.cinocinorob.bioeta.data.JournalReminder.KEY_TIME, minutes).apply()
        it.cinocinorob.bioeta.data.JournalReminder.schedule(getApplication())
    }

    /** Risposte date su quelle richieste per un giorno. */
    fun journalProgress(d: java.time.LocalDate): Pair<Int, Int> {
        val e = journalFor(d)
        return journalTracked.count { e.answer(it) != null } to journalTracked.size
    }

    /** Giorni consecutivi (fino a ieri, o oggi se completo) con almeno l'80% delle risposte. */
    val journalStreak: Int
        get() {
            fun done(d: java.time.LocalDate) = journalProgress(d).let { (a, n) -> n > 0 && a >= (n * 0.8) }
            var d = java.time.LocalDate.now()
            if (!done(d)) d = d.minusDays(1)
            var k = 0
            while (done(d) && k < 400) { k++; d = d.minusDays(1) }
            return k
        }

    // ---------------- Obiettivi e traguardi (gamification: vedi science/Gamification.kt) ----------------

    private val gameStore = GameStore(app)
    var gameOn by mutableStateOf(settings.getBoolean("game_on", true))
        private set
    var frozenWeeks by mutableStateOf(gameStore.loadWeeks())
        private set
    var badgeDates by mutableStateOf(gameStore.loadBadges())
        private set
    var bestStreakSaved by mutableStateOf(gameStore.bestStreak())
        private set
    var pauses by mutableStateOf(gameStore.loadPauses())
        private set

    /** Pausa in corso (malattia, infortunio, vacanza), se c'è. */
    val activePause: GamePause? get() = pauses.lastOrNull { it.active(java.time.LocalDate.now()) }

    fun startPause(reason: PauseReason, days: Int?) {
        val today = java.time.LocalDate.now()
        val keep = pauses.map { p -> if (p.active(today)) p.copy(to = today.minusDays(1)) else p }.filter { p -> p.days(today).isNotEmpty() }
        pauses = keep + GamePause(reason, today, days?.let { d -> today.plusDays(d - 1L) })
        gameStore.savePauses(pauses)
    }

    fun endPause() {
        val today = java.time.LocalDate.now()
        // la pausa finisce ieri: oggi torna un giorno normale
        pauses = pauses.map { p -> if (p.active(today)) p.copy(to = today.minusDays(1)) else p }.filter { p -> p.days(today).isNotEmpty() }
        gameStore.savePauses(pauses)
    }

    /**
     * Giorno di allerta per la salute: radar con segni marcati, pressione molto elevata (≥ 180/110) o un ECG con segni
     * di fibrillazione atriale negli ultimi 7 giorni. In questi giorni il gioco si nasconde e il giorno vale come pausa:
     * medaglie e punti accanto a un avviso medico mandano il messaggio sbagliato.
     */
    val healthAlert: String?
        get() {
            val today = java.time.LocalDate.now()
            return when {
                radar.level == RadarLevel.MAJOR -> "segni marcati di malessere stanotte"
                bpSummary?.category == BpCategory.SEVERE && bpSummary?.to?.isAfter(today.minusDays(7)) == true -> "pressione molto elevata"
                ecgRecords.any { r -> r.result == EcgResult.AFIB && r.time.toLocalDate().isAfter(today.minusDays(7)) } -> "un ECG con segni di fibrillazione atriale"
                else -> null
            }
        }

    /** Consiglio del giorno: Riposo, Leggero, Moderato, Intenso. */
    val todayEffort: Effort
        get() = DailyAdvice.effort(
            today.readiness.score, readinessPercentile, loadTrend.state == LoadTrendState.SPIKE,
            illness = radar.level == RadarLevel.MAJOR, paused = activePause != null,
        )

    // ---------------- Punteggio del giorno, momenti sedentari, mese, record, peso (idee da Wellness Project) ----------------

    /** Passi per ora degli ultimi 56 giorni (letti nella fase completa). */
    var hourlyHistory by mutableStateOf<Map<java.time.LocalDate, IntArray>>(emptyMap())
        private set

    /** Frazione dei riferimenti alimentari rispettati nell'ultimo giorno completo (entro 3 giorni). */
    private val fuelFraction: Double?
        get() {
            val n = nutrition ?: return null
            val today = java.time.LocalDate.now()
            val d = n.days.filter { x -> x.complete && x.date.isBefore(today) && !x.date.isBefore(today.minusDays(3)) }.maxByOrNull { x -> x.date } ?: return null
            val kg = wearable[Metric.WEIGHT]?.lastOrNull()?.value
            val checks = listOfNotNull(
                kg?.let { w -> d.protein >= 0.83 * w },
                d.fiber?.let { f -> f >= 25.0 },
                d.satFat?.let { s -> s * 9 < 0.10 * d.kcal },
                d.sodiumMg?.let { na -> na < 2000.0 },
            )
            return if (checks.size >= 2) checks.count { ok -> ok } / checks.size.toDouble() else null
        }

    val dayScore: DayScore
        get() {
            val t = today
            val g = if (gameOn) game else null
            val move = g?.today?.let { o ->
                val goal = o.goal.target
                when {
                    o.met -> 1.0
                    goal == null || goal <= 0 -> null
                    else -> maxOf((o.steps ?: 0) / goal.toDouble(), (o.activeMinutes ?: 0) / Game.ACTIVE_EQ.toDouble())
                }
            } ?: todayActivity?.let { a -> a.steps / Fitness.stepGoal(profile.ageAt(java.time.LocalDate.now())).toDouble() }
            val tl = targetLoad
            val load = todayLoad?.takeIf { l -> todayDayActivity?.quality != LoadQuality.UNAVAILABLE }?.load
            val e = journalFor(java.time.LocalDate.now())
            return DayScoreCalc.compute(
                t.readiness.score, t.sleep?.score, move?.coerceAtMost(1.0), load, tl?.low, tl?.high,
                restAdvised = todayEffort == Effort.REST, fuel = fuelFraction, mood = e.mood, energy = e.energy,
            )
        }

    /**
     * Briefing del giorno in una frase: come stai, cosa fare, quando andare a letto. Sostituisce in Home le schede
     * parametri della notte, orario del sonno e lungo termine (restano nelle loro schermate).
     */
    val briefing: String
        get() {
            val r = today.readiness.score
            val pct = readinessPercentile
            val state = when {
                healthAlert != null -> "Oggi riposo per ${healthAlert}; se serve, senti il medico"
                activePause != null -> "Sei in pausa: pensa a recuperare"
                r == null -> "Il recupero arriva dopo qualche notte con l'orologio"
                pct != null && pct >= 70 -> "Recupero sopra il solito"
                pct != null && pct < 30 -> "Recupero sotto il solito"
                r >= 75 -> "Recupero buono"
                r >= 50 -> "Recupero nella media"
                else -> "Recupero basso"
            }
            val plan = when {
                healthAlert != null || activePause != null -> null
                else -> when (todayEffort) {
                    Effort.REST -> "oggi riposo attivo"
                    Effort.EASY -> "oggi un giorno leggero"
                    Effort.MODERATE -> "oggi allenamento moderato"
                    Effort.HARD -> "buon giorno per spingere"
                }
            }
            val goal = (if (gameOn) game?.today?.goal?.target else null)?.takeIf { _ -> healthAlert == null && activePause == null }
            val bed = bedtimeGuide?.let { g -> "a letto entro le ${Bedtime.fmt(g.bedtime)}" }
            val tail = listOfNotNull(goal?.let { g -> "punta a ${String.format(java.util.Locale.ITALY, "%,d", g)} passi" }, bed)
            return buildString {
                append(state)
                if (plan != null) append(": ").append(plan)
                if (tail.isNotEmpty()) append(". ").append(tail.joinToString(", ").replaceFirstChar { c -> c.uppercase() })
                append(".")
            }
        }

    val sedentary: SedentaryPattern
        get() = Sedentary.pattern(
            wearable[Metric.STEPS].orEmpty().associate { pt -> pt.date to pt.value.toInt() }, hourlyHistory, java.time.LocalDate.now(),
        )

    /** Avviso «muoviti un po'» solo se adesso sei nella tua fascia ferma abituale. */
    val sedentaryNudge: Boolean
        get() = todayActivity?.let { a -> Sedentary.nudgeNow(sedentary, java.time.LocalTime.now().hour, a.hourlySteps) } == true

    fun monthReview(month: java.time.YearMonth = java.time.YearMonth.now()): MonthReview {
        fun m(x: Metric) = wearable[x].orEmpty().associate { pt -> pt.date to pt.value }
        val met = game?.weeks?.flatMap { w -> w.days }?.filter { o -> o.met }?.map { o -> o.date }?.toSet() ?: emptySet()
        return MonthReviewCalc.review(
            java.time.LocalDate.now(), m(Metric.STEPS), sleepNights.associate { n -> n.date to n.totalSleepMin }, m(Metric.RHR), m(Metric.HRV),
            dayActivities.associate { d -> d.date to d.activeMinutes }, m(Metric.WEIGHT), met, month,
        )
    }

    var records by mutableStateOf(gameStore.loadRecords())
        private set

    private fun updateRecords() {
        fun m(x: Metric) = wearable[x].orEmpty().associate { pt -> pt.date to pt.value }
        val fresh = MonthReviewCalc.records(m(Metric.STEPS), dayActivities.associate { d -> d.date to d.activeMinutes }, m(Metric.RHR), m(Metric.VO2),
            maxOf(bestStreakSaved, game?.bestDayStreak ?: 0), java.time.LocalDate.now())
        val merged = MonthReviewCalc.merge(records, fresh)
        if (merged != records) { records = merged; gameStore.saveRecords(merged) }
    }

    var weightGoal by mutableStateOf(gameStore.loadWeightGoal())
        private set

    fun setWeightGoal(target: Double?) {
        val cur = wearable[Metric.WEIGHT]?.lastOrNull()?.value
        weightGoal = if (target == null || cur == null) null else WeightGoal(target, cur, java.time.LocalDate.now())
        gameStore.saveWeightGoal(weightGoal)
    }

    val weightProjection: WeightProjection?
        get() = weightGoal?.let { g -> WeightGoalCalc.project(g, wearable[Metric.WEIGHT].orEmpty().associate { pt -> pt.date to pt.value }, java.time.LocalDate.now()) }

    /** Traguardi appena sbloccati, da mostrare finché non si apre la schermata. */
    var newBadges by mutableStateOf<List<String>>(emptyList())
        private set

    fun setGameEnabled(on: Boolean) {
        gameOn = on
        settings.edit().putBoolean("game_on", on).apply()
        if (on) syncGame()
    }

    fun seenNewBadges() { newBadges = emptyList() }

    private var gameKey: List<Any?>? = null
    private var gameCache: GameState? = null
    /** Ultimo input del gioco (per il percorso attività). */
    var gameInput: GameInput? = null
        private set

    val game: GameState?
        get() {
            val today = java.time.LocalDate.now()
            val rest = radar.level == RadarLevel.MINOR || radar.level == RadarLevel.MAJOR || healthAlert != null
            val hist = scoreHistory60
            val key = listOf(wearable, dayActivities, hist, todayActivity?.steps, rest, frozenWeeks, profile, today, pauses)
            if (key == gameKey) return gameCache
            val steps = HashMap<java.time.LocalDate, Int>()
            wearable[Metric.STEPS].orEmpty().forEach { pt -> steps[pt.date] = pt.value.toInt() }
            todayActivity?.let { a -> steps[today] = maxOf(steps[today] ?: 0, a.steps.toInt()) }
            val input = GameInput(
                today = today,
                steps = steps,
                activeMinutes = dayActivities.associate { d -> d.date to d.activeMinutes },
                readiness = hist.mapNotNull { d -> d.readiness.score?.let { sc -> d.date to sc } }.toMap(),
                ageGoal = Fitness.stepGoal(profile.ageAt(today)),
                restToday = rest,
                frozen = frozenWeeks,
                paused = pauses.flatMap { p -> p.days(today) }.toSet(),
            )
            gameInput = input
            gameCache = Game.evaluate(input)
            gameKey = key
            return gameCache
        }

    /** Settimane da congelare, serie migliore, traguardi da sbloccare: idempotente, chiamato dopo ogni lettura. */
    fun syncGame() {
        runCatching { updateRecords() }
        if (!gameOn) return
        val today = java.time.LocalDate.now()
        val g = game
        var weeks = frozenWeeks
        if (g != null && g.toFreeze.isNotEmpty()) weeks = weeks + g.toFreeze.associateBy { w -> w.start }
        val best = maxOf(bestStreakSaved, g?.bestDayStreak ?: 0)
        val steps30 = wearable[Metric.STEPS].orEmpty().filter { pt -> pt.date.isBefore(today) && pt.date.isAfter(today.minusDays(31)) && pt.value >= Game.MIN_WORN_STEPS }
        val ctx = BadgeContext(
            game = g,
            weekMinutes = Game.weekMinutes(dayActivities.associate { d -> d.date to d.activeMinutes }),
            steps30Mean = steps30.takeIf { l -> l.size >= 14 }?.map { pt -> pt.value }?.average(),
            sleepRegularity = sleepRegularity,
            journalStreak = journalStreak,
            bpProtocolComplete = bpSummary?.protocolComplete == true,
            labPanels = panels.size,
            bioAge = phenoSeries.isNotEmpty(),
            experimentsDone = experiments.count { e -> e.finished(today) },
            ecgCount = ecgRecords.size,
        )
        val fresh = Badges.satisfied(ctx) - badgeDates.keys
        if (fresh.isEmpty() && weeks == frozenWeeks && best == bestStreakSaved) return
        val badges = badgeDates + fresh.associateWith { today }
        // al primo giorno non si annunciano in blocco i traguardi già raggiunti in passato (anche dopo la lettura completa)
        val firstDay = badgeDates.values.minOrNull()
        if (fresh.isNotEmpty() && firstDay != null && firstDay.isBefore(today)) newBadges = (newBadges + fresh).distinct()
        frozenWeeks = weeks; badgeDates = badges; bestStreakSaved = best
        gameStore.save(weeks, badges, best)
    }

    // ---------------- In evidenza: cambiamenti rilevanti della settimana o del mese ----------------

    val highlights: List<Highlight>
        get() {
            fun w(m: Metric) = wearable[m].orEmpty().associate { it.date to it.value }
            return Highlights.compute(
                linkedMapOf(
                    HMetric.RHR to w(Metric.RHR), HMetric.HRV to w(Metric.HRV),
                    HMetric.SLEEP to sleepNights.associate { it.date to it.totalSleepMin / 60.0 },
                    HMetric.STEPS to w(Metric.STEPS),
                    HMetric.ACTIVE to dayActivities.filter { it.date.isBefore(java.time.LocalDate.now()) }.associate { it.date to it.activeMinutes.toDouble() },
                    HMetric.VO2 to w(Metric.VO2), HMetric.WEIGHT to w(Metric.WEIGHT), HMetric.RESP to w(Metric.RESP),
                ),
                java.time.LocalDate.now(),
            )
        }

    // ---------------- Esperimenti personali e orari di sonno ----------------

    var experiments by mutableStateOf(
        settings.getString("experiments", null)?.split("\u001F")?.mapNotNull { r ->
            val f = r.split("|"); if (f.size < 4) null else runCatching { Experiment(f[0], f[1] == "1", java.time.LocalDate.parse(f[2]), f[3].toInt()) }.getOrNull()
        } ?: emptyList()
    )
        private set

    private fun saveExperiments() {
        settings.edit().putString("experiments", experiments.joinToString("\u001F") { "${it.itemKey}|${if (it.doIt) 1 else 0}|${it.start}|${it.days}" }).apply()
    }

    fun startExperiment(key: String, doIt: Boolean, days: Int) {
        if (key !in journalTracked) setTracked(key, true)
        experiments = experiments.filter { it.finished(java.time.LocalDate.now()) } + Experiment(key, doIt, java.time.LocalDate.now(), days)
        saveExperiments(); discKey = null; refreshDiscoveries()
    }

    fun stopExperiment(e: Experiment) {
        experiments = experiments - e
        saveExperiments(); discKey = null; refreshDiscoveries()
    }

    val activeExperiment: Experiment? get() = experiments.lastOrNull { !it.finished(java.time.LocalDate.now()) }

    var experimentResults by mutableStateOf<List<ExperimentResult>>(emptyList())
        private set

    /** Orari di sonno degli ultimi 28 giorni e regolarità (SRI) degli ultimi 7. */
    val sleepTiming: SleepTiming? get() = SleepTimingCalc.compute(sleepNights, java.time.LocalDate.now(), zoneId())
    // ---------------- Nutrizione (dalle app dei pasti via Connessione Salute) ----------------

    private var nutritionRaw by mutableStateOf<HealthRepo.NutritionRead?>(null)

    /** true se almeno uno dei permessi della nutrizione è concesso. */
    val nutritionGranted: Boolean get() = granted.any { it in health.nutritionPermissions }

    private suspend fun refreshNutrition() {
        val r = health.readNutrition(Nutrition.WINDOW.toLong() + 7) ?: return
        nutritionRaw = r
    }

    val nutrition: NutritionSummary?
        get() {
            val r = nutritionRaw ?: return null
            if (!r.permitted) return null
            return Nutrition.summarize(
                r.meals, r.drinks, wearable[Metric.WEIGHT].orEmpty().map { DailyValue(it.date, it.value) }, sleepNights,
                r.totalKcal, java.time.LocalDate.now(), zoneId(), profile.sex == Sex.M, health::originLabel,
            )
        }

    /** Giorni di nutrizione per le Scoperte (una sola app per giorno). */
    private val nutritionDays: List<NutritionDay>
        get() = nutritionRaw?.let { Nutrition.days(it.meals, it.drinks, zoneId()) }.orEmpty()

    /** «Salute a lungo termine»: indicatori con soglie dalla letteratura (science/LongTerm.kt). */
    val longTerm: List<Pillar>
        get() {
            fun s(m: Metric) = wearable[m].orEmpty().map { DailyValue(it.date, it.value) }
            return LongTerm.compute(LongTermInputs(
                today = java.time.LocalDate.now(), age = profile.ageAt(java.time.LocalDate.now()), male = profile.sex == Sex.M,
                vo2 = s(Metric.VO2), vo2Manual = profile.vo2Manual, steps = s(Metric.STEPS), rhr = s(Metric.RHR),
                days = dayActivities, nights = sleepNights, zone = zoneId(),
                labs = panels.sortedByDescending { p -> p.date }.flatMap { p -> p.values.map { (k, v) -> k to (p.date to v.value) } }
                    .groupBy({ e -> e.first }, { e -> e.second }).mapValues { e -> e.value.first() },
                phenoDelta = phenoSeries.lastOrNull()?.let { ph -> ph.panel.date to (ph.result.phenoAge - ph.age) },
            ))
        }

    val sleepRegularity: Double? get() = SleepScore.sleepRegularityIndex(sleepNights, java.time.LocalDate.now(), zoneId())

    // ---------------- Scoperte: abitudini ↔ esiti (vedi science/Associations.kt) ----------------

    var discoveries by mutableStateOf<Discoveries?>(null)
        private set
    var discoveriesLoading by mutableStateOf(false)
        private set
    private var discKey: Any? = null

    /** Calcolo in background (bootstrap e permutazioni): ripetuto solo se cambiano i dati. */
    fun refreshDiscoveries() {
        val today = java.time.LocalDate.now()
        val key = listOf(journal, wearable, sleepNights, dayActivities, sessions, today, experiments, nutritionRaw?.meals?.size, nutritionRaw?.meals?.lastOrNull())
        if (key == discKey && discoveries != null) return
        discKey = key
        val (exp, out) = discoveryInputs(today)
        val exps = experiments; val j = journal
        viewModelScope.launch {
            discoveriesLoading = true
            try {
                discoveries = withContext(Dispatchers.Default) { Associations.discover(exp, out, today) }
                experimentResults = withContext(Dispatchers.Default) { exps.map { Experiments.evaluate(it, j, out, today) } }
            } finally { discoveriesLoading = false }
        }
    }

    private fun discoveryInputs(today: java.time.LocalDate): Pair<List<Exposure>, Map<OutcomeKind, Map<java.time.LocalDate, Double>>> {
        val z = zoneId()
        val from = today.minusDays(Associations.WINDOW_DAYS)
        val window = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(today) }.toSet()
        val exps = mutableListOf<Exposure>()
        // Diario: conta solo la risposta esplicita Sì/No. Le giornate del vecchio formato (solo etichette, senza
        // «No» espliciti) valgono come risposte per le voci di allora, se il diario era compilato.
        val legacyFilled = journal.filter { !it.hasExplicitAnswers }
            .filter { it.mood != null || it.energy != null || it.tags.isNotEmpty() || it.note.isNotBlank() }.map { it.date }.toSet()
        val keys = (journalTracked + journal.flatMap { it.tags + it.no }).distinct()
        keys.forEach { k ->
            val item = JournalCatalog.resolve(k)
            val yes = journal.filter { k in it.tags }.map { it.date }.toSet()
            val explicit = journal.filter { k in it.tags || k in it.no }.map { it.date }.toSet()
            val legacy = if (k in JournalTags.ALL) legacyFilled else emptySet()
            exps += Exposure("tag:$k", item.label, yes, explicit + legacy, auto = false)
            // Quantità: confronto anche «molto» contro «poco o niente», con soglia = mediana dei giorni «sì»
            if (item.kind == JKind.COUNT) {
                val amt = journal.mapNotNull { e -> e.amounts[k]?.let { e.date to it } }
                val pos = amt.filter { it.second > 0 }.map { it.second }
                if (pos.size >= 5) {
                    val thr = maxOf(2.0, kotlin.math.ceil(Associations.median(pos)))
                    val zero = journal.filter { k in it.no }.map { it.date }
                    exps += Exposure("dose:$k", "${item.label}: ${thr.toInt()} ${item.unit ?: ""} o più".trim(),
                        amt.filter { it.second >= thr }.map { it.first }.toSet(), (amt.map { it.first } + zero).toSet(), auto = false)
                }
            }
        }
        // Dall'orologio
        val sessDays = displaySessions.map { it.start.atZone(z).toLocalDate() }.toSet()
        val sessionWindow = window.filter { !it.isBefore(today.minusDays(89)) }.toSet()
        exps += Exposure("auto:workout", "Allenamento", sessDays, sessionWindow, auto = true)
        val evening = displaySessions.filter { it.end.atZone(z).hour >= 19 }.map { it.start.atZone(z).toLocalDate() }.toSet()
        exps += Exposure("auto:evening", "Allenamento serale (dopo le 19)", evening, sessionWindow, auto = true)
        val complete = dayActivities.filter { it.quality == LoadQuality.COMPLETE }
        if (complete.size >= 10) {
            val p75 = complete.map { it.load }.sorted().let { it[(it.size * 3) / 4] }
            exps += Exposure("auto:highload", "Carico cardiaco alto", complete.filter { it.load >= p75 && it.load > 0 }.map { it.date }.toSet(), complete.map { it.date }.toSet(), auto = true)
        }
        val steps = wearable[Metric.STEPS].orEmpty().filter { it.date in window }
        if (steps.size >= 10) {
            val med = Associations.median(steps.map { it.value })
            exps += Exposure("auto:steps", "Più passi del solito", steps.filter { it.value > med }.map { it.date }.toSet(), steps.map { it.date }.toSet(), auto = true)
        }
        // A letto più tardi del solito: notte D→D+1 iniziata ≥ 45 min dopo la tua mediana
        val bed = sleepNights.map { n ->
            val t = n.start.atZone(z).toLocalTime()
            val m = t.hour * 60 + t.minute
            n.date.minusDays(1) to (if (m < 12 * 60) m + 24 * 60 else m).toDouble()
        }
        if (bed.size >= 10) {
            val med = Associations.median(bed.map { it.second })
            exps += Exposure("auto:late", "A letto tardi (≥ 45 min oltre il solito)", bed.filter { it.second >= med + 45 }.map { it.first }.toSet(), bed.map { it.first }.toSet(), auto = true)
        }
        // Dai pasti registrati (solo giorni completi): pasto vicino al sonno, caffeina pomeridiana, fibre alte
        val nd = nutritionDays.filter { it.complete && it.date in window }
        if (nd.size >= 10) {
            val nightBy = sleepNights.associateBy { it.date }
            val gap = nd.mapNotNull { d -> Nutrition.mealToSleep(d, nightBy[d.date.plusDays(1)], z)?.let { d.date to it } }
            if (gap.size >= 10) exps += Exposure("auto:latemeal", "Ultimo pasto a meno di 3 h dal sonno", gap.filter { it.second < 3.0 }.map { it.first }.toSet(), gap.map { it.first }.toSet(), auto = true)
            val cafDays = nd.filter { it.caffeineMg != null }
            // Limite personale per notte (Gardiner 2023: ~107 mg almeno 8,8 h prima di dormire), non un orario fisso
            val cafGap = cafDays.mapNotNull { d -> Nutrition.caffeineToSleep(d, nightBy[d.date.plusDays(1)], z)?.let { d.date to it } }
            if (cafGap.size >= 10) exps += Exposure("auto:cafpm", "Caffeina a meno di 9 h dal sonno (dai pasti)", cafGap.filter { it.second < Nutrition.CAFFEINE_GAP_H }.map { it.first }.toSet(), cafGap.map { it.first }.toSet(), auto = true)
            val fib = nd.filter { it.fiber != null }
            if (fib.size >= 10) exps += Exposure("auto:fiber", "Fibre ≥ 25 g", fib.filter { it.fiber!! >= 25 }.map { it.date }.toSet(), fib.map { it.date }.toSet(), auto = true)
        }
        fun w(m: Metric) = wearable[m].orEmpty().associate { it.date to it.value }
        val outcomes = linkedMapOf<OutcomeKind, Map<java.time.LocalDate, Double>>(
            OutcomeKind.HRV to w(Metric.HRV),
            OutcomeKind.RHR to w(Metric.RHR),
            OutcomeKind.SLEEP to sleepNights.associate { it.date to it.totalSleepMin },
            OutcomeKind.DEEP to sleepNights.mapNotNull { n -> n.stagePct(StageType.DEEP)?.let { n.date to it / 100.0 * n.totalSleepMin } }.toMap(),
            OutcomeKind.EFFICIENCY to sleepNights.mapNotNull { n -> n.efficiency?.let { n.date to it } }.toMap(),
            OutcomeKind.READINESS to recoveryHistoryLong.mapNotNull { (d, v) -> v?.let { d to it.toDouble() } }.toMap(),
            OutcomeKind.MOOD to journal.mapNotNull { e -> e.mood?.let { e.date to it.toDouble() } }.toMap(),
        ).filterValues { it.size >= 10 }
        return exps to outcomes
    }

    val tagEffects: List<TagEffect>
        get() = Journal.tagEffects(
            journal.filter { it.date.isAfter(java.time.LocalDate.now().minusDays(120)) },
            nextDayScore = { d -> recoveryHistoryLong.firstOrNull { it.first == d }?.second },
        )

    /** Prontezza degli ultimi 120 giorni (per il diario); calcolata su richiesta e memorizzata. */
    private var longKey: Any? = null
    private var longCache: List<Pair<java.time.LocalDate, Int?>> = emptyList()
    private val recoveryHistoryLong: List<Pair<java.time.LocalDate, Int?>>
        get() {
            val key = listOf(sleepNights, wearable, exercises, profile, journal.size)
            if (key != longKey) {
                val firstDay = journal.minOfOrNull { it.date } ?: java.time.LocalDate.now()
                val days = java.time.temporal.ChronoUnit.DAYS.between(firstDay, java.time.LocalDate.now()).coerceIn(0, 120)
                longCache = (days downTo 0).map { k ->
                    val d = java.time.LocalDate.now().minusDays(k)
                    d to scoresFor(d).readiness.score
                }
                longKey = key
            }
            return longCache
        }


    // ---------------- Diagnostica Connessione Salute ----------------
    var diagnostics by mutableStateOf<List<HealthRepo.DiagRow>?>(null)
        private set
    var diagnosing by mutableStateOf(false)
        private set

    fun runDiagnostics() {
        viewModelScope.launch {
            diagnosing = true
            diagnostics = runCatching { health.diagnose() }.getOrNull()
            diagnosing = false
        }
    }

    companion object {
        const val DAYS_WINDOW = 120L
        const val RECOVERY_WINDOW = 75L
        /** Giorni di storico dei minuti attivi: 5 settimane, per confrontare la settimana con le 4 precedenti. */
        const val ACTIVITY_DAYS = 35

        /** Sezioni della Home nell'ordine predefinito, con il nome mostrato in «Personalizza». */
        val HOME_SECTIONS: Map<String, String> = linkedMapOf(
            "score" to "Compagno, consiglio e percorso",
            "pair" to "Recupero, sonno e sforzo",
            "move" to "Sfida della settimana",
            "highlights" to "I tuoi numeri",
            "journal" to "Diario",
            "shortcuts" to "Il tuo mese e traguardi",
        )
    }
}
