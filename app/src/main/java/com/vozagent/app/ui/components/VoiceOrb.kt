package com.vozagent.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicNone
import androidx.compose.material.icons.rounded.QuestionAnswer
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.vozagent.app.domain.model.AgentState
import com.vozagent.app.ui.theme.AmberProcess
import com.vozagent.app.ui.theme.ElectricCyan
import com.vozagent.app.ui.theme.EmeraldPulse
import com.vozagent.app.ui.theme.RoseError

@Composable
fun VoiceOrb(
    state: AgentState,
    onClick: () -> Unit,
    audioLevel: Float = 0f,
    modifier: Modifier = Modifier
) {
    val targetColor = when (state) {
        AgentState.Idle -> Color(0xFF475569)
        is AgentState.LoadingModel -> AmberProcess
        is AgentState.WaitingForWakeWord -> ElectricCyan
        is AgentState.ListeningCommand -> EmeraldPulse
        is AgentState.WaitingForUserResponse -> Color(0xFFA855F7)
        is AgentState.Processing, is AgentState.Executing -> AmberProcess
        is AgentState.Error -> RoseError
    }
    val accentColor by animateColorAsState(targetValue = targetColor, label = "orb_color")

    val shouldPulse = state is AgentState.WaitingForWakeWord ||
        state is AgentState.ListeningCommand ||
        state is AgentState.WaitingForUserResponse ||
        state is AgentState.Processing ||
        state is AgentState.Executing ||
        state is AgentState.LoadingModel

    val infiniteTransition = rememberInfiniteTransition(label = "orb_pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = if (state is AgentState.ListeningCommand || state is AgentState.WaitingForUserResponse) 1.24f else 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (state is AgentState.ListeningCommand || state is AgentState.WaitingForUserResponse) 650 else 1300,
                easing = FastOutSlowInEasing
            ),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_scale"
    )
    val liveScale = (pulseScale + (audioLevel.coerceIn(0f, 1f) * 0.24f)).coerceAtMost(1.42f)

    val icon = when (state) {
        AgentState.Idle -> Icons.Rounded.MicNone
        is AgentState.LoadingModel -> Icons.Rounded.HourglassTop
        is AgentState.WaitingForWakeWord -> Icons.Rounded.Mic
        is AgentState.ListeningCommand -> Icons.Rounded.GraphicEq
        is AgentState.WaitingForUserResponse -> Icons.Rounded.QuestionAnswer
        is AgentState.Processing, is AgentState.Executing -> Icons.Rounded.Bolt
        is AgentState.Error -> Icons.Rounded.Warning
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(164.dp)
    ) {
        if (shouldPulse) {
            Box(
                modifier = Modifier
                    .size(134.dp)
                    .scale(liveScale)
                    .clip(CircleShape)
                    .background(accentColor.copy(alpha = (0.18f + audioLevel * 0.22f).coerceAtMost(0.42f)))
            )
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(112.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            accentColor.copy(alpha = 0.95f),
                            accentColor.copy(alpha = 0.55f)
                        )
                    )
                )
                .border(2.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                .clickable(onClick = onClick)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = "Estado de VozAgent",
                tint = Color.White,
                modifier = Modifier.size(46.dp)
            )
        }
    }
}
