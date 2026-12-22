package kar.tortube

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Whatshot
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Whatshot
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Bottom clearance to leave under scrolling lists so the last item scrolls above the floating pill. */
val NavPillClearance = 104.dp

/**
 * Clean Material 3 floating pill navigation bar for TorTube's 4 top-level tabs:
 * Home, Trending, Search, History.
 */
@Composable
fun TorTubeNavPill(
    current: MainTab,
    onSelect: (MainTab) -> Unit,
    onAddToMesh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.widthIn(max = 400.dp),
        shape = RoundedCornerShape(50),
        color = colors.surfaceContainer.copy(alpha = 0.96f),
        tonalElevation = 3.dp,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.55f)),
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (BuildConfig.PERSONAL) {
                NavPillItem(
                    label = "Home",
                    selectedIcon = Icons.Filled.Home,
                    icon = Icons.Outlined.Home,
                    selected = current == MainTab.Home,
                    onClick = { onSelect(MainTab.Home) },
                    modifier = Modifier.weight(1f),
                )
                NavPillItem(
                    label = "Trending",
                    selectedIcon = Icons.Filled.Whatshot,
                    icon = Icons.Outlined.Whatshot,
                    selected = current == MainTab.Trending,
                    onClick = { onSelect(MainTab.Trending) },
                    modifier = Modifier.weight(1f),
                )
                NavPillAddAction(
                    label = "Add",
                    onClick = onAddToMesh,
                    modifier = Modifier.weight(1f),
                )
                NavPillItem(
                    label = "Search",
                    selectedIcon = Icons.Filled.Search,
                    icon = Icons.Outlined.Search,
                    selected = current == MainTab.Search,
                    onClick = { onSelect(MainTab.Search) },
                    modifier = Modifier.weight(1f),
                )
                NavPillItem(
                    label = "History",
                    selectedIcon = Icons.Filled.History,
                    icon = Icons.Outlined.History,
                    selected = current == MainTab.Library,
                    onClick = { onSelect(MainTab.Library) },
                    modifier = Modifier.weight(1f),
                )
            } else {
                NavPillItem(
                    label = "Search",
                    selectedIcon = Icons.Filled.Search,
                    icon = Icons.Outlined.Search,
                    selected = current == MainTab.Search,
                    onClick = { onSelect(MainTab.Search) },
                    modifier = Modifier.weight(1f),
                )
                NavPillAddAction(
                    label = "Add to Mesh",
                    onClick = onAddToMesh,
                    modifier = Modifier.weight(1f),
                )
                NavPillItem(
                    label = "History",
                    selectedIcon = Icons.Filled.History,
                    icon = Icons.Outlined.History,
                    selected = current == MainTab.Library,
                    onClick = { onSelect(MainTab.Library) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun NavPillAddAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fg = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 7.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Add,
            contentDescription = label,
            tint = fg,
            modifier = Modifier.size(21.dp),
        )
        Text(
            text = label,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun NavPillItem(
    label: String,
    selectedIcon: ImageVector,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val bg by animateColorAsState(
        targetValue = if (selected) colors.secondaryContainer else Color.Transparent,
        label = "navPillBg",
    )
    val fg = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .semantics { this.selected = selected }
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(vertical = 7.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            imageVector = if (selected) selectedIcon else icon,
            contentDescription = label,
            tint = fg,
            modifier = Modifier.size(21.dp),
        )
        Text(
            text = label,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = fg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}
