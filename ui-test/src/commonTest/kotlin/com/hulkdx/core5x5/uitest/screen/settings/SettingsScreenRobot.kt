@file:OptIn(ExperimentalTestApi::class)

package com.hulkdx.core5x5.uitest.screen.settings

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.*
import com.hulkdx.core5x5.core.preferences.domain.Appearance
import com.hulkdx.core5x5.core.preferences.domain.WeightUnit
import com.hulkdx.core5x5.uitest.AppUiTest
import kotlin.test.assertEquals

fun launchSettingsScreen(
    app: AppUiTest,
    waitForPreferences: Boolean = true,
    actions: SettingsScreenRobot.() -> Unit,
): SettingsScreenRobot {
    app.awaitNode(hasTestTag("tab:SETTINGS")).performClick()
    app.awaitNode(hasTestTag("settings"))
    if (waitForPreferences) app.awaitNode(hasTestTag("settings-units") and isEnabled())
    return SettingsScreenRobot(app).apply(actions)
}

class SettingsScreenRobot(private val app: AppUiTest) {
    fun openAppearance() { app.awaitNode(hasTestTag("settings-appearance") and isEnabled()).performScrollTo().performClick() }
    fun chooseAppearance(appearance: Appearance, waitForSave: Boolean = true) {
        app.awaitNode(hasTestTag("settings-appearance:${appearance.name}") and isEnabled()).performClick()
        if (waitForSave) app.awaitAbsent("settings-dialog")
    }
    fun openUnits() { app.awaitNode(hasTestTag("settings-units") and isEnabled()).performScrollTo().performClick() }
    fun cancelUnits() {
        app.awaitNode(hasTestTag("settings-cancel")).performScrollTo().performClick()
        app.awaitAbsent("settings-dialog")
    }
    fun retryPreferences() { app.awaitNode(hasText("Try Again")).performScrollTo().performClick() }
    fun chooseUnit(unit: WeightUnit, waitForSave: Boolean = true) {
        app.awaitNode(hasTestTag("settings-unit:${unit.name}") and isEnabled()).performClick()
        if (waitForSave) app.awaitAbsent("settings-dialog")
    }
    fun returnToToday() { app.awaitNode(hasTestTag("tab:TODAY")).performClick() }
    fun openAbout() { app.awaitNode(hasTestTag("settings-about")).performScrollTo().performClick() }
    fun openLicense() { app.awaitNode(hasTestTag("settings-license")).performScrollTo().performClick() }
    fun backToAbout() { app.awaitNode(hasTestTag("settings-back-about")).performScrollTo().performClick() }
    fun openRepository() { app.awaitNode(hasTestTag("settings-repository")).performScrollTo().performClick() }
    fun closeAbout() { app.awaitNode(hasTestTag("settings-close")).performScrollTo().performClick() }
    fun openPrivacy() { app.awaitNode(hasTestTag("settings-privacy")).performScrollTo().performClick() }
    fun toggleNotifications() { app.awaitNode(hasText("Enable") and isToggleable() and isEnabled()).performScrollTo().performClick() }
    fun toggleSound() { app.awaitNode(hasText("Sound") and isToggleable() and isEnabled()).performScrollTo().performClick() }
    fun openPreciseTimingSettings() { app.awaitNode(hasTestTag("settings-precise-timing")).performScrollTo().performClick() }
    fun verify(assertions: SettingsScreenVerify.() -> Unit) = SettingsScreenVerify(app).apply(assertions)
}

class SettingsScreenVerify(private val app: AppUiTest) {
    fun appearanceSelected(appearance: Appearance) {
        app.awaitNode(hasTestTag("settings-appearance:${appearance.name}") and isEnabled()).assertIsSelected()
    }
    fun loadingShown() { app.awaitNode(hasText("Loading preferences…")).assertIsDisplayed() }
    fun loadErrorShown() { app.awaitNode(hasText("Unable to load preferences. Try again.")).assertIsDisplayed() }
    fun unitSelected(unit: WeightUnit) { app.awaitNode(hasTestTag("settings-unit:${unit.name}")).assertIsSelected() }
    fun savingBlocksUnitChangesAndCancellation() {
        for (unit in WeightUnit.entries) {
            app.ui.onNodeWithTag("settings-unit:${unit.name}").performScrollTo().assertIsNotEnabled()
        }
        app.ui.onNodeWithTag("settings-cancel").performScrollTo().assertIsNotEnabled()
        noSaveStatusText()
    }
    fun unitsShown(label: String) {
        app.awaitNode(hasTestTag("settings-units") and hasText(label, substring = true)).assertTextContains(label)
    }
    fun restControlsAbsent() {
        app.ui.onNodeWithTag("settings-rest").assertDoesNotExist()
        app.ui.onNodeWithText("Rest Timer").assertDoesNotExist()
        app.ui.onNodeWithText("WORKOUT").assertDoesNotExist()
    }
    fun failedUnitSaveRetainsSelectionForRetry() {
        app.awaitNode(hasTestTag("settings-unit:KG") and isEnabled()).assertIsSelected()
        app.ui.onNodeWithTag("settings-unit:LB").assertIsNotSelected()
        noSaveStatusText()
    }
    fun notificationSwitches(enable: Boolean, sound: Boolean, enabled: Boolean = true) {
        fun switch(label: String, checked: Boolean, interactive: Boolean) = app.awaitNode(
            hasText(label) and SemanticsMatcher.expectValue(
                SemanticsProperties.ToggleableState,
                if (checked) ToggleableState.On else ToggleableState.Off,
            ) and (if (interactive) isEnabled() else isNotEnabled()),
        )
        val enableRow = switch("Enable", enable, enabled)
        val soundRow = switch("Sound", sound, enabled && enable)
        if (enable) enableRow.assertIsOn() else enableRow.assertIsOff()
        if (sound) soundRow.assertIsOn() else soundRow.assertIsOff()
        if (enabled) enableRow.assertIsEnabled() else enableRow.assertIsNotEnabled()
        if (enabled && enable) soundRow.assertIsEnabled() else soundRow.assertIsNotEnabled()
        app.ui.onAllNodes(isToggleable() and (hasText("Enable") or hasText("Sound"))).assertCountEquals(2)
    }
    fun noSaveStatusText() {
        app.ui.onNodeWithText("Saving…").assertDoesNotExist()
        app.ui.onNodeWithText("Unable to save preferences. Try again.").assertDoesNotExist()
    }
    fun preciseTimingShown(allowed: Boolean) {
        app.awaitNode(hasTestTag("settings-precise-timing")).performScrollTo()
            .assertHasClickAction().assertIsEnabled()
            .assertTextContains(if (allowed) "Allowed" else "Not allowed")
            .assertTextContains("Rest notifications may arrive late without precise timing.")
    }
    fun preciseTimingAbsent() { app.ui.onNodeWithTag("settings-precise-timing").assertDoesNotExist() }
    fun licenseShown() { app.awaitNode(hasTestTag("settings-back-about")).performScrollTo().assertIsDisplayed() }
    fun uriOpened(uri: String) = assertEquals(uri, app.openedUris.lastOrNull())
    fun privacyOpenErrorShown() {
        val message = app.awaitNode(hasText("Couldn’t open Privacy Policy. Tap the row to retry.")).assertIsDisplayed()
        val node = message.fetchSemanticsNode()
        assertEquals(node.size.height.toFloat(), node.boundsInRoot.height, 1f, "Privacy error is clipped")
    }
    fun privacyOpenErrorCleared() {
        app.ui.onNodeWithText("Couldn’t open Privacy Policy. Tap the row to retry.").assertDoesNotExist()
    }
}
