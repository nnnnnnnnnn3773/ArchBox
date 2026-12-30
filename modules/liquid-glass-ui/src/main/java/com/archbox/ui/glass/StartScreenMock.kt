package com.archbox.ui.glass

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.archbox.ui.glass.theme.ArchBoxLiquidGlassTheme
import com.archbox.ui.glass.theme.GlassButtonVariant
import com.archbox.ui.glass.theme.GlassQuality
import com.archbox.ui.glass.theme.rememberGlassQuality

/**
 * Preview-able mock of the ArchBox start screen (installer entry point + floating
 * glass controls), built only from [GlassCard], [GlassButton],
 * [FloatingGlassNavBar] and [LiquidGlassBackground].
 *
 * It installs [ArchBoxLiquidGlassTheme] itself so it can be dropped straight into a
 * `@Preview` or a temporary `setContent { StartScreenMock() }`; production screens
 * should hoist the theme to `MainActivity` instead and call their own content.
 *
 * Production navigation icons should be real vectors, e.g.
 * `GlassNavItem("home", "Home") { Icon(Icons.Default.Home, null, tint = it) }` —
 * the text glyphs here only exist so the mock needs no icons dependency.
 */
@Composable
fun StartScreenMock(
    modifier: Modifier = Modifier,
    darkTheme: Boolean = androidx.compose.foundation.isSystemInDarkTheme(),
) {
    ArchBoxLiquidGlassTheme(darkTheme = darkTheme) {
        LiquidGlassBackground(modifier = modifier) {
            var selectedTab by remember { mutableIntStateOf(0) }
            val quality = rememberGlassQuality()

            val navItems = listOf(
                GlassNavItem(id = "home", label = "Home") { tint ->
                    Text("⌂", color = tint, style = MaterialTheme.typography.titleLarge)
                },
                GlassNavItem(id = "install", label = "Install") { tint ->
                    Text("↓", color = tint, style = MaterialTheme.typography.titleLarge)
                },
                GlassNavItem(id = "settings", label = "Settings") { tint ->
                    Text("⚙", color = tint, style = MaterialTheme.typography.titleLarge)
                },
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp)
                    .padding(top = 56.dp, bottom = 24.dp),
            ) {
                Text(
                    text = "ArchBox",
                    style = MaterialTheme.typography.displayLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Linux, beautifully contained.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(modifier = Modifier.height(28.dp))

                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Install Arch Linux",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "A guided graphical installer for ArchBox appliances and development images.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    GlassButton(
                        text = "Get started",
                        onClick = { selectedTab = 1 },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    GlassButton(
                        text = "Installer settings",
                        onClick = { selectedTab = 2 },
                        variant = GlassButtonVariant.Secondary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Glass quality",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = when (quality) {
                            GlassQuality.Full ->
                                "Full — backdrop blur + saturation (API 31+, not low-RAM)."
                            GlassQuality.Medium ->
                                "Medium — reduced backdrop blur (API 31+, low-RAM)."
                            GlassQuality.Fallback ->
                                "Fallback — translucent fill only (API < 31 or forced)."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                FloatingGlassNavBar(
                    items = navItems,
                    selectedIndex = selectedTab,
                    onSelected = { selectedTab = it },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Preview(name = "ArchBox start · light", showBackground = true, widthDp = 390, heightDp = 844)
@Composable
private fun StartScreenMockLightPreview() {
    StartScreenMock(darkTheme = false)
}

@Preview(name = "ArchBox start · dark", showBackground = true, widthDp = 390, heightDp = 844)
@Composable
private fun StartScreenMockDarkPreview() {
    StartScreenMock(darkTheme = true)
}
