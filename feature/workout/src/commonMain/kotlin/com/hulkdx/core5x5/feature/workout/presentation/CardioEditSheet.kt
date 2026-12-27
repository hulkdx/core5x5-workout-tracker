package com.hulkdx.core5x5.feature.workout.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import com.hulkdx.core5x5.core.ui.components.AppHomeStartButton
import com.hulkdx.core5x5.core.ui.theme.AppColors
import com.hulkdx.core5x5.core.ui.theme.AppEditTokens as Edit
import com.hulkdx.core5x5.core.ui.theme.AppHomeTokens as Home

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CardioEditSheet(
    draft: CardioEditUiState,
    logged: Boolean,
    onChange: (String, String) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onRemove: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetGesturesEnabled = false,
        containerColor = Edit.Sheet,
        contentColor = Home.Primary,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Edit.Inset),
            verticalArrangement = Arrangement.spacedBy(Edit.Gap),
        ) {
            Text(if (logged) "Edit cardio" else "Log cardio", style = Edit.Title)
            OutlinedTextField(
                value = draft.minutes,
                onValueChange = { onChange(it, draft.speed) },
                label = { Text("Time") },
                suffix = { Text("min") },
                singleLine = true,
                enabled = !draft.isSaving,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth().testTag("cardio-minutes"),
            )
            OutlinedTextField(
                value = draft.speed,
                onValueChange = { onChange(draft.minutes, it) },
                label = { Text("Speed") },
                suffix = { Text("km/h") },
                singleLine = true,
                enabled = !draft.isSaving,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth().testTag("cardio-speed"),
            )
            val valid = draft.toLog() != null
            if (draft.hasSaveError) {
                Text("Unable to save cardio. Try again.", color = AppColors.Destructive, style = Edit.Body)
            } else if (!valid && draft.minutes.isNotEmpty() && draft.speed.isNotEmpty()) {
                Text("Enter positive whole minutes and a speed above zero.", color = Home.Secondary, style = Edit.Body)
            }
            AppHomeStartButton(
                label = "Save",
                onClick = onSave,
                enabled = valid && !draft.isSaving,
                modifier = Modifier.testTag("save-cardio"),
            )
            TextButton(onClick = onDismiss, enabled = !draft.isSaving, modifier = Modifier.fillMaxWidth()) {
                Text("Cancel", color = Home.Primary)
            }
            if (logged) {
                TextButton(onClick = onRemove, enabled = !draft.isSaving, modifier = Modifier.fillMaxWidth()) {
                    Text("Remove cardio", color = AppColors.Destructive)
                }
            }
        }
    }
}
