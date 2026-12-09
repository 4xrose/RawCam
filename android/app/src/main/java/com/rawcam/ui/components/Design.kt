package com.rawcam.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rawcam.ui.theme.RawCamColors

/**
 * RawCam's visual language: hairline rules, letterspaced micro-labels, one gold
 * accent, no shadows and no gradients. Everything is built from these primitives
 * so the mobile and desktop clients stay visually identical.
 */
object RawCamType {
    /** Uppercase micro-label used to title every section. */
    val label: TextUnit = 11.sp
    val labelTracking: TextUnit = 1.6.sp

    val title: TextUnit = 26.sp
    val value: TextUnit = 20.sp
    val body: TextUnit = 15.sp
    val caption: TextUnit = 12.5.sp
}

/** Section heading: `── LABEL` in letterspaced caps. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .width(14.dp)
                .height(1.dp)
                .background(RawCamColors.Gold)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = text.uppercase(),
            color = RawCamColors.Gold,
            fontSize = RawCamType.label,
            letterSpacing = RawCamType.labelTracking,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
fun Hairline(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(RawCamColors.InkLine)
    )
}

/** A titled card with a hairline border — the only "container" in the app. */
@Composable
fun Panel(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(RawCamColors.InkRaised)
            .border(1.dp, RawCamColors.InkLine, RoundedCornerShape(10.dp))
            .padding(18.dp),
        content = content
    )
}

@Composable
fun GoldButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false
) {
    val bg = when {
        !enabled -> RawCamColors.InkLine
        destructive -> Color.Transparent
        else -> RawCamColors.Gold
    }
    val fg = when {
        !enabled -> RawCamColors.TextSecondary.copy(alpha = 0.6f)
        destructive -> RawCamColors.Bad
        else -> RawCamColors.Ink
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(
                1.dp,
                if (destructive && enabled) RawCamColors.Bad.copy(alpha = 0.5f)
                else Color.Transparent,
                RoundedCornerShape(8.dp)
            )
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text.uppercase(),
            color = fg,
            fontSize = 13.sp,
            letterSpacing = 1.4.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
fun GhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Transparent)
            .border(1.dp, RawCamColors.InkLine, RoundedCornerShape(8.dp))
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text.uppercase(),
            color = if (enabled) RawCamColors.TextSecondary else RawCamColors.TextSecondary.copy(alpha = 0.4f),
            fontSize = 12.sp,
            letterSpacing = 1.2.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

/** Horizontal segmented control used for transport / resolution choices. */
@Composable
fun Segmented(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(RawCamColors.Ink)
            .border(1.dp, RawCamColors.InkLine, RoundedCornerShape(8.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        options.forEachIndexed { index, option ->
            val isSelected = index == selected
            Box(
                Modifier
                    .weight(1f)
                    .height(38.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (isSelected) RawCamColors.InkRaised else Color.Transparent)
                    .clickable { onSelect(index) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = option.uppercase(),
                    color = if (isSelected) RawCamColors.Gold else RawCamColors.TextSecondary,
                    fontSize = 12.sp,
                    letterSpacing = 1.1.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                )
            }
        }
    }
}

/** One metric in the live HUD: tiny label over a large value. */
@Composable
fun StatCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    tone: Color = RawCamColors.TextPrimary
) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label.uppercase(),
            color = RawCamColors.TextSecondary,
            fontSize = 9.5.sp,
            letterSpacing = 1.2.sp
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = value,
            color = tone,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
fun StatusDot(state: Color, modifier: Modifier = Modifier) {
    Box(
        modifier
            .width(7.dp)
            .height(7.dp)
            .clip(RoundedCornerShape(50))
            .background(state)
    )
}

@Composable
fun KeyValueRow(label: String, value: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = RawCamColors.TextSecondary,
            fontSize = RawCamType.caption
        )
        Text(
            text = value,
            color = RawCamColors.TextPrimary,
            fontSize = RawCamType.caption,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
fun Body(
    text: String,
    color: Color = RawCamColors.TextSecondary,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = RawCamType.body
) {
    Text(
        text = text,
        color = color,
        fontSize = fontSize,
        lineHeight = (fontSize.value + 6).sp,
        modifier = modifier
    )
}
