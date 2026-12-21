package kar.tortube.update

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kar.tortube.BuildConfig
import java.text.DateFormat
import java.util.Date

@Composable
fun AppUpdateBanner(state: AppUpdateState, onOpen: () -> Unit) {
    val release = state.release ?: return
    Surface(color = MaterialTheme.colorScheme.primaryContainer) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "TorTube ${release.versionName} available",
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(onClick = onOpen) {
                Text("Update")
            }
        }
    }
}

@Composable
fun AppUpdateCard(
    state: AppUpdateState,
    onCheck: () -> Unit,
    onOpen: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("App updates", style = MaterialTheme.typography.titleMedium)
            Text(
                state.release?.let { "TorTube ${it.versionName} available" }
                    ?: "Installed · ${BuildConfig.VERSION_NAME}",
                color = if (state.release != null) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
            Text(
                "Checks GitHub Releases on opening the app and opens the release page when a new version is out.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.checking) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else if (state.release == null && state.lastCheckedAt != 0L && state.error == null) {
                Text("You are on the latest release", style = MaterialTheme.typography.bodySmall)
            }
            state.error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (state.lastCheckedAt != 0L) {
                Text(
                    "Last checked ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(state.lastCheckedAt))}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.release != null) {
                    Button(onClick = onOpen) {
                        Text("View update")
                    }
                }
                TextButton(
                    onClick = onCheck,
                    enabled = !state.checking,
                ) {
                    Text("Check now")
                }
            }
        }
    }
}

@Composable
fun AppUpdateDialog(
    state: AppUpdateState,
    onOpenRelease: () -> Unit,
    onDismiss: () -> Unit,
) {
    val release = state.release ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("TorTube ${release.versionName}") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "${BuildConfig.VERSION_NAME} → ${release.versionName}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    release.notes.ifBlank { "A new version of TorTube is available." },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "Your watch history, settings, and P2P mesh cache stay on this device.",
                    style = MaterialTheme.typography.bodySmall,
                )
                state.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = onOpenRelease) {
                Text("Download on GitHub")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Later")
            }
        },
    )
}
