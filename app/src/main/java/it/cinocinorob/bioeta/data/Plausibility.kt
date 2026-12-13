package it.cinocinorob.bioeta.data

import java.util.Locale
import kotlin.math.abs

/**
 * Controllo di plausibilità fisiologica dei valori di laboratorio (livello 2 di 3).
 *
 *  1. Impossibile (errore di OCR o di unità): scartato già in import da [ReportParser] (intervalli larghi).
 *  2. Fisiologicamente implausibile (questo oggetto): il valore resta in archivio ma NON entra nei calcoli
 *     (PhenoAge, insight) finché l'utente non lo conferma o lo corregge.
 *  3. Fuori dai valori di riferimento: segnalazione clinica normale (Evidence/InsightEngine).
 *
 * I limiti sono in unità canonica (la prima di [Analyte.units]) e sono operativi: stanno oltre gli estremi
 * degli intervalli di riferimento dell'adulto, dove un valore reale in un prelievo ambulatoriale è eccezionale
 * e un errore di trascrizione, di riga o di unità è molto più probabile. Non derivano da uno studio di
 * validazione dedicato: vedi docs/METHODS.md («Controllo di plausibilità»).
 */
object Plausibility {

    data class Limit(val low: Double, val high: Double, val hintHigh: String? = null, val hintLow: String? = null)

    data class Issue(
        /** Analita a cui si riferisce la conferma (il valore confermato è quello di questa chiave). */
        val key: String,
        val message: String,
    )

    /** Versione delle regole (tracciabilità, vedi docs/METHODS.md). */
    const val RULES_VERSION = 1

    /** Rapporto albumina/proteine totali oltre il quale il valore è implausibile (normale ≈ 0,52–0,71). */
    const val MAX_ALB_TP_RATIO = 0.75

    val LIMITS: Map<String, Limit> = mapOf(
        Analytes.ALBUMIN to Limit(1.5, 5.5,
            hintHigh = "Sopra 5,5 g/dL è quasi impossibile (riferimento ≈ 3,5–5,2; solo con disidratazione grave). Spesso è la riga delle proteine totali letta al posto dell'albumina."),
        Analytes.ALBUMIN_PCT to Limit(35.0, 75.0),
        Analytes.TOTAL_PROTEIN to Limit(4.0, 12.0),
        Analytes.CREATININE to Limit(0.3, 15.0,
            hintHigh = "Controlla l'unità: un valore in µmol/L inserito come mg/dL è circa 88 volte più grande."),
        Analytes.GLUCOSE to Limit(40.0, 500.0,
            hintLow = "Sotto 40 mg/dL senza sintomi è tipico di un campione analizzato in ritardo (glicolisi in provetta), non di una glicemia reale.",
            hintHigh = "Controlla l'unità: un valore in mmol/L e uno in mg/dL differiscono di 18 volte."),
        Analytes.CRP to Limit(0.0, 350.0,
            hintHigh = "Controlla l'unità: mg/dL e mg/L differiscono di 10 volte."),
        Analytes.LYMPH_PCT to Limit(3.0, 80.0,
            hintLow = "Controlla di aver inserito la percentuale e non il valore assoluto (10³/µL)."),
        Analytes.MCV to Limit(60.0, 125.0),
        Analytes.RDW to Limit(10.0, 30.0,
            hintHigh = "Sopra 30 è probabilmente l'RDW-SD (fL), non l'RDW-CV (%) usato dal modello.",
            hintLow = "Un RDW-CV sotto 10% è quasi impossibile: controlla la riga del referto."),
        Analytes.ALP to Limit(15.0, 1000.0),
        Analytes.WBC to Limit(1.0, 50.0,
            hintHigh = "Controlla l'unità: il valore va in migliaia per µL (es. 6,2, non 6200)."),
        "hb" to Limit(6.0, 21.0),
        "plt" to Limit(20.0, 1500.0),
    )

