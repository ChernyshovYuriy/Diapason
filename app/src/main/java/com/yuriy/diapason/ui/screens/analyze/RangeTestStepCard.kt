package com.yuriy.diapason.ui.screens.analyze

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yuriy.diapason.R
import com.yuriy.diapason.analyzer.RangeTest
import com.yuriy.diapason.ui.screens.comparison.formatTime

/**
 * The range-test exercise running now, with its countdown — styled like the warm-up's
 * running step so the two guided flows read the same.
 */
@Composable
fun RangeTestStepCard(step: RangeTest.Step, secondsLeft: Int, modifier: Modifier = Modifier) {
    val (titleRes, bodyRes) = step.strings()
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = stringResource(
                    R.string.range_test_step_format,
                    step.ordinal + 1,
                    RangeTest.STEPS.size,
                    stringResource(titleRes),
                    formatTime(secondsLeft),
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(bodyRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.range_test_auto_advance),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

/**
 * What the singer can press during a range test. Deliberately not the pulsing red Stop of a
 * free recording: that invited ending the test after the first held note.
 *
 * @param onCancel null where the screen already has its own way out.
 */
@Composable
fun RangeTestControls(
    step: RangeTest.Step,
    canAdvance: Boolean,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    onCancel: (() -> Unit)? = null,
) {
    val isLastStep = step == RangeTest.STEPS.last()
    Column(modifier = modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        OutlinedButton(
            onClick = onNext,
            enabled = canAdvance,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
        ) {
            Text(
                text = stringResource(if (isLastStep) R.string.range_test_btn_finish else R.string.range_test_btn_next),
                style = MaterialTheme.typography.titleMedium,
            )
            Icon(
                imageVector = if (isLastStep) Icons.Filled.Check else Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = null,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        if (onCancel != null) {
            TextButton(onClick = onCancel, modifier = Modifier.padding(top = 4.dp)) {
                Text(stringResource(R.string.range_test_btn_cancel))
            }
        }
    }
}

/**
 * Cancel test pressed with enough sung for a result. "Use what I sang" leads: most cancels
 * are a restart, and a take with enough in it is worth keeping. Tapping outside or Back
 * means "not yet" — the test goes on.
 */
@Composable
fun RangeTestCancelDialog(
    onUse: () -> Unit,
    onDiscard: () -> Unit,
    onKeepSinging: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onKeepSinging,
        title = { Text(stringResource(R.string.range_test_cancel_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.range_test_cancel_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Button(onClick = onUse, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.range_test_cancel_use))
                }
                OutlinedButton(onClick = onKeepSinging, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.range_test_cancel_keep_singing))
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDiscard) { Text(stringResource(R.string.range_test_cancel_discard)) }
        },
    )
}

/** Title and instruction of each [RangeTest.Step]. */
private fun RangeTest.Step.strings(): Pair<Int, Int> = when (this) {
    RangeTest.Step.ComfortableNote -> R.string.range_test_step_note_title to R.string.range_test_step_note_body
    RangeTest.Step.Song -> R.string.range_test_step_song_title to R.string.range_test_step_song_body
    RangeTest.Step.SlideUp -> R.string.range_test_step_up_title to R.string.range_test_step_up_body
    RangeTest.Step.SlideDown -> R.string.range_test_step_down_title to R.string.range_test_step_down_body
}
