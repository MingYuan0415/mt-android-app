package com.microtech.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/** Semantic tones used by connection, Wi-Fi and operation surfaces. */
enum class DeviceStatusTone {
    CONNECTED,
    WORKING,
    ATTENTION,
    FAULT,
    IDLE,
}

@Immutable
data class DeviceStatusColors(
    val content: Color,
    val container: Color,
    val onContainer: Color,
)

/** Maps a semantic tone to the current Material color roles. */
@Composable
fun deviceStatusColors(tone: DeviceStatusTone): DeviceStatusColors = when (tone) {
    DeviceStatusTone.CONNECTED -> DeviceStatusColors(
        content = MaterialTheme.colorScheme.primary,
        container = MaterialTheme.colorScheme.primaryContainer,
        onContainer = MaterialTheme.colorScheme.onPrimaryContainer,
    )
    DeviceStatusTone.WORKING -> DeviceStatusColors(
        content = MaterialTheme.colorScheme.secondary,
        container = MaterialTheme.colorScheme.secondaryContainer,
        onContainer = MaterialTheme.colorScheme.onSecondaryContainer,
    )
    DeviceStatusTone.ATTENTION -> DeviceStatusColors(
        content = MaterialTheme.colorScheme.tertiary,
        container = MaterialTheme.colorScheme.tertiaryContainer,
        onContainer = MaterialTheme.colorScheme.onTertiaryContainer,
    )
    DeviceStatusTone.FAULT -> DeviceStatusColors(
        content = MaterialTheme.colorScheme.error,
        container = MaterialTheme.colorScheme.errorContainer,
        onContainer = MaterialTheme.colorScheme.onErrorContainer,
    )
    DeviceStatusTone.IDLE -> DeviceStatusColors(
        content = MaterialTheme.colorScheme.onSurfaceVariant,
        container = MaterialTheme.colorScheme.surfaceContainerHigh,
        onContainer = MaterialTheme.colorScheme.onSurface,
    )
}
