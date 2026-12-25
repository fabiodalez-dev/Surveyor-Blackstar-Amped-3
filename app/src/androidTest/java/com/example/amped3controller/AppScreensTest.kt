package com.example.amped3controller

import android.content.Intent
import android.view.KeyEvent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The real screens with no pedal attached: offline behaviour and actual state from the debug demo. */
class AppScreensTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    /** English, and past the first-run guide, which covers the whole screen on a fresh install. */
    @Before fun ready() { rule.activityRule.scenario.onActivity { lang = "en"; AppPrefs.finishOnboarding() } }

    @Test fun cabinetCanBeSelectedOfflineWithoutEnablingUpload() {
        rule.onNodeWithText("CabRig").performClick()
        rule.onNodeWithTag("cabinet-selector").performScrollTo().assertIsEnabled().performClick()
        rule.onNodeWithTag("cabinet-search").performTextInput("1x10")
        rule.onNodeWithTag("cabinet-list").performScrollToNode(hasTestTag("cab-f:1"))
        rule.onNodeWithTag("cab-f:1").performClick()
        rule.onAllNodesWithText("1x10 Classic USA Combo", substring = true).onFirst().assertExists()
        rule.onNodeWithTag("apply-cabinet").performScrollTo().assertIsNotEnabled()
    }

    @Test fun controllerSurvivesActivityRecreation() {
        lateinit var before: ControllerModel
        rule.activityRule.scenario.onActivity { before = ViewModelProvider(it)[ControllerModel::class.java] }
        rule.activityRule.scenario.recreate()
        rule.activityRule.scenario.onActivity { assertSame(before, ViewModelProvider(it)[ControllerModel::class.java]) }
    }

    @Test fun offlineAmpPageWaitsForThePedalAndOffersNoSave() {
        rule.onNodeWithText("Waiting for live values from the pedal.").assertExists()
        rule.onNodeWithText("Save to slot 1").performScrollTo().assertIsNotEnabled()
    }

    @Test fun offlinePresetsPageCannotWriteButCanExportAndImport() {
        rule.onNodeWithText("Preset").performClick()
        rule.onNodeWithText("Save to the phone").assertIsNotEnabled()
        rule.onNodeWithText("Export").performScrollTo().assertIsEnabled()
        rule.onNodeWithText("Import").performScrollTo().assertIsEnabled()
    }

    @Test fun languageSwitchTranslatesTheNavigation() {
        rule.onNodeWithText("Settings").performClick()
        rule.onNodeWithText("Italiano").performClick()
        // the tab label and the page heading both change
        rule.onAllNodesWithText("Impostazioni").assertCountEquals(2)
        rule.onNodeWithText("English").performClick()
        rule.onAllNodesWithText("Settings").assertCountEquals(2)
        rule.onAllNodesWithText("Impostazioni").assertCountEquals(0)
    }
}

/** The debug demo loads the bytes read from the pedal on 2026-09-21, so the pages show real state. */
class DemoScreensTest {
    @get:Rule val rule = createEmptyComposeRule()
    private lateinit var scenario: ActivityScenario<MainActivity>

