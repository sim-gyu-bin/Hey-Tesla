package com.heytesla.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.heytesla.app.DiagnosticState

internal enum class AppSymbol {
    VEHICLE,
    PERMISSIONS,
    ASSISTANT,
    DIAGNOSTICS,
    BLUETOOTH,
    INFO,
    SETTINGS,
    POWER,
    CHEVRON,
}

@Composable
internal fun RelayPanel(
    modifier: Modifier = Modifier,
    border: Color = Hairline,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), color = Carbon,
        border = BorderStroke(0.75.dp, border)) { Column(content = content) }
}

@Composable
internal fun StatusBadge(label: String, color: Color, modifier: Modifier = Modifier) {
    Row(modifier.background(color.copy(alpha = 0.12f), CircleShape)
        .padding(horizontal = 10.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).background(color, CircleShape))
        Text(label, color = color, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun SectionHeader(title: String, topSpacing: Dp = 24.dp) {
    Text(title, Modifier.padding(top = topSpacing, bottom = 10.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium)
}

@Composable
internal fun RelayDivider(modifier: Modifier = Modifier, start: Int = 70, end: Int = 14) {
    HorizontalDivider(modifier.padding(start = start.dp, end = end.dp), thickness = 0.75.dp, color = Hairline)
}

@Composable
internal fun AppIcon(symbol: AppSymbol, modifier: Modifier = Modifier, label: String? = null,
    tint: Color = androidx.compose.material3.LocalContentColor.current) {
    Icon(symbol.vector, contentDescription = label, modifier = modifier, tint = tint)
}

@Composable
internal fun CircularQuickAction(
    label: String,
    symbol: AppSymbol,
    modifier: Modifier = Modifier,
    checked: Boolean? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val color = when {
        !enabled -> SecondaryText
        checked == true -> CoolBlue
        else -> PrimaryText
    }
    val action = if (checked == null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    else Modifier.toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = { onClick() })
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(56.dp).clip(CircleShape)
            .background(if (checked == true) CoolBlue.copy(alpha = .14f) else Elevated)
            .border(1.dp, if (checked == true) CoolBlue else Hairline, CircleShape)
            .then(action).semantics { contentDescription = if (checked == null) label else "서비스 사용" },
            contentAlignment = Alignment.Center) {
            Icon(symbol.vector, contentDescription = null, tint = color)
        }
        Text(label, Modifier.clearAndSetSemantics {}, color = color, textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelLarge)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppSection(
    title: String,
    badge: Pair<String, Color>? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            badge?.let { (label, color) -> StatusBadge(label, color) }
        }
        RelayPanel {
            Column(Modifier.fillMaxWidth().padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        }
    }
}

@Composable
internal fun AppRow(
    title: String,
    subtitle: String,
    symbol: AppSymbol = AppSymbol.INFO,
    enabled: Boolean = true,
    expanded: Boolean? = null,
    subtitleColor: Color = SecondaryText,
    onClick: () -> Unit,
) {
    val accordion = expanded != null
    val stateDescription = if (expanded == true) "펼쳐짐" else "접힘"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .then(
                if (accordion) {
                    Modifier.semantics { this.stateDescription = stateDescription }
                } else {
                    Modifier
                },
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(44.dp).background(Elevated, CircleShape), contentAlignment = Alignment.Center) {
            Icon(symbol.vector, contentDescription = null, modifier = Modifier.size(22.dp), tint = SecondaryText)
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (enabled) PrimaryText else SecondaryText,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = subtitleColor,
            )
        }
        Icon(AppSymbols.Chevron, contentDescription = null,
            modifier = Modifier.size(18.dp).rotate(if (expanded == true) 90f else 0f), tint = SecondaryText)
    }
}

