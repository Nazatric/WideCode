package app.ocmobile.widecode.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ocmobile.widecode.recovery.DEFAULT_CHAIN_KEY
import app.ocmobile.widecode.recovery.FallbackTarget
import app.ocmobile.widecode.recovery.ProviderHealthSnapshot
import app.ocmobile.widecode.recovery.RecoveryJson
import app.ocmobile.widecode.recovery.RecoveryPolicy
import app.ocmobile.widecode.recovery.RecoveryTargetStatus
import app.ocmobile.widecode.recovery.healthSummary
import kotlinx.serialization.json.JsonPrimitive

/**
 * Settings screen for the recovery policy: the fallback chain, the switches that decide whether the app may fail over
 * at all, and the live health of every target the engine has seen.
 *
 * The chain is edited locally and written back with one PUT, so a half-typed provider id never reaches the engine.
 */
@Composable
fun FallbackChainSettingsScreen(
    policy: RecoveryPolicy?,
    targets: List<RecoveryTargetStatus>,
    onSave: (RecoveryPolicy) -> Unit,
    onResetHealth: (String?) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    nowMs: Long = System.currentTimeMillis(),
) {
    var enabled by remember(policy) { mutableStateOf(policy?.enabled ?: true) }
    var preferLocal by remember(policy) { mutableStateOf(policy?.preferLocalOnOffline ?: true) }
    var pinFallback by remember(policy) { mutableStateOf(policy?.pinFallbackForSession ?: false) }
    var chunkTimeout by remember(policy) {
        mutableStateOf((policy?.chunkTimeoutMs ?: 45_000L).toString())
    }
    var chains by remember(policy) {
        mutableStateOf(policy?.fallbackChains?.mapValues { it.value.toMutableList() }?.toMutableMap() ?: mutableMapOf())
    }
    var adding by remember { mutableStateOf<String?>(null) }

    fun save() {
        val merged = chains.mapValues { (_, entries) ->
            entries.mapIndexed { index, target -> target.copy(priority = index) }
        }
        onSave(
            (policy ?: RecoveryPolicy()).copy(
                enabled = enabled,
                preferLocalOnOffline = preferLocal,
                pinFallbackForSession = pinFallback,
                chunkTimeoutMs = chunkTimeout.toLongOrNull()?.coerceAtLeast(1_000L) ?: 45_000L,
                fallbackChains = merged,
            ),
        )
    }

    Column(modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Back") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { save() }) { Text("Save") }
        }
        Text("Recovery", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))

        SettingSwitch(
            title = "Automatic recovery",
            subtitle = "Retry, refresh credentials, compact, and fail over without asking",
            checked = enabled,
            onChange = { enabled = it },
        )
        SettingSwitch(
            title = "Prefer local models offline",
            subtitle = "Use a loopback provider instead of failing while the device has no network",
            checked = preferLocal,
            onChange = { preferLocal = it },
        )
        SettingSwitch(
            title = "Pin the fallback model",
            subtitle = "Keep the model a step switched to for the rest of the session",
            checked = pinFallback,
            onChange = { pinFallback = it },
        )

        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = chunkTimeout,
            onValueChange = { chunkTimeout = it.filter(Char::isDigit).take(6) },
            label = { Text("Stalled-stream timeout (ms)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(20.dp))
        HorizontalDivider()
        Spacer(Modifier.height(12.dp))
        Text("Fallback chains", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "Ordered models to try when one cannot finish. \"*\" applies to every provider; a provider id overrides it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        chains.forEach { (key, entries) ->
            ChainCard(
                chainKey = key,
                entries = entries,
                onAdd = { adding = key },
                onRemove = { index ->
                    val next = entries.toMutableList().also { it.removeAt(index) }
                    chains = chains.toMutableMap().also { if (next.isEmpty()) it.remove(key) else it[key] = next }
                },
                onMove = { from, to ->
                    val next = entries.toMutableList()
                    if (to in next.indices) {
                        val item = next.removeAt(from)
                        next.add(to, item)
                        chains = chains.toMutableMap().also { it[key] = next }
                    }
                },
            )
            Spacer(Modifier.height(8.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { adding = DEFAULT_CHAIN_KEY }) { Text("Add default chain") }
            if (chains.isNotEmpty()) TextButton(onClick = { chains = mutableMapOf() }) { Text("Clear chains") }
        }

        Spacer(Modifier.height(20.dp))
        HorizontalDivider()
        Spacer(Modifier.height(12.dp))
        Text("Provider health", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            healthSummaryOf(targets, nowMs),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        targets.forEach { target ->
            HealthRow(target = target, nowMs = nowMs, onReset = { onResetHealth(target.targetKey) })
            Spacer(Modifier.height(6.dp))
        }
        if (targets.isNotEmpty()) {
            TextButton(onClick = { onResetHealth(null) }) { Text("Clear every cooldown") }
        }
        Spacer(Modifier.height(24.dp))
    }

    val addingKey = adding
    if (addingKey != null) {
        AddTargetDialog(
            chainKey = addingKey,
            onDismiss = { adding = null },
            onAdd = { providerID, modelID ->
                val entry = FallbackTarget(providerID = providerID, modelID = modelID)
                val current = chains[addingKey]?.toMutableList() ?: mutableListOf()
                current.add(entry)
                chains = chains.toMutableMap().also { it[addingKey] = current }
                adding = null
            },
        )
    }
}

private fun healthSummaryOf(targets: List<RecoveryTargetStatus>, nowMs: Long): String =
    app.ocmobile.widecode.recovery.RecoveryUiState(targets = targets).healthSummary(nowMs)

@Composable
private fun ChainCard(
    chainKey: String,
    entries: List<FallbackTarget>,
    onAdd: () -> Unit,
    onRemove: (Int) -> Unit,
    onMove: (Int, Int) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            if (chainKey == DEFAULT_CHAIN_KEY) "Default chain" else chainKey,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
        )
        entries.forEachIndexed { index, target ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    "${index + 1}. ${target.providerID} / ${target.modelID}",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onMove(index, index - 1) }, enabled = index > 0) { Text("Up") }
                TextButton(onClick = { onMove(index, index + 1) }, enabled = index < entries.lastIndex) { Text("Down") }
                TextButton(onClick = { onRemove(index) }) { Text("Remove") }
            }
        }
        TextButton(onClick = onAdd) { Text("Add model") }
    }
}

