package com.displayswarm.client

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * The app's palette: slate, with the blue of the launcher icon. Always dark, since
 * it surrounds a picture. The platform views use the same values from colors.xml.
 */
internal val Scheme = darkColorScheme(
    primary = Color(0xFF8AB8FF),
    onPrimary = Color(0xFF06264F),
    primaryContainer = Color(0xFF1D4A86),
    onPrimaryContainer = Color(0xFFDCE9FF),
    secondary = Color(0xFFB4C4DA),
    onSecondary = Color(0xFF1E2A3A),
    secondaryContainer = Color(0xFF2B3A50),
    onSecondaryContainer = Color(0xFFDCE6F5),
    background = Color(0xFF0E1116),
    onBackground = Color(0xFFE8ECF2),
    surface = Color(0xFF0E1116),
    onSurface = Color(0xFFE8ECF2),
    surfaceVariant = Color(0xFF28303B),
    onSurfaceVariant = Color(0xFFA8B2C0),
    surfaceContainerLowest = Color(0xFF0A0D11),
    surfaceContainerLow = Color(0xFF141920),
    surfaceContainer = Color(0xFF1A2029),
    surfaceContainerHigh = Color(0xFF212833),
    surfaceContainerHighest = Color(0xFF1A2029),
    outline = Color(0xFF5A6675),
    outlineVariant = Color(0xFF2E3744),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF5F1412)
)

/** Something is there and ready. */
internal val Ready = Color(0xFF7FD6A4)

/** Behind controls that lie over the picture: dark enough to read on any of it. */
internal val Overlay = Color(0xEB141920)

@Composable
fun AppTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = Scheme,
    shapes = Shapes(medium = RoundedCornerShape(20.dp), large = RoundedCornerShape(24.dp))
) {
    // Surfaces in colours outside the scheme fall back to LocalContentColor, which
    // is black by default and unreadable here.
    CompositionLocalProvider(LocalContentColor provides Scheme.onSurface, content = content)
}

@Composable
fun Muted(text: String, modifier: Modifier = Modifier, textAlign: TextAlign? = null) = Text(
    text, modifier, color = Scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
    textAlign = textAlign
)

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) = Text(
    text, modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold
)

/** The launcher icon, drawn in the app. */
@Composable
fun Logo(modifier: Modifier = Modifier) = Box(
    modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(colorResource(R.color.ic_launcher_background)),
    contentAlignment = Alignment.Center
) {
    // The drawing leaves the margin adaptive icons need; the mark itself fills the tile.
    Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(66.dp))
}

@Composable
fun IconTile(icon: ImageVector, background: Color = Scheme.secondaryContainer, tint: Color = Scheme.onSecondaryContainer, modifier: Modifier = Modifier) =
    Box(modifier.size(44.dp).background(background, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = tint)
    }

/** A large thing to tap: icon, what it does, and a line on when to use it. */
@Composable
fun ActionTile(
    icon: ImageVector,
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
    trailing: @Composable RowScope.() -> Unit = {},
    onClick: () -> Unit
) = Surface(
    onClick, modifier.fillMaxWidth(), enabled = enabled, shape = MaterialTheme.shapes.medium,
    color = if (primary) Scheme.primaryContainer else Scheme.surfaceContainer,
    contentColor = if (primary) Scheme.onPrimaryContainer else Scheme.onSurface
) {
    Row(
        Modifier.heightIn(min = 72.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        if (primary) IconTile(icon, Scheme.primary, Scheme.onPrimary) else IconTile(icon)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                detail, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (primary) Scheme.onPrimaryContainer.copy(alpha = 0.85f) else Scheme.onSurfaceVariant
            )
        }
        trailing()
    }
}

/** A titled group on its own surface. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = Scheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }

@Composable
fun BackBar(title: String, onBack: () -> Unit) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
    Text(title, Modifier.padding(start = 8.dp).semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
}
