/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package org.meshtastic.mqtt.sample

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalToggleButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.window.core.layout.WindowWidthSizeClass
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.meshtastic.mqtt.ConnectionState
import org.meshtastic.mqtt.QoS

// -- Cards --

@Composable
internal fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                trailing?.invoke()
            }
            content()
        }
    }
}

@Composable
internal fun ConnectionCard(
    state: MqttSampleState,
    viewModel: MqttSampleViewModel,
) {
    val connected = state.connectionState is ConnectionState.Connected
    val connecting =
        state.connectionState is ConnectionState.Connecting ||
            state.connectionState is ConnectionState.Reconnecting
    val fieldsEnabled = !connected && !connecting
    SectionCard(title = "Connection") {
        ConnectionField("Broker URI", state.brokerUri, viewModel::updateBrokerUri, fieldsEnabled, Modifier.fillMaxWidth())
        ConnectionField("Client ID", state.clientId, viewModel::updateClientId, fieldsEnabled, Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ConnectionField("User", state.username, viewModel::updateUsername, fieldsEnabled, Modifier.weight(1f))
            ConnectionField("Password", state.password, viewModel::updatePassword, fieldsEnabled, Modifier.weight(1f))
        }
        Button(
            onClick = { if (connected) viewModel.disconnect() else viewModel.connect() },
            enabled = !connecting,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            shape = MaterialTheme.shapes.large,
            contentPadding = ButtonDefaults.ContentPadding,
        ) {
            if (connecting) {
                LoadingIndicator(modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
            }
            Text(
                when (state.connectionState) {
                    is ConnectionState.Connected -> "Disconnect"
                    is ConnectionState.Connecting -> "Connecting…"
                    is ConnectionState.Reconnecting -> "Reconnecting…"
                    is ConnectionState.Disconnected -> "Connect"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun ConnectionField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    modifier: Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
    )
}

@Composable
internal fun SubscribeCard(
    state: MqttSampleState,
    viewModel: MqttSampleViewModel,
) {
    SectionCard(
        title = "Subscribe",
        trailing = {
            if (state.activeSubscriptions.isNotEmpty()) {
                Badge("${state.activeSubscriptions.size} active", MeshGreen)
            }
        },
    ) {
        OutlinedTextField(
            value = state.subscribeTopic,
            onValueChange = viewModel::updateSubscribeTopic,
            label = { Text("Topic Filter") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
        )
        QosChipRow(state.subscribeQos, viewModel::updateSubscribeQos)
        FilledTonalButton(
            onClick = viewModel::subscribe,
            enabled = state.connectionState is ConnectionState.Connected,
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
        ) { Text("Subscribe", fontWeight = FontWeight.SemiBold) }
        if (state.activeSubscriptions.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                state.activeSubscriptions.forEach { topic ->
                    ListItem(
                        headlineContent = {
                            Text(topic, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        trailingContent = {
                            TextButton(onClick = { viewModel.unsubscribe(topic) }) { Text("Remove") }
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
        }
    }
}

@Composable
internal fun PublishCard(
    state: MqttSampleState,
    viewModel: MqttSampleViewModel,
) {
    SectionCard(title = "Publish") {
        OutlinedTextField(
            value = state.publishTopic,
            onValueChange = viewModel::updatePublishTopic,
            label = { Text("Topic") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
        )
        OutlinedTextField(
            value = state.publishMessage,
            onValueChange = viewModel::updatePublishMessage,
            label = { Text("Payload") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
        )
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            QosChipRow(state.publishQos, viewModel::updatePublishQos, modifier = Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = state.publishRetain, onCheckedChange = viewModel::updatePublishRetain)
                Text("Retain", style = MaterialTheme.typography.labelMedium)
            }
        }
        FilledTonalButton(
            onClick = viewModel::publish,
            enabled = state.connectionState is ConnectionState.Connected,
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
        ) { Text("Send", fontWeight = FontWeight.SemiBold) }
    }
}

@Composable
internal fun QosChipRow(
    selected: QoS,
    onSelect: (QoS) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Expressive: true ButtonGroup — tight connected row with shape
    // morphing on press. Delegates interaction to toggleableItem.
    ButtonGroup(
        overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState) },
        modifier = modifier,
    ) {
        QoS.entries.forEach { q ->
            toggleableItem(
                checked = selected == q,
                label = "QoS ${q.ordinal}",
                onCheckedChange = { if (it) onSelect(q) },
                weight = 1f,
            )
        }
    }
}