@Composable
internal fun DetailRow(
    label: String,
    value: String,
    technical: Boolean = false,
    valueColor: Color = PrimaryText,
    showDivider: Boolean = false,
) {
    val divider = if (showDivider) Modifier.drawBehind {
        val stroke = 1.dp.toPx()
        drawLine(Hairline.copy(alpha = 0.6f), Offset(0f, stroke / 2), Offset(size.width, stroke / 2), stroke)
    } else Modifier
    BoxWithConstraints(
        Modifier.fillMaxWidth().then(divider).padding(vertical = 4.dp).semantics(mergeDescendants = true) {},
    ) {
        val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
        if (maxWidth.value / LocalDensity.current.fontScale < 360f) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                DetailText(label, labelColor)
                DetailText(value, valueColor, technical = technical)
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                DetailText(label, labelColor, modifier = Modifier.weight(0.42f))
                DetailText(value, valueColor, Modifier.weight(0.58f), technical, textAlign = TextAlign.End)
            }
        }
    }
}

@Composable
private fun DetailText(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    technical: Boolean = false,
    textAlign: TextAlign = TextAlign.Start,
) {
    Text(text, modifier = modifier, style = MaterialTheme.typography.bodyMedium,
        fontFamily = if (technical) FontFamily.Monospace else null, color = color, textAlign = textAlign)
}

/** 진행 중 권한 문제를 기술 상세에 숨기지 않는다. */
@Composable
internal fun ServicePermissionWarning(state: DiagnosticState) {
    servicePermissionWarningText(state)?.let {
        Text(it, style = MaterialTheme.typography.bodyMedium, color = AppWarningColor)
    }
}

internal fun servicePermissionWarningText(state: DiagnosticState): String? {
    val missing = buildList {
        if (!state.notificationListenerGranted && !state.bluetoothPermission) add("알림 접근")
        if (!state.notificationPermission) add("알림")
        if (state.productVoiceConsent && !state.microphonePermission) add("마이크")
    }
    return if (missing.isEmpty()) null else "확인이 필요한 권한: ${missing.joinToString(", ")}"
}

/** 접힌 상세 근거. 핵심 상태·행동은 접지 않고 보조 근거만 여기에 담는다. */
@Composable
internal fun AppDisclosure(
    expanded: Boolean,
    expandLabel: String,
    collapseLabel: String,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TextButton(
            onClick = onToggle,
            modifier = Modifier.heightIn(min = 48.dp),
            contentPadding = PaddingValues(0.dp),
        ) {
            Text(if (expanded) collapseLabel else expandLabel)
        }
        if (expanded) content()
    }
}

private val AppSymbol.vector: ImageVector
    get() = when (this) {
        AppSymbol.VEHICLE -> AppSymbols.Vehicle
        AppSymbol.PERMISSIONS -> AppSymbols.Permissions
        AppSymbol.ASSISTANT -> AppSymbols.Assistant
        AppSymbol.DIAGNOSTICS -> AppSymbols.Diagnostics
        AppSymbol.BLUETOOTH -> AppSymbols.Bluetooth
        AppSymbol.INFO -> AppSymbols.Info
        AppSymbol.SETTINGS -> AppSymbols.Settings
        AppSymbol.POWER -> AppSymbols.Power
        AppSymbol.CHEVRON -> AppSymbols.Chevron
    }

