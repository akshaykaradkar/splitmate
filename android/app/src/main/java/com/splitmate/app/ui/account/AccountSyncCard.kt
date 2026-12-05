package com.splitmate.app.ui.account

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import com.splitmate.app.ui.components.ContainedLoadingIndicator
import com.splitmate.app.ui.components.LoadingIndicator
import com.splitmate.app.ui.components.MaterialShapes
import com.splitmate.app.ui.components.MorphPolygonShape
import com.splitmate.app.ui.components.rememberReducedMotionEnabled
import com.splitmate.app.ui.feel.Feel
import com.splitmate.app.ui.feel.feel

private object GoogleBrandColors {
    val Red = Color(red = 234, green = 67, blue = 53)
    val Blue = Color(red = 66, green = 133, blue = 244)
    val Yellow = Color(red = 251, green = 188, blue = 5)
    val Green = Color(red = 52, green = 168, blue = 83)
    val Plate = Color(red = 255, green = 255, blue = 255)
}

private val GoogleGMarkVector: ImageVector by lazy {
    ImageVector.Builder(
        name = "GoogleGMark",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 48f,
        viewportHeight = 48f
    ).apply {
        addPath(
            pathData = addPathNodes(
                "M24 9.5c3.54 0 6.71 1.22 9.21 3.6l6.85-6.85C35.9 2.38 30.47 0 24 0 14.62 0 6.51 5.38 2.56 13.22l7.98 6.19C12.43 13.72 17.74 9.5 24 9.5z"
            ),
            fill = SolidColor(GoogleBrandColors.Red)
        )
        addPath(
            pathData = addPathNodes(
                "M46.98 24.55c0-1.57-.15-3.09-.38-4.55H24v9.02h12.94c-.58 2.96-2.26 5.48-4.78 7.18l7.73 6c4.51-4.18 7.09-10.36 7.09-17.65z"
            ),
            fill = SolidColor(GoogleBrandColors.Blue)
        )
        addPath(
            pathData = addPathNodes(
                "M10.53 28.59c-.48-1.45-.76-2.99-.76-4.59s.27-3.14.76-4.59l-7.98-6.19C.92 16.46 0 20.12 0 24c0 3.88.92 7.54 2.56 10.78l7.97-6.19z"
            ),
            fill = SolidColor(GoogleBrandColors.Yellow)
        )
        addPath(
            pathData = addPathNodes(
                "M24 48c6.48 0 11.93-2.13 15.89-5.81l-7.73-6c-2.15 1.45-4.92 2.3-8.16 2.3-6.26 0-11.57-4.22-13.47-9.91l-7.98 6.19C6.51 42.62 14.62 48 24 48z"
            ),
            fill = SolidColor(GoogleBrandColors.Green)
        )
    }.build()
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun AccountSyncCard(
    state: AccountUiState,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    liveSyncLine: String? = null,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val reducedMotion = rememberReducedMotionEnabled()
    val haptic = LocalHapticFeedback.current

    var showSignOutDialog by remember { mutableStateOf(false) }
    var previousState by remember { mutableStateOf(state) }
    LaunchedEffect(state) {
        if (state != previousState) {
            when {
                state is AccountUiState.SignedIn && previousState is AccountUiState.SigningIn ->
                    haptic.feel(Feel.Confirm)
                state is AccountUiState.Error && previousState !is AccountUiState.Error ->
                    haptic.feel(Feel.Reject)
            }
            previousState = state
        }
    }

    if (showSignOutDialog) {
        AlertDialog(
            onDismissRequest = { showSignOutDialog = false },
            title = {
                Text(
                    text = "Sign out of Google?",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "Your trips stay on this phone.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptic.feel(Feel.Tick)
                        showSignOutDialog = false
                        onSignOut()
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(
                        text = "Sign out",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showSignOutDialog = false },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        )
    }

    val spatialFloatSpec = remember(reducedMotion, motionScheme) {
        if (reducedMotion) snap() else motionScheme.defaultSpatialSpec<Float>()
    }
    val spatialIntSizeSpec = remember(reducedMotion, motionScheme) {
        if (reducedMotion) snap() else motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntSize>()
    }
    val effectsColorSpec = remember(reducedMotion, motionScheme) {
        if (reducedMotion) snap() else motionScheme.defaultEffectsSpec<Color>()
    }
    val fastEffectsFloatSpec = remember(reducedMotion, motionScheme) {
        if (reducedMotion) snap() else motionScheme.fastEffectsSpec<Float>()
    }

    val emblemMorph = remember {
        Morph(MaterialShapes.Clover4Leaf, MaterialShapes.Sunny)
    }
    val morphProgress by animateFloatAsState(
        targetValue = if (state is AccountUiState.SignedIn) 1f else 0f,
        animationSpec = spatialFloatSpec,
        label = "AccountEmblemMorph"
    )
    val emblemContainerTarget = when (state) {
        is AccountUiState.SignedIn -> colorScheme.primary
        is AccountUiState.Error -> colorScheme.errorContainer
        AccountUiState.SignedOut, AccountUiState.SigningIn -> colorScheme.secondaryContainer
    }
    val emblemIconTarget = when (state) {
        is AccountUiState.SignedIn -> colorScheme.onPrimary
        is AccountUiState.Error -> colorScheme.onErrorContainer
        AccountUiState.SignedOut, AccountUiState.SigningIn -> colorScheme.onSecondaryContainer
    }
    val emblemContainerColor by animateColorAsState(
        targetValue = emblemContainerTarget,
        animationSpec = effectsColorSpec,
        label = "AccountEmblemContainer"
    )
    val emblemIconColor by animateColorAsState(
        targetValue = emblemIconTarget,
        animationSpec = effectsColorSpec,
        label = "AccountEmblemIcon"
    )

    Card(
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainerLowest),
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, colorScheme.outlineVariant, MaterialTheme.shapes.extraLarge)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize(animationSpec = spatialIntSizeSpec)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (state is AccountUiState.SigningIn) {
                    ContainedLoadingIndicator(
                        containerSize = 56.dp,
                        containerColor = emblemContainerColor,
                        indicatorColor = emblemIconColor,
                        contentDescription = "Signing in"
                    )
                } else {
                    val emblemShape = remember(emblemMorph, morphProgress) {
                        MorphPolygonShape(morph = emblemMorph, percentage = morphProgress)
                    }
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(emblemShape)
                            .background(emblemContainerColor),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = when (state) {
                                is AccountUiState.SignedIn -> Icons.Rounded.CloudDone
                                is AccountUiState.Error -> Icons.Rounded.ErrorOutline
                                AccountUiState.SignedOut, AccountUiState.SigningIn -> Icons.Rounded.CloudOff
                            },
                            contentDescription = null,
                            tint = emblemIconColor,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (state is AccountUiState.SignedIn) {
                        Surface(
                            shape = MaterialTheme.shapes.extraLarge,
                            color = colorScheme.primaryContainer,
                            contentColor = colorScheme.onPrimaryContainer
                        ) {
                            Text(
                                text = "Signed in",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }

                    val headingText = when (state) {
                        is AccountUiState.SignedIn -> state.displayName.ifBlank { "Signed in" }
                        AccountUiState.SignedOut,
                        AccountUiState.SigningIn,
                        is AccountUiState.Error -> "Turn on instant sync"
                    }
                    Text(
                        text = headingText,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.ExtraBold,
                        color = colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() }
                    )

                    if (state is AccountUiState.SignedIn && state.email.isNotBlank()) {
                        Text(
                            text = state.email,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            AnimatedContent(
                targetState = state,
                transitionSpec = {
                    fadeIn(animationSpec = fastEffectsFloatSpec) togetherWith
                        fadeOut(animationSpec = fastEffectsFloatSpec)
                },
                label = "AccountCardBody"
            ) { current ->
                when (current) {
                    AccountUiState.SignedOut,
                    is AccountUiState.Error -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Text(
                                text = "Sign in once. Your trips stay on this phone and work offline. Signing in lets changes reach your friends in seconds.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colorScheme.onSurfaceVariant
                            )

                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                listOf("Free", "Works offline", "Only your trip members").forEach { label ->
                                    Surface(
                                        shape = MaterialTheme.shapes.extraLarge,
                                        color = colorScheme.surfaceContainerHigh,
                                        contentColor = colorScheme.onSurfaceVariant,
                                        border = BorderStroke(1.dp, colorScheme.outlineVariant)
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }

                            if (current is AccountUiState.Error) {
                                Surface(
                                    shape = MaterialTheme.shapes.large,
                                    color = colorScheme.errorContainer,
                                    contentColor = colorScheme.onErrorContainer,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .semantics { liveRegion = LiveRegionMode.Polite }
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.ErrorOutline,
                                            contentDescription = null,
                                            tint = colorScheme.onErrorContainer,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Text(
                                            text = current.message,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = colorScheme.onErrorContainer
                                        )
                                    }
                                }
                            }

                            val buttonLabel = if (current is AccountUiState.Error) {
                                "Try again with Google"
                            } else {
                                "Continue with Google"
                            }
                            Button(
                                onClick = {
                                    haptic.feel(Feel.Confirm)
                                    onSignIn()
                                },
                                shapes = ButtonDefaults.shapes(),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colorScheme.inverseSurface,
                                    contentColor = colorScheme.inverseOnSurface
                                ),
                                contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .semantics { contentDescription = buttonLabel }
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = GoogleBrandColors.Plate,
                                    border = BorderStroke(0.5.dp, colorScheme.outlineVariant),
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Image(
                                            imageVector = GoogleGMarkVector,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(ButtonDefaults.IconSpacing))
                                Text(
                                    text = buttonLabel,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = colorScheme.inverseOnSurface
                                )
                            }
                        }
                    }

                    AccountUiState.SigningIn -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Text(
                                text = "Sign in once. Your trips stay on this phone and work offline. Signing in lets changes reach your friends in seconds.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colorScheme.onSurfaceVariant
                            )

                            Surface(
                                shape = MaterialTheme.shapes.large,
                                color = colorScheme.surfaceContainer,
                                contentColor = colorScheme.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    LoadingIndicator(
                                        size = 24.dp,
                                        color = colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = "Signing in…",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }

                    is AccountUiState.SignedIn -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = liveSyncLine ?: "You're ready for instant sync. It switches on in an upcoming update.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colorScheme.onSurfaceVariant,
                                modifier = Modifier.semantics {
                                    liveRegion = LiveRegionMode.Polite
                                }
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(
                                    onClick = { showSignOutDialog = true },
                                    shapes = ButtonDefaults.shapes(),
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Text(
                                        text = "Sign out",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
