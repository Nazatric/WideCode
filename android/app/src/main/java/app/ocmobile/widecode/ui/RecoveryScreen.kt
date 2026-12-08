package app.ocmobile.widecode.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.ocmobile.Graph
import app.ocmobile.widecode.recovery.RecoveryRepository
import kotlinx.coroutines.launch

/**
 * The recovery screen: what the engine is doing about a failed step, and the settings that decide what it may do.
 *
 * Reads [RecoveryRepository] from the process graph so the same state the notifications and the wake worker see is the
 * one on screen; every action is a suspend call into the recovery routes, and the screen stays usable while the server is
 * starting (the repository reports failure instead of throwing).
 */
@Composable
fun RecoveryScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    if (!Graph.isPrefsReady()) return
    val repository: RecoveryRepository = Graph.recovery
    val state by repository.state.collectAsState()
    val scope = rememberCoroutineScope()

    Column(modifier = modifier.fillMaxSize()) {
        RecoveryStatusBanner(
            state = state,
            onResume = { sessionID -> sessionID?.let { id -> scope.launch { repository.resume(id) } } },
            onOpenSettings = onBack,
            onDismiss = { repository.dismissBanner() },
            modifier = Modifier.padding(top = 4.dp),
        )
        FallbackChainSettingsScreen(
            policy = state.policy,
            targets = state.targets,
            onSave = { policy -> scope.launch { repository.savePolicy(policy) } },
            onResetHealth = { key -> scope.launch { repository.resetHealth(key) } },
            onBack = onBack,
        )
    }
}

/** Title used by the settings entry that opens [RecoveryScreen]. */
const val RECOVERY_SCREEN_TITLE = "Recovery"

/** Short subtitle for that settings row. */
const val RECOVERY_SCREEN_SUBTITLE = "Fallback chain, cooldowns, and provider health"

