package it.cinocinorob.bioeta

import it.cinocinorob.bioeta.data.Analytes
import it.cinocinorob.bioeta.data.BioAgeEngine
import it.cinocinorob.bioeta.data.LabValue
import it.cinocinorob.bioeta.data.Panel
import it.cinocinorob.bioeta.data.Plausibility
import it.cinocinorob.bioeta.data.Profile
import it.cinocinorob.bioeta.data.Sex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class PlausibilityTest {

    private val profile = Profile(birthDate = LocalDate.of(1981, 5, 27), sex = Sex.M)

    private fun panel(vararg extra: Pair<String, Double>): Panel {
        val base = mapOf(
            Analytes.ALBUMIN to 4.5, Analytes.CREATININE to 0.95, Analytes.GLUCOSE to 88.0,
            Analytes.CRP to 0.8, Analytes.LYMPH_PCT to 32.0, Analytes.MCV to 89.0, Analytes.RDW to 12.8,
            Analytes.ALP to 62.0, Analytes.WBC to 5.8,
        ) + extra.toMap()
        return Panel(date = LocalDate.of(2026, 8, 20), values = base.mapValues { LabValue(it.value) })
    }

    @Test fun normalPanelHasNoIssuesAndComputes() {
        val p = panel()
        assertTrue(Plausibility.issues(p).isEmpty())
        val a = BioAgeEngine.attempt(p, profile)
        assertNotNull(a.point)
        assertTrue(a.blocked.isEmpty())
    }

    @Test fun albumin628IsBlockedFromPhenoAge() {
        val p = panel(Analytes.ALBUMIN to 6.28)
        val a = BioAgeEngine.attempt(p, profile)
        assertNull("PhenoAge non deve usare un'albumina di 6,28 g/dL", a.point)
        assertEquals(listOf(Analytes.ALBUMIN), a.blocked.map { it.key })
        assertTrue(a.blocked.first().message.contains("proteine totali"))
    }

    @Test fun confirmationUnblocksAndKeepsAWarning() {
        val p = Plausibility.confirm(panel(Analytes.ALBUMIN to 6.28), Analytes.ALBUMIN)
        val a = BioAgeEngine.attempt(p, profile)
        assertNotNull(a.point)
        assertTrue(a.warnings.any { it.startsWith("Valore confermato") })
    }

    @Test fun confirmationExpiresWhenValueChanges() {
        val confirmed = Plausibility.confirm(panel(Analytes.ALBUMIN to 6.28), Analytes.ALBUMIN)
        val edited = confirmed.copy(values = confirmed.values + (Analytes.ALBUMIN to LabValue(6.0)))
        assertEquals(1, Plausibility.pending(edited).size)
    }

    @Test fun albuminCloseToTotalProteinIsFlaggedEvenBelowLimit() {
        // 5,2 g/dL è sotto il limite assoluto ma è il 90% di proteine totali 5,8: impossibile
        val p = panel(Analytes.ALBUMIN to 5.2, Analytes.TOTAL_PROTEIN to 5.8)
        val iss = Plausibility.issues(p)
        assertEquals(1, iss.size)
        assertEquals(Analytes.ALBUMIN, iss.first().key)
        assertNull(BioAgeEngine.attempt(p, profile).point)
    }

    @Test fun normalRatioIsNotFlagged() {
        assertTrue(Plausibility.issues(panel(Analytes.TOTAL_PROTEIN to 7.2)).isEmpty())
    }

    @Test fun rdwSdTypedAsCvIsFlagged() {
        val iss = Plausibility.issues(panel(Analytes.RDW to 41.0))
        assertTrue(iss.single().message.contains("RDW-SD"))
    }

    @Test fun implausibleNonPhenoValueDoesNotBlockPhenoAge() {
        val p = panel("hb" to 30.0)
        assertEquals(1, Plausibility.issues(p).size)
        assertNotNull(BioAgeEngine.attempt(p, profile).point)
    }

    @Test fun implausibleTotalProteinIgnoredWhenAlbuminIsDirect() {
        val p = panel(Analytes.TOTAL_PROTEIN to 15.0)
        assertNotNull(BioAgeEngine.attempt(p, profile).point)
    }

    @Test fun derivedAlbuminIsChecked() {
        val base = panel()
        val p = base.copy(values = base.values - Analytes.ALBUMIN +
            (Analytes.ALBUMIN_PCT to LabValue(70.0)) + (Analytes.TOTAL_PROTEIN to LabValue(9.5)))
        // 70% × 9,5 = 6,65 g/dL
        assertEquals(Analytes.ALBUMIN_PCT, Plausibility.issues(p).single().key)
        assertNull(BioAgeEngine.attempt(p, profile).point)
    }

    @Test fun crpBelowDetectionLimitIsNotChecked() {
        val base = panel()
        val p = base.copy(values = base.values + (Analytes.CRP to LabValue(0.3, belowLimit = true)))
        assertTrue(Plausibility.issues(p).isEmpty())
    }

    @Test fun egfrIgnoresBlockedCreatinine() {
        assertNull(BioAgeEngine.egfr(panel(Analytes.CREATININE to 80.0), profile))
        assertNotNull(BioAgeEngine.egfr(panel(), profile))
    }
}