    @Before fun launch() {
        lang = "en"
        val intent = Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java).putExtra("demo", true)
        scenario = ActivityScenario.launch(intent)
        scenario.onActivity { lang = "en"; AppPrefs.finishOnboarding() }
    }
    @After fun close() { scenario.close() }

    @Test fun ampPageShowsTheLiveChannelAndKnobs() {
        rule.onAllNodesWithText("CLEAN")[0].assertExists()
        rule.onNodeWithText("8.2").assertExists() // Gain byte 104 on a 0-10 scale
        rule.onNodeWithText("Waiting for live values from the pedal.").assertDoesNotExist()
        rule.onNodeWithText("Save to slot 1").performScrollTo().assertIsEnabled()
    }

    @Test fun cabPageOffersCurvesComparisonsAndFilters() {
        rule.onNodeWithText("CabRig").performClick()
        rule.onNodeWithText("Against another").performScrollTo().performClick()
        rule.onNodeWithText("Distance between the two:", substring = true).assertExists()
        rule.onNodeWithText("All 6 mics").performClick()
        rule.onNodeWithText("■ 57 Dyn", substring = true).assertExists()
        rule.onNodeWithText("Similar:", substring = true).assertExists()
        rule.onNodeWithTag("cabinet-selector").performScrollTo().performClick()
        rule.onNodeWithTag("cabinet-search").performTextInput("4x12 modern uk")
        rule.onNodeWithTag("cabinet-list").performScrollToNode(hasTestTag("cab-f:23"))
        rule.onNodeWithTag("cab-f:1").assertDoesNotExist()
    }

    @Test fun favouriteCabinetAppearsAsAChip() {
        rule.onNodeWithText("CabRig").performClick()
        rule.onNodeWithTag("favorite-cabinet").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("★ 4x12 Classic UK · 160 Rib · Off").fetchSemanticsNodes().size == 1 }
        rule.onNodeWithTag("favorite-cabinet").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("★ 4x12 Classic UK · 160 Rib · Off").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun extraCabinetsAndLabAreListed() {
        rule.onNodeWithText("CabRig").performClick()
        rule.onNodeWithTag("cabinet-selector").performScrollTo().performClick()
        rule.onNodeWithTag("cabinet-search").performTextInput("greenback")
        rule.onNodeWithTag("cabinet-list").performScrollToNode(hasAnyDescendant(hasText("Greenback", substring = true)) or hasText("Greenback", substring = true))
        Espresso.pressBack(); Espresso.pressBack()   // the keyboard, then the sheet
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("cabinet-search").fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithText("CABINET LAB").performScrollTo().assertExists()
        rule.onNodeWithText("Build and check").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("lab-name").performScrollTo().performTextInput("my blend")
        rule.onNodeWithText("Build and check").performScrollTo().assertIsEnabled()
    }

    @Test fun cabPageShowsTheLoadedCabinetAndCalibratedLevels() {
        rule.onNodeWithText("CabRig").performClick()
        rule.onAllNodesWithText("4x12 Classic UK")[0].assertExists()
        rule.onNodeWithText("Loaded: 4x12 Classic UK · 160 Rib · Off Axis").performScrollTo().assertExists()
        rule.onNodeWithTag("apply-cabinet").performScrollTo().assertIsEnabled()
    }

    @Test fun savingToASlotAsksFirst() {
        rule.onNodeWithText("Save to slot 1").performScrollTo().performClick()
        rule.onNodeWithText("Overwrite AMP 1?").assertExists()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Overwrite AMP 1?").assertDoesNotExist()
    }

    private fun <R> controller(f: (AmpedMidiController) -> R): R {
        var out: Result<R>? = null
        scenario.onActivity { a -> out = runCatching { f(ViewModelProvider(a)[ControllerModel::class.java].controller) } }
        return out!!.getOrThrow()
    }
    private fun onStage(test: () -> Unit) {
        val old = controller { it.presets.value.map { p -> p.id } }
        listOf("One", "Two", "Three").forEach { n -> controller { it.saveLocal(n, "ztest") }; Thread.sleep(5) }
        val ids = controller { it.presets.value.map { p -> p.id } } - old.toSet()
        try {
            assertEquals(3, ids.size)
            scenario.onActivity { ViewModelProvider(it)[ControllerModel::class.java].controller.saveSetlists(listOf(Setlist("t", "Gig", ids.map { id -> Setlist.Song("Song " + ids.indexOf(id), id) }))) }
            rule.onNodeWithText("Preset").performClick()
            rule.onNodeWithTag("stage-t").performScrollTo().performClick(); rule.waitForIdle()
            test()
        } finally {
            scenario.onActivity { if (AppPrefs.stageLocked) AppPrefs.changeStageLocked(false) }
            controller { c -> c.saveSetlists(emptyList()); ids.forEach { c.deletePreset(it) } }
        }
    }

    @Test fun theStageStandsAloneAndMovesThroughTheSongs() = onStage {
        rule.onNodeWithText("Export").assertDoesNotExist()   // the page below is gone, not just covered
        rule.onNodeWithText("Song 0").assertExists()
        rule.onNodeWithTag("stage-main").performClick(); rule.waitForIdle(); Thread.sleep(600)
        rule.onNodeWithTag("stage-main").performClick()
        rule.onNodeWithText("Song 1").assertExists()
        rule.onNodeWithTag("stage-main").performClick()      // a bounce, not a third press
        rule.onNodeWithText("Song 1").assertExists()
        scenario.recreate()
        rule.onNodeWithText("Song 1").assertExists()
    }

    @Test fun footswitchKeysReachTheStageWhateverHasTheFocus() = onStage {
        val i = InstrumentationRegistry.getInstrumentation()
        for (key in listOf(KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)) { i.sendKeyDownUpSync(key); rule.waitForIdle() }
        rule.onNodeWithText("Song 2").assertExists()
        // a finger on the screen puts Android back in touch mode: the next press must still count
        i.setInTouchMode(true); rule.waitForIdle()
        i.sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_UP); rule.waitForIdle()
        rule.onNodeWithText("Song 1").assertExists()
        val before = controller { it.state.value.amp[32] and 64 }
        i.sendKeyDownUpSync(KeyEvent.KEYCODE_B); rule.waitForIdle()
        assertNotEquals(before, controller { it.state.value.amp[32] and 64 })
        rule.onNodeWithTag("stage-boost").performClick(); rule.waitForIdle()
        assertEquals(before, controller { it.state.value.amp[32] and 64 })
    }

    @Test fun backLeavesTheStageOnlyWhenUnlocked() = onStage {
        rule.onNodeWithTag("stage-lock").performClick()
        Espresso.pressBack(); rule.onNodeWithTag("stage-main").assertExists()
        rule.onNodeWithTag("stage-lock").performClick()
        Espresso.pressBack(); rule.onNodeWithTag("stage-main").assertDoesNotExist()
        rule.onNodeWithText("Export").assertExists()
    }

    @Test fun theGridLoadsATile() = onStage {
        rule.onNodeWithTag("stage-grid").performClick()
        rule.onNodeWithText("Song 2").performClick(); rule.waitForIdle()
        assertEquals(controller { it.setlists.value.single().songs[2].presetId }, controller { it.currentPreset.value })
    }
}
