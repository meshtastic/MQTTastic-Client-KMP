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
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

// -- Message rows --

@Composable
internal fun MessageRow(
    msg: DisplayMessage,
    showRaw: Boolean,
) {
    val meshInfo = msg.meshtastic
    val accent = meshInfo?.let { portnumColor(it) } ?: MaterialTheme.colorScheme.outline

    when {
        showRaw -> RawMessageRow(msg)
        meshInfo != null -> MeshtasticRow(msg, meshInfo, accent)
        else -> GenericRow(msg, accent)
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
}

@Composable
internal fun RawMessageRow(msg: DisplayMessage) {
    ListItem(
        overlineContent = {
            Text(msg.topic, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        headlineContent = {
            Text(
                msg.rawUtf8.ifEmpty { "(empty)" },
                fontFamily = FontFamily.Monospace,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = { Text(formatElapsed(msg.receivedAt)) },
        trailingContent = { QosRetainBadges(msg) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
internal fun MeshtasticRow(
    msg: DisplayMessage,
    info: MeshtasticInfo,
    accent: Color,
) {
    ListItem(
        leadingContent = { AccentBar(accent) },
        overlineContent = {
            Text(
                "${info.from} → ${info.to}",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            )
        },
        headlineContent = {
            val text =
                info.payloadText ?: buildString {
                    append("via ${info.gatewayId}")
                    if (info.hopLimit > 0) append(" · ${info.hopLimit} hops")
                }
            Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = {
            Text(
                buildString {
                    append(formatElapsed(msg.receivedAt))
                    append(" · ${info.gatewayId}")
                    info.rxRssi?.let { append(" · $it dBm") }
                    if (info.rxSnr != 0f) append(" · ${info.rxSnr} SNR")
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (info.isEncrypted) Badge("ENC", MaterialTheme.colorScheme.outline)
                info.portnum?.let { Badge(it.replace("_APP", ""), accent) }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
internal fun GenericRow(
    msg: DisplayMessage,
    accent: Color,
) {
    ListItem(
        leadingContent = { AccentBar(accent) },
        headlineContent = {
            Text(msg.topic, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = {
            Column {
                Text(msg.payload, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    formatElapsed(msg.receivedAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        trailingContent = { QosRetainBadges(msg) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
internal fun AccentBar(color: Color) {
    Box(
        Modifier
            .width(4.dp)
            .height(44.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(color),
    )
}

@Composable
internal fun QosRetainBadges(msg: DisplayMessage) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Badge("QoS ${msg.qos.ordinal}")
        if (msg.retained) Badge("RET", MeshWarning)
    }
}

@Composable
internal fun Badge(
    text: String,
    color: Color = LocalContentColor.current,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = color.copy(alpha = 0.14f),
    ) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

// -- Helpers --

internal fun formatElapsed(mark: kotlin.time.TimeMark): String {
    val elapsed = mark.elapsedNow()
    return when {
        elapsed < 1.minutes -> "${elapsed.inWholeSeconds}s ago"
        elapsed < 1.hours -> "${elapsed.inWholeMinutes}m ago"
        elapsed < 1.days -> "${elapsed.inWholeHours}h ago"
        else -> "${elapsed.inWholeDays}d ago"
    }
}

internal object PortnumColors {
    val ENCRYPTED = Color(0xFF6B7280)
    val TEXT_MESSAGE = Color(0xFF60A5FA)
    val POSITION = Color(0xFF34D399)
    val NODEINFO = Color(0xFFA78BFA)
    val TELEMETRY = Color(0xFFFBBF24)
    val ROUTING = Color(0xFF9CA3AF)
    val ADMIN = Color(0xFFF87171)
    val TRACEROUTE = Color(0xFF2DD4BF)
    val NEIGHBORINFO = Color(0xFFC084FC)
    val MAP_REPORT = Color(0xFF4ADE80)
    val STORE_FORWARD = Color(0xFFFB923C)
    val DEFAULT = Color(0xFF9CA3AF)
}

internal fun portnumColor(info: MeshtasticInfo): Color {
    if (info.isEncrypted) return PortnumColors.ENCRYPTED
    return when (info.portnum) {
        "TEXT_MESSAGE" -> PortnumColors.TEXT_MESSAGE
        "POSITION" -> PortnumColors.POSITION
        "NODEINFO" -> PortnumColors.NODEINFO
        "TELEMETRY" -> PortnumColors.TELEMETRY
        "ROUTING" -> PortnumColors.ROUTING
        "ADMIN" -> PortnumColors.ADMIN
        "TRACEROUTE" -> PortnumColors.TRACEROUTE
        "NEIGHBORINFO" -> PortnumColors.NEIGHBORINFO
        "MAP_REPORT" -> PortnumColors.MAP_REPORT
        "STORE_FORWARD" -> PortnumColors.STORE_FORWARD
        else -> PortnumColors.DEFAULT
    }
}