@Composable
private fun HealthRow(target: RecoveryTargetStatus, nowMs: Long, onReset: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.weight(1f)) {
            Text(target.label, style = MaterialTheme.typography.bodyMedium)
            val subtitle = buildString {
                append(target.stateLabel(nowMs))
                if (target.consecutiveFailures > 0) append(" · ${target.consecutiveFailures} failures")
                target.lastFailureClass?.let { append(" · ") }
                target.lastFailureClass?.let { append(app.ocmobile.widecode.recovery.FailureClasses.label(it)) }
            }
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = onReset) { Text("Reset") }
    }
}

@Composable
private fun SettingSwitch(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun AddTargetDialog(chainKey: String, onDismiss: () -> Unit, onAdd: (String, String) -> Unit) {
    var provider by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (chainKey == DEFAULT_CHAIN_KEY) "Add to default chain" else "Add to $chainKey") },
        text = {
            Column {
                OutlinedTextField(
                    value = provider,
                    onValueChange = { provider = it.trim() },
                    label = { Text("Provider id") },
                    singleLine = true,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it.trim() },
                    label = { Text("Model id") },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onAdd(provider, model) },
                enabled = provider.isNotBlank() && model.isNotBlank(),
            ) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Encodes a policy for logging or for putting it in a config file the user can share. */
fun RecoveryPolicy.asPrettyJson(): String =
    RecoveryJson.encodeToString(RecoveryPolicy.serializer(), this)

/** Exposed for tests: the JSON shape the PUT sends must stay a plain object, never a wrapped one. */
fun RecoveryPolicy.asJsonElement() = JsonPrimitive(asPrettyJson())
