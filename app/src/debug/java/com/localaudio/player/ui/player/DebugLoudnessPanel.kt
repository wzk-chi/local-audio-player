package com.localaudio.player.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.localaudio.player.R
import com.localaudio.player.playback.LoudnessDebugState
import java.util.Locale

@Composable
fun DebugLoudnessPanel(
    info: LoudnessDebugState?,
    modifier: Modifier = Modifier,
) {
    if (info == null) return

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(R.string.debug_loudness_title),
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                text = statusText(info),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (info.measuredLufs != null) {
                Text(
                    text = stringResource(
                        R.string.debug_loudness_measurement,
                        formatNumber(info.measuredLufs),
                        info.peakDb?.let(::formatNumber)
                            ?: stringResource(R.string.debug_loudness_unknown),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(
                        R.string.debug_loudness_gain,
                        formatSignedDb(info.targetGainDb),
                        formatSignedDb(info.appliedGainDb),
                        info.analysisVersion ?: 0,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun statusText(info: LoudnessDebugState): String = when {
    !info.enabled -> stringResource(R.string.debug_loudness_disabled)
    info.measuredLufs != null -> stringResource(R.string.debug_loudness_ready)
    info.analysisPending -> stringResource(R.string.debug_loudness_analyzing)
    else -> stringResource(R.string.debug_loudness_unavailable)
}

private fun formatNumber(value: Float): String =
    String.format(Locale.ROOT, "%.2f", value)

private fun formatSignedDb(value: Float): String =
    String.format(Locale.ROOT, "%+.2f dB", value)
