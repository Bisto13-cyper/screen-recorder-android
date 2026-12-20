package com.bisto.screenrecorder

import com.bisto.screenrecorder.core.AppLanguage
import com.bisto.screenrecorder.core.AppThemeMode
import com.bisto.screenrecorder.core.BubbleMode
import com.bisto.screenrecorder.core.StrKey
import com.bisto.screenrecorder.core.Strings
import com.bisto.screenrecorder.core.UiDensity
import com.bisto.screenrecorder.core.UiPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiPrefsTest {

    @Test fun defaultsAreLeklaroBlueEnglish() {
        val prefs = UiPrefs()
        assertEquals(AppThemeMode.LEKLARO, prefs.theme)
        assertTrue(prefs.theme.isDark)
        assertEquals(AppLanguage.ENGLISH, prefs.language)
        assertFalse(prefs.language.isRtl)
        assertEquals(UiPrefs.DEFAULT_ACCENT_ARGB, prefs.accentArgb)
        assertFalse(prefs.onboardingDone)
    }

    @Test fun normalizedClampsCornerAndForcesOpaqueAccent() {
        assertEquals(32, UiPrefs(cornerRadiusDp = 99).normalized().cornerRadiusDp)
        assertEquals(0, UiPrefs(cornerRadiusDp = -5).normalized().cornerRadiusDp)
        assertEquals(0xFF22D3EE.toInt(),
            UiPrefs(accentArgb = 0x0022D3EE).normalized().accentArgb)
    }

    @Test fun hexParsingAcceptsShortLongAndAlphaForms() {
        assertEquals(0xFF22D3EE.toInt(), UiPrefs.parseHexColor("#22D3EE"))
        assertEquals(0xFF22D3EE.toInt(), UiPrefs.parseHexColor("22d3ee"))
        assertEquals(0xFF22DDCC.toInt(), UiPrefs.parseHexColor("#2DC"))
        // 8-digit alpha is forced opaque for accents/bubble.
        assertEquals(0xFF22D3EE.toInt(), UiPrefs.parseHexColor("#8022D3EE"))
        assertEquals("#22D3EE", UiPrefs.formatHexColor(0xFF22D3EE.toInt()))
    }

    @Test fun hexParsingRejectsGarbage() {
        for (bad in listOf("", "#", "#12", "#1234", "#12345", "#GGGGGG",
            "blue", "#22D3EE00FF", " #12 34 ")) {
            assertNull("expected null for '$bad'", UiPrefs.parseHexColor(bad))
        }
    }

    @Test fun onColorPicksReadableForeground() {
        assertEquals(0xFFFFFFFF.toInt(), UiPrefs.onColorArgb(0xFF04101F.toInt()))
        assertEquals(0xFF000000.toInt(), UiPrefs.onColorArgb(0xFFFFFFFF.toInt()))
        assertEquals(0xFF000000.toInt(), UiPrefs.onColorArgb(0xFFFBBF24.toInt()))
        assertTrue(UiPrefs.luminance(0xFFFFFFFF.toInt()) > 0.99)
        assertTrue(UiPrefs.luminance(0xFF000000.toInt()) < 0.01)
    }

    @Test fun accentSwatchesAreOpaqueAndUnique() {
        val argbs = UiPrefs.ACCENT_SWATCHES.map { it.second }
        assertEquals(argbs.size, argbs.toSet().size)
        assertTrue(argbs.all { (it ushr 24) == 0xFF })
        assertEquals(UiPrefs.DEFAULT_ACCENT_ARGB, argbs.first())
    }


    @Test fun themeAndDensityMetadata() {
        assertFalse(AppThemeMode.LIGHT.isDark)
        assertTrue(AppThemeMode.AMOLED.isDark)
        assertTrue(AppThemeMode.DARK.isDark)
        assertTrue(UiDensity.COMPACT.spacingScale < UiDensity.COMFORTABLE.spacingScale)
        assertTrue(UiDensity.SPACIOUS.spacingScale > UiDensity.COMFORTABLE.spacingScale)
    }

    @Test fun everyLanguageCoversEveryKey() {
        for (language in AppLanguage.entries) {
            assertTrue("$language missing ${Strings.missingKeys(language)}",
                Strings.missingKeys(language).isEmpty())
            for (key in StrKey.entries) {
                val value = Strings.tr(language, key)
                assertTrue("$language/$key blank", value.isNotBlank())
                assertTrue("$language/$key fell back to key name", value != key.name)
            }
        }
    }

    @Test fun arabicIsRtlAndActuallyTranslated() {
        assertTrue(AppLanguage.ARABIC.isRtl)
        assertEquals("تسجيل", Strings.tr(AppLanguage.ARABIC, StrKey.RECORD))
        assertEquals("Aufnehmen", Strings.tr(AppLanguage.GERMAN, StrKey.RECORD))
        assertNotNull(Strings.tr(AppLanguage.ARABIC, StrKey.ONBOARDING_1_BODY))
    }

    @Test fun bubbleHiddenLabelIsHonest() {
        // Hidden bubble must never imply hidden recording; auto-hide dot
        // honesty (it appears in entire-screen recordings) is in the copy.
        assertTrue(BubbleMode.HIDDEN.description.contains("notification"))
        assertTrue(BubbleMode.AUTO_HIDE.description.contains("still appears"))
    }
}
