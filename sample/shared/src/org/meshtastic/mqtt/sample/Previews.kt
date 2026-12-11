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

// -- Previews --

@Preview
@Composable
fun MqttTopBarPreview() {
    MaterialExpressiveTheme(colorScheme = MeshDarkColors) {
        Surface {
            MqttTopBar(
                connectionState = ConnectionState.Connected,
                scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior(rememberTopAppBarState()),
            )
        }
    }
}

@Preview
@Composable
fun ConnectionCardPreview() {
    MaterialExpressiveTheme(colorScheme = MeshDarkColors) {
        Surface(Modifier.padding(16.dp)) {
            ConnectionCard(MqttSampleState(), MqttSampleViewModel())
        }
    }
}

@Preview
@Composable
fun SubscribeCardPreview() {
    val state =
        MqttSampleState(
            activeSubscriptions = setOf("msh/US/2/e/LongFast/#"),
        )
    MaterialExpressiveTheme(colorScheme = MeshDarkColors) {
        Surface(Modifier.padding(16.dp)) {
            SubscribeCard(state, MqttSampleViewModel())
        }
    }
}

@Preview
@Composable
fun PublishCardPreview() {
    MaterialExpressiveTheme(colorScheme = MeshDarkColors) {
        Surface(Modifier.padding(16.dp)) {
            PublishCard(MqttSampleState(), MqttSampleViewModel())
        }
    }
}

@Preview
@Composable
fun EmptyMessagesPreview() {
    MaterialExpressiveTheme(colorScheme = MeshDarkColors) {
        Surface(Modifier.padding(16.dp)) {
            EmptyMessages(connecting = false, modifier = Modifier.fillMaxWidth().height(200.dp))
        }
    }
}

@Preview
@Composable
fun MeshtasticRowPreview() {
    val msg =
        DisplayMessage(
            id = 1L,
            topic = "msh/US/2/e/LongFast/!12345678",
            payload = "",
            rawUtf8 = "",
            receivedAt =
                kotlin.time.TimeSource.Monotonic
                    .markNow(),
            qos = QoS.AT_MOST_ONCE,
            retained = false,
            meshtastic =
                MeshtasticInfo(
                    gatewayId = "!12345678",
                    channelId = "LongFast",
                    from = "!12345678",
                    to = "^all",
                    packetId = "123",
                    portnum = "TEXT_MESSAGE_APP",
                    payloadText = "Hello Meshtastic!",
                    hopLimit = 3,
                    rxRssi = -50,
                    rxSnr = 10.0f,
                    isEncrypted = false,
                ),
        )
    MaterialExpressiveTheme(colorScheme = MeshDarkColors) {
        Surface {
            MessageRow(msg, showRaw = false)
        }
    }
}

@Preview
@Composable
fun GenericRowPreview() {
    val msg =
        DisplayMessage(
            id = 2L,
            topic = "home/livingroom/temperature",
            payload = "21.5°C",
            rawUtf8 = "21.5°C",
            receivedAt =
                kotlin.time.TimeSource.Monotonic
                    .markNow(),
            qos = QoS.AT_LEAST_ONCE,
            retained = true,
        )
    MaterialExpressiveTheme(colorScheme = MeshDarkColors) {
        Surface {
            MessageRow(msg, showRaw = false)
        }
    }
}

@Preview
@Composable
fun RawRowPreview() {
    val msg =
        DisplayMessage(
            id = 3L,
            topic = "home/livingroom/temperature",
            payload = "21.5°C",
            rawUtf8 = "21.5°C",
            receivedAt =
                kotlin.time.TimeSource.Monotonic
                    .markNow(),
            qos = QoS.AT_LEAST_ONCE,
            retained = true,
        )
    MaterialExpressiveTheme(colorScheme = MeshDarkColors) {
        Surface {
            MessageRow(msg, showRaw = true)
        }
    }
}
