package app.ocmobile.widecode.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ocmobile.widecode.recovery.RecoveryBanner
import app.ocmobile.widecode.recovery.RecoveryUiState

/**
 * The one place the app says what recovery is doing.
 *
 * Design rules: a small status dot and two lines of text, no illustration, no motion, no emoji. The action button is
 * whatever is useful in that state — "Resume" while paused offline, "Fix sign-in" while a human is needed, "Dismiss"
 * for informational states — and the whole banner disappears when the step resolved.
 */
@Composable
fun RecoveryStatusBanner(
    state: RecoveryUiState,
    onResume: (String?) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!state.showsBanner) return
    val accent = accentFor(state.banner)
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        color = accent.copy(alpha = 0.14f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 0.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(modifier = Modifier.size(8.dp), shape = CircleShape, color = accent) {}
                Text(
                    text = state.headline ?: defaultHeadline(state.banner),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            val detail = state.detail
            if (!detail.isNullOrBlank()) {
                Spacer(Modifier.size(4.dp))
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.size(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                when (state.banner) {
                    RecoveryBanner.NEEDS_USER -> TextButton(onClick = onOpenSettings) { Text("Fix sign-in") }
                    RecoveryBanner.OFFLINE_PAUSED -> TextButton(onClick = { onResume(state.resumableSessions.firstOrNull()) }) {
                        Text("Resume now")
                    }
                    RecoveryBanner.EXHAUSTED -> {
                        TextButton(onClick = { onResume(state.resumableSessions.firstOrNull()) }) { Text("Retry step") }
                        TextButton(onClick = onOpenSettings) { Text("Settings") }
                    }
                    else -> Unit
                }
                TextButton(onClick = onDismiss) { Text("Dismiss") }
            }
        }
    }
}

private fun defaultHeadline(banner: RecoveryBanner): String = when (banner) {
    RecoveryBanner.RETRYING -> "Retrying"
    RecoveryBanner.SWITCHED -> "Switched model"
    RecoveryBanner.OFFLINE_PAUSED -> "Waiting for a connection"
    RecoveryBanner.NEEDS_USER -> "Sign-in required"
    RecoveryBanner.EXHAUSTED -> "A step could not continue"
    RecoveryBanner.NONE -> ""
}

/** Colour per state: warning-ish for human action, neutral for progress. */
@Composable
private fun accentFor(banner: RecoveryBanner): Color = when (banner) {
    RecoveryBanner.NEEDS_USER -> MaterialTheme.colorScheme.error
    RecoveryBanner.EXHAUSTED -> MaterialTheme.colorScheme.error
    RecoveryBanner.OFFLINE_PAUSED -> MaterialTheme.colorScheme.tertiary
    RecoveryBanner.RETRYING -> MaterialTheme.colorScheme.primary
    RecoveryBanner.SWITCHED -> MaterialTheme.colorScheme.secondary
    RecoveryBanner.NONE -> MaterialTheme.colorScheme.surfaceVariant
}