    private fun fmt(x: Double): String {
        val s = String.format(Locale.ITALY, "%.2f", x)
        return if (s.contains(',')) s.trimEnd('0').trimEnd(',') else s
    }

    private fun nameOf(key: String) = Analytes.get(key)?.name ?: key
    private fun unitOf(key: String) = Analytes.get(key)?.unit ?: ""

    /** Tutti i problemi del prelievo, confermati o no. */
    fun issues(panel: Panel): List<Issue> {
        val out = mutableListOf<Issue>()
        for ((key, lim) in LIMITS) {
            val v = panel.values[key] ?: continue
            if (v.belowLimit) continue // "<x": il limite di rilevabilità non è un valore misurato
            val x = v.value
            if (x < lim.low || x > lim.high) {
                val side = if (x > lim.high) "sopra" else "sotto"
                val bound = if (x > lim.high) lim.high else lim.low
                val hint = if (x > lim.high) lim.hintHigh else lim.hintLow
                out += Issue(key, buildString {
                    append("${nameOf(key)} ${fmt(x)} ${unitOf(key)}: $side il limite plausibile di ${fmt(bound)} ${unitOf(key)}.")
                    if (hint != null) append(' ').append(hint)
                })
            }
        }
        val alb = panel.values[Analytes.ALBUMIN]?.value
        val tp = panel.values[Analytes.TOTAL_PROTEIN]?.value
        if (alb != null && tp != null && tp > 0) {
            val r = alb / tp
            if (r > MAX_ALB_TP_RATIO && out.none { it.key == Analytes.ALBUMIN }) {
                out += Issue(Analytes.ALBUMIN,
                    "Albumina ${fmt(alb)} g/dL pari al ${(r * 100).toInt()}% delle proteine totali (${fmt(tp)} g/dL): normalmente è il 50–70%. " +
                        "L'albumina non può superare le proteine totali, di cui fa parte: probabile riga sbagliata.")
            }
        }
        // Albumina derivata dall'elettroforesi (% × proteine totali)
        val pct = panel.values[Analytes.ALBUMIN_PCT]?.value
        if (alb == null && pct != null && tp != null) {
            val d = pct / 100.0 * tp
            val lim = LIMITS.getValue(Analytes.ALBUMIN)
            if ((d < lim.low || d > lim.high) && out.none { it.key == Analytes.ALBUMIN_PCT || it.key == Analytes.TOTAL_PROTEIN }) {
                out += Issue(Analytes.ALBUMIN_PCT,
                    "Albumina derivata ${fmt(d)} g/dL (${fmt(pct)}% × ${fmt(tp)} g/dL) fuori dall'intervallo plausibile ${fmt(lim.low)}–${fmt(lim.high)} g/dL.")
            }
        }
        return out
    }

    fun isConfirmed(panel: Panel, issue: Issue): Boolean {
        val c = panel.confirmed[issue.key] ?: return false
        val v = panel.values[issue.key]?.value ?: return false
        return abs(c - v) < 1e-9
    }

    /** Problemi non ancora confermati dall'utente: bloccano l'uso del valore nei calcoli. */
    fun pending(panel: Panel): List<Issue> = issues(panel).filterNot { isConfirmed(panel, it) }

    /** Chiavi che il calcolo non deve usare (problema non confermato). */
    fun blockedKeys(panel: Panel): Set<String> = pending(panel).map { it.key }.toSet()

    /** Valore utilizzabile nei calcoli, oppure null se manca o è in attesa di verifica. */
    fun usable(panel: Panel, key: String): LabValue? =
        panel.values[key]?.takeIf { key !in blockedKeys(panel) }

    /** Restituisce il prelievo con il valore attuale di [key] confermato dall'utente. */
    fun confirm(panel: Panel, key: String): Panel {
        val v = panel.values[key]?.value ?: return panel
        return panel.copy(confirmed = panel.confirmed + (key to v))
    }
}
