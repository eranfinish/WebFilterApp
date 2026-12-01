package com.webfilter.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.webfilter.agent.R
import com.webfilter.agent.model.UserEntry
import com.webfilter.agent.model.UserKind
import com.webfilter.agent.sync.SyncStatus
import com.webfilter.hubclient.HubState
import java.text.DateFormat
import java.util.Date

enum class Screen { NOT_DEVICE_OWNER, CHILD_MANAGED, PARENT }

data class ParentUiState(
    val screen: Screen,
    val users: List<UserEntry> = emptyList(),
    val policyLines: List<String> = emptyList(),
    val currentUserId: Int = 0,
    /** Resource id of a message to show (success or error), or null. */
    val messageRes: Int? = null,
    /** The link to the parents' computer; null where it does not apply. */
    val hub: SyncStatus? = null,
)

/** The whole UI is Hebrew and forced right-to-left, whatever the device locale is. */
@Composable
fun HebrewRtl(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        MaterialTheme { Surface(Modifier.fillMaxSize()) { content() } }
    }
}

@Composable
fun AgentApp(
    state: ParentUiState,
    onCreate: (String) -> Unit,
    onStart: (Int) -> Unit,
    onSwitch: (Int) -> Unit,
    onRefresh: () -> Unit,
    onPair: () -> Unit = {},
) {
    HebrewRtl {
        when (state.screen) {
            Screen.NOT_DEVICE_OWNER -> Message(R.string.not_device_owner)
            Screen.CHILD_MANAGED -> Message(R.string.child_managed)
            Screen.PARENT -> ParentScreen(state, onCreate, onStart, onSwitch, onRefresh, onPair)
        }
    }
}

@Composable
private fun Message(res: Int) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(res), Modifier.padding(top = 12.dp))
    }
}

@Composable
fun ParentScreen(
    state: ParentUiState,
    onCreate: (String) -> Unit,
    onStart: (Int) -> Unit,
    onSwitch: (Int) -> Unit,
    onRefresh: () -> Unit,
    onPair: () -> Unit = {},
) {
    var name by rememberSaveable { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text(stringResource(R.string.parent_title), style = MaterialTheme.typography.headlineMedium) }
        state.messageRes?.let { res ->
            item { Text(stringResource(res)) }
        }
        item { HubCard(state.hub, onPair) }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.create_child_title), style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = name, onValueChange = { name = it }, singleLine = true,
                        label = { Text(stringResource(R.string.child_name_label)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(onClick = { onCreate(name); name = "" }) { Text(stringResource(R.string.create_child)) }
                }
            }
        }
        item { Text(stringResource(R.string.users_title), style = MaterialTheme.typography.titleMedium) }
        items(state.users, key = { it.serial }) { u ->
            UserRow(u, u.userId == state.currentUserId, onStart, onSwitch)
        }
        item { OutlinedButton(onClick = onRefresh) { Text(stringResource(R.string.refresh)) } }
        item { Text(stringResource(R.string.policy_title), style = MaterialTheme.typography.titleMedium) }
        items(state.policyLines) { PolicyLine(it) }
    }
}

private fun kindRes(k: UserKind) = when (k) {
    UserKind.PARENT -> R.string.kind_parent
    UserKind.OUR_CHILD -> R.string.kind_our_child
    UserKind.OUR_CHILD_PENDING -> R.string.kind_our_child_pending
    UserKind.UNMANAGED -> R.string.kind_unmanaged
}

@Composable
private fun UserRow(u: UserEntry, isCurrent: Boolean, onStart: (Int) -> Unit, onSwitch: (Int) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val title = u.displayName ?: stringResource(R.string.user_number, u.serial)
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(stringResource(kindRes(u.kind)))
            Text(stringResource(if (u.isRunning) R.string.running else R.string.stopped))
            if (u.kind != UserKind.PARENT && !isCurrent) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onStart(u.userId) }) { Text(stringResource(R.string.start_user)) }
                    Button(onClick = { onSwitch(u.userId) }) { Text(stringResource(R.string.switch_user)) }
                }
            }
        }
    }
}

/** Policy lines are stored as "applied: x", "failed: x: reason", "missing: x" (see PolicyReport); shown in Hebrew. */
@Composable
private fun PolicyLine(line: String) {
    val (res, rest) = when {
        line.startsWith("applied: ") -> R.string.policy_applied to line.removePrefix("applied: ")
        line.startsWith("failed: ") -> R.string.policy_failed to line.removePrefix("failed: ").substringBefore(": ")
        line.startsWith("missing: ") -> R.string.policy_missing to line.removePrefix("missing: ")
        else -> null to line
    }
    Text(if (res == null) rest else stringResource(res, rest), style = MaterialTheme.typography.bodySmall)
}

/** Paired state, last sync and revoked state of the link to the parents' computer. */
@Composable
fun HubCard(status: SyncStatus?, onPair: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.hub_title), style = MaterialTheme.typography.titleMedium)
            when {
                status == null || (!status.paired && !status.revoked) -> {
                    Text(stringResource(R.string.hub_not_paired))
                    Button(onClick = onPair) { Text(stringResource(R.string.hub_pair_button)) }
                }
                status.revoked -> {
                    Text(stringResource(R.string.hub_revoked))
                    Button(onClick = onPair) { Text(stringResource(R.string.hub_repair_button)) }
                }
                else -> {
                    Text(stringResource(R.string.hub_paired, status.hubName ?: status.hubAddress ?: ""))
                    Text(
                        stringResource(
                            when (status.state) {
                                HubState.Connected -> R.string.hub_state_connected
                                HubState.Offline -> R.string.hub_state_offline
                                else -> R.string.hub_state_connecting
                            },
                        ),
                    )
                }
            }
            if (status != null && (status.paired || status.revoked)) {
                val at = status.lastSnapshotAtMillis
                val version = status.snapshotVersion
                if (at != null && version != null) {
                    val text = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(at))
                    Text(stringResource(R.string.hub_last_sync, text, version), style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(stringResource(R.string.hub_never_synced), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
