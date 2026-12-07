package com.hulkdx.core5x5.feature.history.presentation

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.hulkdx.core5x5.core.training.domain.CompletedWorkoutRecord
import com.hulkdx.core5x5.core.ui.components.AppHistoryCard
import com.hulkdx.core5x5.core.ui.theme.AppColors
import com.hulkdx.core5x5.core.ui.theme.AppHistoryTokens as History
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collect

/** Reveal state belongs to the list so dragging another row closes the previous one. */
@Composable
fun HistorySessionRow(
    workout: CompletedWorkoutRecord,
    revealed: Boolean,
    enabled: Boolean,
    isDeleting: Boolean,
    onDragStarted: () -> Unit,
    onReveal: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    val actionWidth = with(LocalDensity.current) { History.DeleteActionWidth.toPx() }
    val anchors = remember(actionWidth) { DraggableAnchors { false at 0f; true at -actionWidth } }
    val swipe = remember(workout.id) { AnchoredDraggableState(initialValue = false, anchors = anchors) }
    SideEffect { swipe.updateAnchors(anchors) }
    val interactions = remember(workout.id) { MutableInteractionSource() }
    val dragging by interactions.collectIsDraggedAsState()
    var settling by remember(workout.id) { mutableStateOf(false) }
    val currentOnDragStarted = rememberUpdatedState(onDragStarted)
    val currentOnReveal = rememberUpdatedState(onReveal)
    val currentEnabled = rememberUpdatedState(enabled)
    LaunchedEffect(interactions) {
        interactions.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) currentOnDragStarted.value()
        }
    }
    LaunchedEffect(revealed, enabled, actionWidth) {
        val target = revealed && enabled
        // A gesture owns the offset until release. Matching requests must not restart its fling.
        if (!dragging && swipe.targetValue != target) swipe.animateTo(target, spring())
    }
    val fling = remember(swipe, actionWidth) {
        object : FlingBehavior {
            override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
                val showDelete = currentEnabled.value && swipe.requireOffset() < -actionWidth / 2f
                currentOnReveal.value(showDelete)
                settling = true
                try {
                    // Keep the design's distance threshold, but carry the finger's velocity into settling.
                    // anchoredDraggable owns mutual exclusion and clamps every scrollBy to the anchors.
                    animate(
                        initialValue = swipe.requireOffset(),
                        targetValue = if (showDelete) -actionWidth else 0f,
                        initialVelocity = initialVelocity,
                        animationSpec = spring(),
                    ) { value, _ -> scrollBy(value - swipe.requireOffset()) }
                } finally {
                    settling = false
                }
                return 0f
            }
        }
    }
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(History.CardRadius))) {
        Row(
            modifier = Modifier.matchParentSize().background(AppColors.Destructive),
            horizontalArrangement = Arrangement.Absolute.Right,
        ) {
            // Covered actions are decorative until the swipe has settled open.
            val actionSemantics = if (revealed && enabled) Modifier.semantics {
                contentDescription = "Delete ${workout.displayName()}, ${workout.detailDateLabel()}"
            } else Modifier.clearAndSetSemantics {}
            TextButton(
                onClick = onDelete,
                enabled = revealed && enabled,
                colors = ButtonDefaults.textButtonColors(contentColor = Color.White, disabledContentColor = Color.White),
                modifier = Modifier.width(History.DeleteActionWidth).fillMaxHeight()
                    .then(actionSemantics).testTag("history-swipe-delete:${workout.id}"),
            ) {
                Text("Delete")
            }
        }
        Box(
            Modifier.absoluteOffset { IntOffset(swipe.requireOffset().roundToInt(), 0) }
                .anchoredDraggable(
                    state = swipe,
                    orientation = Orientation.Horizontal,
                    reverseDirection = false,
                    enabled = enabled,
                    interactionSource = interactions,
                    startDragImmediately = settling || swipe.isAnimationRunning,
                    flingBehavior = fling,
                ),
        ) {
            AppHistoryCard(
                modifier = Modifier.testTag("history-workout:${workout.id}").semantics {
                    stateDescription = when {
                        isDeleting -> "Deleting workout"
                        revealed -> "Delete revealed"
                        else -> "Delete hidden"
                    }
                    customActions = if (enabled) listOf(
                        CustomAccessibilityAction(if (revealed) "Hide Delete" else "Show Delete") {
                            onReveal(!revealed)
                            true
                        },
                    ) else emptyList()
                },
                weekday = workout.weekdayLabel(),
                day = workout.dayLabel(),
                fullDate = workout.detailDateLabel(),
                title = workout.displayName(),
                summary = workout.sessionSummary(),
                duration = workout.durationLabel(),
                trailingContent = {
                    if (isDeleting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp).clearAndSetSemantics {},
                            color = History.Action,
                        )
                    }
                },
            )
        }
    }
}
