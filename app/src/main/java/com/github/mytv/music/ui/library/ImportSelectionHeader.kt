package com.github.mytv.music.ui.library

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.github.mytv.music.ui.components.SectionLabel

@Composable
internal fun ImportSelectionHeader(
    summary: String,
    actionLabel: String,
    onAction: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    SectionLabel(summary, modifier) {
        TextButton(onClick = onAction, enabled = enabled) { Text(actionLabel) }
    }
}
