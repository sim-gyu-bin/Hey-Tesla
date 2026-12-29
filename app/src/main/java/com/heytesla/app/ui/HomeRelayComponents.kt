package com.heytesla.app.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.heytesla.app.R

@Composable
internal fun VehicleRelayHero(model: HomeRelayPresentation) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val signal = model.signal
    val animate = lifecycleState.isAtLeast(Lifecycle.State.RESUMED) &&
        (signal == RelaySignal.RADAR || signal == RelaySignal.LISTENING)
    val intensity = if (animate) rememberInfiniteTransition(label = "hero glow").animateFloat(
        initialValue = .64f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2400), RepeatMode.Reverse),
        label = "ambient light",
    ) else null
    val tint = relayColor(model)
    Box(Modifier.sizeIn(maxWidth = 342.dp).fillMaxWidth().aspectRatio(1200f / 737f).drawWithCache {
        val glow = Brush.radialGradient(
            .0f to tint.copy(alpha = .19f),
            .52f to tint.copy(alpha = .08f),
            1f to Color.Transparent,
            center = Offset(size.width * .5f, size.height * .43f),
            radius = size.height * .43f,
        )
        onDrawWithContent {
            drawContent()
            drawRect(glow, alpha = intensity?.value ?: .7f, blendMode = BlendMode.Screen)
        }
    }) {
        Image(painterResource(R.drawable.vehicle_hero), contentDescription = null, modifier = Modifier.fillMaxSize())
    }
}

internal fun relayColor(model: HomeRelayPresentation): Color = when (model.signal) {
    RelaySignal.WARNING -> AppWarningColor
    RelaySignal.ERROR -> Coral
    RelaySignal.LISTENING, RelaySignal.FRUNK_ACK -> AppSuccessColor
    RelaySignal.BRIDGE -> if (model.fleet == RelayNode.OBSERVED) AppSuccessColor else CoolBlue
    RelaySignal.OFF -> MutedText
    else -> CoolBlue
}

@Composable
internal fun RelayPipeline(model: HomeRelayPresentation) {
    RelayPanel {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            RelayStep("근접", model.proximity, Modifier.weight(1f))
            RelayStep("Fleet", model.fleet, Modifier.weight(1f))
            RelayStep("음성", model.voice, Modifier.weight(1f))
            RelayStep("프렁크", model.frunk, Modifier.weight(1f), model.frunkResult)
        }
    }
}

@Composable
private fun RelayStep(
    label: String,
    node: RelayNode,
    modifier: Modifier,
    frunk: ProductFrunkResult = ProductFrunkResult.NONE,
) {
    val observation = when (frunk) {
        ProductFrunkResult.SENT -> "요청 전송, 차량 응답 확인 전"
        ProductFrunkResult.ACKNOWLEDGED -> "차량 응답 확인, 열림 직접 확인 필요"
        ProductFrunkResult.TIMEOUT_UNKNOWN -> "응답 시간 초과, 열림 직접 확인 필요"
        ProductFrunkResult.NONE -> node.label
    }
    val detail = when (frunk) {
        ProductFrunkResult.SENT -> "전송"
        ProductFrunkResult.ACKNOWLEDGED -> "응답 확인"
        ProductFrunkResult.TIMEOUT_UNKNOWN -> "시간 초과"
        ProductFrunkResult.NONE -> if (node == RelayNode.BLOCKED) "확인 필요" else node.label
    }
    val ink = when {
        frunk == ProductFrunkResult.TIMEOUT_UNKNOWN -> Coral
        frunk == ProductFrunkResult.ACKNOWLEDGED -> AppSuccessColor
        node == RelayNode.OBSERVED -> AppSuccessColor
        node == RelayNode.ACTIVE -> CoolBlue
        node == RelayNode.BLOCKED -> AppWarningColor
        else -> SecondaryText
    }
    Column(
        modifier.clearAndSetSemantics { contentDescription = "$label, $observation" },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center, color = PrimaryText)
        Text(detail, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center, color = ink)
    }
}
