package com.archbox.ui.glass

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.archbox.ui.glass.theme.GlassPillShape
import com.archbox.ui.glass.theme.LocalGlassColors
import com.archbox.ui.glass.theme.glassPressable
import com.archbox.ui.glass.theme.liquidGlass

enum class GlassButtonVariant {
    /** Saturated accent glass — the primary call to action. */
    Primary,

    /** Neutral glass — secondary actions next to a primary one. */
    Secondary,
}

/**
 * Pill liquid-glass button with spring press feedback (scale 0.96, no ripple).
 * Minimum touch height is 48dp.
 *
 * ```
 * GlassButton(text = "Get started", onClick = { startInstaller() })
 * GlassButton(text = "Settings", onClick = { openSettings() }, variant = GlassButtonVariant.Secondary)
 * ```
 *
 * @param leadingIcon optional icon slot drawn before the label; tint it yourself
 *   (e.g. `Icon(imageVector, null, tint = …)`), this slot has no colour contract.
 */
@Composable
fun GlassButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: GlassButtonVariant = GlassButtonVariant.Primary,
    enabled: Boolean = true,
    shape: Shape = GlassPillShape,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val tokens = LocalGlassColors.current
    val tint = when (variant) {
        GlassButtonVariant.Primary ->
            tokens.accent.copy(alpha = if (enabled) 0.82f else 0.35f)
        GlassButtonVariant.Secondary ->
            if (enabled) tokens.tintStrong else tokens.tint
    }
    val contentColor = when (variant) {
        GlassButtonVariant.Primary ->
            if (enabled) tokens.accentOn else tokens.onGlassMuted
        GlassButtonVariant.Secondary ->
            if (enabled) tokens.onGlass else tokens.onGlassMuted
    }

    val interactionSource = remember { MutableInteractionSource() }

    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .glassPressable(
                interactionSource = interactionSource,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .liquidGlass(shape = shape, tint = tint, elevation = 8.dp)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (leadingIcon != null) {
            leadingIcon()
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = text,
            color = contentColor,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
