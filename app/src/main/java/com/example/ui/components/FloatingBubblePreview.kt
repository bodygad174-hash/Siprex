package com.example.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.service.BubbleConnectionStatus
import com.example.service.BubbleState
import com.example.ui.theme.CairoFontFamily
import com.example.ui.theme.JetBrainsMonoFontFamily
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * معاينة حية للروبوت الجانبي بألوان توفاس وسيبريكس تعرض الإجابات المرتبة (س1، س2، س3)
 * مع زر «التالي» / «تم» للإخفاء التلقائي بعد إنهاء الأسئلة.
 */
@Composable
fun FloatingBubblePreview(
    bubbleState: BubbleState,
    onToggleExpand: () -> Unit,
    onNextOrDone: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    var popActive by remember { mutableStateOf(false) }

    LaunchedEffect(bubbleState.updateTick) {
        if (bubbleState.updateTick > 0) {
            popActive = true
            delay(160)
            popActive = false
        }
    }

    val bubbleScale by animateFloatAsState(
        targetValue = if (popActive) 1.07f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "bubbleScale"
    )

    val bgColor by animateColorAsState(
        targetValue = if (bubbleState.isDarkTheme) Color(0xFF0B1D3A) else Color(0xFFFFFFFF),
        animationSpec = tween(220),
        label = "bubbleBg"
    )

    val textColor by animateColorAsState(
        targetValue = if (bubbleState.isDarkTheme) Color(0xFFFFFFFF) else Color(0xFF0B1D3A),
        animationSpec = tween(220),
        label = "bubbleText"
    )

    val borderColor by animateColorAsState(
        targetValue = when {
            bubbleState.connectionStatus == BubbleConnectionStatus.SYNCING -> {
                if (bubbleState.isDarkTheme) Color(0xFFFBBF24) else Color(0xFFD97706)
            }
            bubbleState.isDarkTheme -> Color(0xFF00C8FF)
            else -> Color(0xFF1557B0)
        },
        animationSpec = tween(220),
        label = "bubbleBorder"
    )

    val statusDotColor by animateColorAsState(
        targetValue = when (bubbleState.connectionStatus) {
            BubbleConnectionStatus.READY -> if (bubbleState.isDarkTheme) Color(0xFF00C8FF) else Color(0xFF0096C7)
            BubbleConnectionStatus.SYNCING -> if (bubbleState.isDarkTheme) Color(0xFFFBBF24) else Color(0xFFD97706)
            BubbleConnectionStatus.IDLE -> if (bubbleState.isDarkTheme) Color(0xFF22C55E) else Color(0xFF0F8A5F)
        },
        animationSpec = tween(220),
        label = "statusDot"
    )

    val badgeBg = if (bubbleState.isDarkTheme) Color(0xFF102B57) else Color(0xFFD6E6FF)
    val badgeColor = if (bubbleState.isDarkTheme) Color(0xFF00C8FF) else Color(0xFF1557B0)
    val nextBg = if (bubbleState.isDarkTheme) Color(0xFF2563EB) else Color(0xFF1557B0)
    val closeBg = if (bubbleState.isDarkTheme) Color(0xFF172947) else Color(0xFFFEE2E2)
    val closeTint = if (bubbleState.isDarkTheme) Color(0xFFFF6B70) else Color(0xFFC62828)

    val infiniteTransition = rememberInfiniteTransition(label = "bubblePulse")
    val phase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (bubbleState.connectionStatus == BubbleConnectionStatus.SYNCING) 520 else 1800,
                easing = FastOutSlowInEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "wavePhase"
    )

    val dotAlpha = 0.72f + 0.28f * sin(phase * 2f * PI.toFloat())

    Surface(
        modifier = modifier
            .offset { IntOffset(offsetX.roundToInt(), offsetY.roundToInt()) }
            .graphicsLayer {
                scaleX = bubbleScale
                scaleY = bubbleScale
            }
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    offsetX += dragAmount.x
                    offsetY += dragAmount.y
                }
            }
            .testTag("floating_bubble_preview"),
        shape = RoundedCornerShape(99.dp),
        color = bgColor,
        shadowElevation = 12.dp,
        border = BorderStroke(2.2.dp, borderColor)
    ) {
        Row(
            modifier = Modifier
                .clickable(onClick = onToggleExpand)
                .padding(
                    horizontal = if (bubbleState.isExpanded) 10.dp else 8.dp,
                    vertical = if (bubbleState.isExpanded) 6.dp else 8.dp
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Box(modifier = Modifier.size(28.dp)) {
                Image(
                    painter = painterResource(id = R.drawable.ic_robot_bubble),
                    contentDescription = stringResource(id = R.string.bubble_cd_robot),
                    modifier = Modifier
                        .size(26.dp)
                        .align(Alignment.Center)
                )
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .align(Alignment.TopEnd)
                        .graphicsLayer { alpha = dotAlpha }
                        .clip(CircleShape)
                        .background(statusDotColor)
                        .border(1.2.dp, bgColor, CircleShape)
                        .testTag("bubble_status_dot")
                )
            }

            AnimatedVisibility(
                visible = bubbleState.isExpanded,
                enter = fadeIn(tween(180)) + expandHorizontally(tween(200)),
                exit = fadeOut(tween(140)) + shrinkHorizontally(tween(180))
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    MiniAiSignalBars(
                        status = bubbleState.connectionStatus,
                        phase = phase,
                        activeColor = statusDotColor,
                        modifier = Modifier
                            .size(width = 16.dp, height = 14.dp)
                            .testTag("bubble_mini_chart")
                    )

                    val badge = bubbleState.progressBadge
                    if (badge != null) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(badgeBg)
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = badge,
                                fontFamily = CairoFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                color = badgeColor,
                                maxLines = 1
                            )
                        }
                    }

                    AnimatedContent(
                        targetState = bubbleState.shortAnswerText,
                        transitionSpec = {
                            (slideInVertically(tween(200)) { it / 2 } + fadeIn(tween(200)))
                                .togetherWith(
                                    slideOutVertically(tween(160)) { -it / 2 } + fadeOut(tween(160))
                                )
                        },
                        label = "shortAnswerAnim"
                    ) { answerText ->
                        if (bubbleState.shortAnswerCode != null) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Text(
                                    text = answerText,
                                    fontFamily = JetBrainsMonoFontFamily,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 11.5.sp,
                                    color = textColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .widthIn(max = 175.dp)
                                        .testTag("bubble_short_answer_text")
                                )
                            }
                        } else {
                            Text(
                                text = answerText,
                                fontFamily = CairoFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.5.sp,
                                color = textColor,
                                maxLines = 1,
                                modifier = Modifier.testTag("bubble_short_answer_text")
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(nextBg)
                            .clickable(onClick = onNextOrDone)
                            .padding(horizontal = 9.dp, vertical = 3.dp)
                            .testTag("bubble_next_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (bubbleState.hasMoreAnswers) "التالي" else "تم",
                            fontFamily = CairoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            color = Color.White,
                            maxLines = 1
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(closeBg)
                            .clickable(onClick = onClose)
                            .testTag("bubble_close_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(id = R.string.bubble_cd_close),
                            tint = closeTint,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniAiSignalBars(
    status: BubbleConnectionStatus,
    phase: Float,
    activeColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val barCount = 3
        val gap = size.width * 0.14f
        val barWidth = (size.width - gap * (barCount - 1)) / barCount
        val corner = CornerRadius(barWidth / 2f, barWidth / 2f)

        val fractions = when (status) {
            BubbleConnectionStatus.IDLE -> listOf(
                0.35f + 0.10f * sin(phase * 2f * PI.toFloat()),
                0.48f + 0.10f * sin((phase + 0.33f) * 2f * PI.toFloat()),
                0.32f + 0.10f * sin((phase + 0.66f) * 2f * PI.toFloat())
            )
            BubbleConnectionStatus.SYNCING -> listOf(
                0.45f + 0.45f * ((sin(phase * 2f * PI.toFloat()) + 1f) / 2f),
                0.45f + 0.45f * ((sin((phase + 0.33f) * 2f * PI.toFloat()) + 1f) / 2f),
                0.45f + 0.45f * ((sin((phase + 0.66f) * 2f * PI.toFloat()) + 1f) / 2f)
            )
            BubbleConnectionStatus.READY -> listOf(
                0.46f + 0.06f * sin(phase * 2f * PI.toFloat()),
                0.72f + 0.06f * sin((phase + 0.25f) * 2f * PI.toFloat()),
                0.96f - 0.04f * (1f - sin((phase + 0.5f) * 2f * PI.toFloat())) / 2f
            )
        }

        fractions.forEachIndexed { index, rawFraction ->
            val fraction = rawFraction.coerceIn(0.22f, 1f)
            val barHeight = size.height * fraction
            val x = index * (barWidth + gap)
            val y = size.height - barHeight
            drawRoundRect(
                color = activeColor.copy(alpha = if (status == BubbleConnectionStatus.IDLE) 0.7f else 1f),
                topLeft = Offset(x, y),
                size = Size(barWidth, barHeight),
                cornerRadius = corner
            )
        }
    }
}