private object AppSymbols {
    val Chevron = vector("Chevron", autoMirror = true) { moveTo(9f, 5f); lineTo(16f, 12f); lineTo(9f, 19f) }
    val Power = vector("Power") {
        moveTo(12f, 2f); lineTo(12f, 12f)
        moveTo(7f, 6f); curveTo(-.1f, 11f, 4f, 21f, 12f, 21f)
        curveTo(20f, 21f, 24.1f, 11f, 17f, 6f)
    }
    val Settings = vector("Settings") {
        moveTo(10f, 3f); lineTo(14f, 3f); lineTo(15f, 6f); lineTo(17f, 7f); lineTo(20f, 6.5f)
        lineTo(22f, 10f); lineTo(20f, 12f); lineTo(22f, 14f); lineTo(20f, 17.5f); lineTo(17f, 17f)
        lineTo(15f, 18f); lineTo(14f, 21f); lineTo(10f, 21f); lineTo(9f, 18f); lineTo(7f, 17f)
        lineTo(4f, 17.5f); lineTo(2f, 14f); lineTo(4f, 12f); lineTo(2f, 10f); lineTo(4f, 6.5f)
        lineTo(7f, 7f); lineTo(9f, 6f); close()
        moveTo(15f, 12f); curveTo(15f, 8f, 9f, 8f, 9f, 12f)
        curveTo(9f, 16f, 15f, 16f, 15f, 12f); close()
    }
    val Vehicle = vector("Vehicle") {
        moveTo(3f, 13f)
        lineTo(5f, 7f)
        lineTo(19f, 7f)
        lineTo(21f, 13f)
        lineTo(21f, 18f)
        lineTo(18f, 18f)
        lineTo(18f, 16f)
        lineTo(6f, 16f)
        lineTo(6f, 18f)
        lineTo(3f, 18f)
        close()
        moveTo(7f, 13f)
        lineTo(9f, 13f)
        moveTo(15f, 13f)
        lineTo(17f, 13f)
    }
    val Permissions = vector("Permissions") {
        moveTo(12f, 2f)
        lineTo(20f, 5f)
        lineTo(20f, 11f)
        curveTo(20f, 16f, 16.6f, 20f, 12f, 22f)
        curveTo(7.4f, 20f, 4f, 16f, 4f, 11f)
        lineTo(4f, 5f)
        close()
        moveTo(8f, 12f)
        lineTo(10.5f, 14.5f)
        lineTo(16f, 9f)
    }
    val Assistant = vector("Assistant") {
        moveTo(12f, 3f)
        curveTo(9f, 3f, 7f, 5.2f, 7f, 8f)
        lineTo(7f, 12f)
        curveTo(7f, 14.8f, 9f, 17f, 12f, 17f)
        curveTo(15f, 17f, 17f, 14.8f, 17f, 12f)
        lineTo(17f, 8f)
        curveTo(17f, 5.2f, 15f, 3f, 12f, 3f)
        close()
        moveTo(5f, 11f)
        lineTo(5f, 12f)
        curveTo(5f, 15.8f, 8.1f, 19f, 12f, 19f)
        curveTo(15.9f, 19f, 19f, 15.8f, 19f, 12f)
        lineTo(19f, 11f)
        moveTo(12f, 19f)
        lineTo(12f, 22f)
    }
    val Diagnostics = vector("Diagnostics") {
        moveTo(4f, 19f)
        lineTo(9f, 13f)
        lineTo(12f, 16f)
        lineTo(20f, 6f)
        moveTo(4f, 5f)
        lineTo(4f, 19f)
        lineTo(20f, 19f)
    }
    val Bluetooth = vector("Bluetooth") {
        moveTo(12f, 2f)
        lineTo(17f, 7f)
        lineTo(12f, 12f)
        lineTo(17f, 17f)
        lineTo(12f, 22f)
        close()
        moveTo(7f, 7f)
        lineTo(17f, 17f)
        moveTo(7f, 17f)
        lineTo(17f, 7f)
    }
    val Info = vector("Info") {
        moveTo(12f, 2f)
        curveTo(6.5f, 2f, 2f, 6.5f, 2f, 12f)
        curveTo(2f, 17.5f, 6.5f, 22f, 12f, 22f)
        curveTo(17.5f, 22f, 22f, 17.5f, 22f, 12f)
        curveTo(22f, 6.5f, 17.5f, 2f, 12f, 2f)
        close()
        moveTo(12f, 10f)
        lineTo(12f, 17f)
        moveTo(12f, 7f)
        lineTo(12f, 7.2f)
    }
}

private fun vector(name: String, autoMirror: Boolean = false,
    block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
        autoMirror = autoMirror,
    ).apply {
        path(
            fill = SolidColor(Color.Transparent),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
        ) {
            block()
        }
    }.build()
