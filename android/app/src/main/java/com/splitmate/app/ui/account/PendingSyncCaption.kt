package com.splitmate.app.ui.account

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.splitmate.app.ui.components.rememberReducedMotionEnabled
import kotlinx.coroutines.delay

private const val PENDING_GRACE_MS = 2_500L

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PendingSyncCaption(
    pendingCount: Int,
    isOffline: Boolean,
    modifier: Modifier = Modifier
) {
    var delayElapsed by remember { mutableStateOf(false) }
    var lastCount by remember { mutableIntStateOf(pendingCount.coerceAtLeast(1)) }
    if (pendingCount > 0) {
        lastCount = pendingCount
    }

    LaunchedEffect(pendingCount > 0, isOffline) {
        if (pendingCount > 0 && !isOffline) {
            delayElapsed = false
            delay(PENDING_GRACE_MS)
            delayElapsed = true
        } else {
            delayElapsed = false
        }
    }

    val visible = pendingCount > 0 && (isOffline || delayElapsed)
    val reducedMotion = rememberReducedMotionEnabled()
    val motionScheme = MaterialTheme.motionScheme
    val enter = if (reducedMotion) {
        fadeIn(animationSpec = snap())
    } else {
        expandVertically(animationSpec = motionScheme.defaultSpatialSpec()) +
            fadeIn(animationSpec = motionScheme.fastEffectsSpec())
    }
    val exit = if (reducedMotion) {
        fadeOut(animationSpec = snap())
    } else {
        shrinkVertically(animationSpec = motionScheme.defaultSpatialSpec()) +
            fadeOut(animationSpec = motionScheme.fastEffectsSpec())
    }

    AnimatedVisibility(
        visible = visible,
        enter = enter,
        exit = exit,
        modifier = modifier
    ) {
        val colorScheme = MaterialTheme.colorScheme
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .padding(start = 12.dp, top = 4.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = "Not synced yet. Uploads when you're online."
                }
        ) {
            Icon(
                imageVector = Icons.Rounded.CloudUpload,
                contentDescription = null,
                tint = colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = if (lastCount == 1) "Waiting to sync" else "$lastCount expenses waiting to sync",
                style = MaterialTheme.typography.labelMedium,
                color = colorScheme.onSurfaceVariant
            )
        }
    }
}
