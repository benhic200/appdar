package com.benhic.appdar

import android.location.LocationManager
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import kotlinx.coroutines.delay
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Widgets
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.hilt.navigation.compose.hiltViewModel
import com.benhic.appdar.data.local.settings.RegionPreference
import com.benhic.appdar.feature.settings.RegionDropdown
import com.benhic.appdar.feature.settings.SettingsViewModel
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

private data class OnboardingStep(
    val icon: ImageVector,
    val title: String,
    val content: @Composable () -> Unit
)

@Composable
fun OnboardingScreen(
    permissionState: PermissionState,
    onRequestPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onComplete: () -> Unit
) {
    var step by remember { mutableStateOf(0) }
    val totalSteps = 7
    val settingsViewModel: SettingsViewModel = hiltViewModel()
    val dashboardViewModel: DashboardViewModel = hiltViewModel()
    val branchStatusMessage by dashboardViewModel.branchStatusMessage.collectAsState()
    val branchDownloadProgress by dashboardViewModel.branchDownloadProgress.collectAsState()
    val dashboardState by dashboardViewModel.state.collectAsState()
    val downloadStepIndex = 4
    val downloadComplete = dashboardState !is DashboardState.Loading

    val steps = listOf(
        OnboardingStep(
            icon = Icons.Filled.Star,
            title = "Welcome to Appdar"
        ) {
            WelcomeStepContent()
        },
        OnboardingStep(
            icon = Icons.Filled.LocationOn,
            title = "Location Access"
        ) {
            LocationStepContent(permissionState, onRequestPermission, onOpenAppSettings)
        },
        OnboardingStep(
            icon = Icons.Filled.Settings,
            title = "Keep Appdar Running"
        ) {
            BatteryStepContent(onOpenAppSettings, onOpenBatterySettings)
        },
        OnboardingStep(
            icon = Icons.Filled.LocationOn,
            title = "Your Region"
        ) {
            RegionStepContent(settingsViewModel)
        },
        OnboardingStep(
            icon = Icons.Filled.LocationOn,
            title = "Setting Up"
        ) {
            DownloadStepContent(
                statusMessage = branchStatusMessage,
                downloadProgress = branchDownloadProgress,
                dashboardState = dashboardState,
                onTriggerDownload = { dashboardViewModel.refresh(force = true) }
            )
        },
        OnboardingStep(
            icon = Icons.Filled.Widgets,
            title = "Add the Widget"
        ) {
            WidgetStepContent()
        },
        OnboardingStep(
            icon = Icons.Filled.Check,
            title = "You're All Set!"
        ) {
            DoneStepContent()
        }
    )

    val current = steps[step]

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Step dots
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            repeat(totalSteps) { i ->
                Box(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .size(if (i == step) 12.dp else 8.dp)
                        .clip(CircleShape)
                        .background(
                            if (i <= step) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant
                        )
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Animated page content
        AnimatedContent(
            targetState = step,
            transitionSpec = {
                if (targetState > initialState) {
                    (slideInHorizontally { it } + fadeIn()) togetherWith
                        (slideOutHorizontally { -it } + fadeOut())
                } else {
                    (slideInHorizontally { -it } + fadeIn()) togetherWith
                        (slideOutHorizontally { it } + fadeOut())
                }
            },
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            label = "onboarding_step"
        ) { targetStep ->
            val targetCurrent = steps[targetStep]
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Top
            ) {
                Spacer(modifier = Modifier.height(16.dp))
                // Icon
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(80.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = targetCurrent.icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(40.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))
                Text(
                    text = targetCurrent.title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(16.dp))
                targetCurrent.content()
                Spacer(modifier = Modifier.height(16.dp))
            }
        }

        // Navigation buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (step > 0) {
                OutlinedButton(onClick = { step-- }) {
                    Text("Back")
                }
            } else {
                Spacer(modifier = Modifier.width(1.dp))
            }

            val isLast = step == totalSteps - 1
            val nextEnabled = step != downloadStepIndex || downloadComplete
            Button(
                onClick = {
                    if (isLast) onComplete()
                    else step++
                },
                enabled = nextEnabled,
                colors = if (isLast) ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary
                ) else ButtonDefaults.buttonColors()
            ) {
                Text(if (isLast) "Start Using Appdar" else "Next")
            }
        }
    }
}

@Composable
private fun WelcomeStepContent() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = "Appdar shows you the apps for businesses near you — right on your home screen widget.",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(modifier = Modifier.height(24.dp))
        Text(
            text = "In the next few steps we'll set up:",
            style = MaterialTheme.typography.titleSmall,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(12.dp))
        SetupItem(icon = Icons.Filled.LocationOn, text = "Location permission for distance detection")
        SetupItem(icon = Icons.Filled.Settings, text = "Background permissions so the widget stays fresh")
        SetupItem(icon = Icons.Filled.Widgets, text = "The home screen widget")
    }
}

@Composable
private fun LocationStepContent(
    permissionState: PermissionState,
    onRequestPermission: () -> Unit,
    onOpenAppSettings: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = "Appdar needs your location to calculate distances to nearby businesses and automatically show relevant apps.",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(modifier = Modifier.height(20.dp))

        when (permissionState) {
            PermissionState.GRANTED -> {
                StatusCard(
                    granted = true,
                    title = "Location granted",
                    body = "Fine + background location are active. The widget can now detect your position."
                )
            }
            PermissionState.DENIED -> {
                StatusCard(
                    granted = false,
                    title = "Location not granted",
                    body = "Tap below to open App Settings → Permissions → Location → set to \"Always\"."
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = onRequestPermission,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Grant Location Permission")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Tip: Android 10+ requires setting location to \"Allow all the time\" (not just \"While using\") for background updates.",
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Android 12+: If asked to choose between \"Precise\" and \"Approximate\" location, select \"Precise\" for accurate distance calculations.",
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )
                }
            }
            PermissionState.UNKNOWN -> {
                AppdarRadarAnimation(Modifier.size(96.dp))
            }
        }
    }
}

@Composable
private fun BatteryStepContent(
    onOpenAppSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = "For the widget to stay fresh, Appdar needs to run in the background. A couple of settings help on most devices.",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(modifier = Modifier.height(20.dp))

        // All devices — battery optimisation
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("All devices — Disable Battery Optimisation", fontWeight = FontWeight.SemiBold)
                Text(
                    "Settings → Apps → Appdar → Battery → Unrestricted (or \"No restrictions\")",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(onClick = onOpenBatterySettings, modifier = Modifier.fillMaxWidth()) {
                    Text("Open Battery Settings")
                }
            }
        }

        // Android 13+ notification permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Spacer(modifier = Modifier.height(12.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Android 13+ — Allow Notifications", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Android 13 requires you to grant notification permission. " +
                        "Appdar shows a brief notification during the initial branch data download.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(onClick = onOpenAppSettings, modifier = Modifier.fillMaxWidth()) {
                        Text("Open App Settings")
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Manufacturer-specific tips
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Manufacturer-specific steps", fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(8.dp))
                ManufacturerTip(
                    brand = "Xiaomi / MIUI",
                    tip = "Settings → Apps → Appdar → Autostart → ON"
                )
                ManufacturerTip(
                    brand = "Samsung / One UI",
                    tip = "Settings → Device Care → Battery → Background usage limits → Never sleeping apps → add Appdar"
                )
                ManufacturerTip(
                    brand = "Huawei / EMUI",
                    tip = "Settings → Apps → Appdar → App Launch → Manage manually → enable Auto-launch and Run in background"
                )
                ManufacturerTip(
                    brand = "OnePlus / OxygenOS",
                    tip = "Settings → Battery → Battery optimisation → All apps → Appdar → Don't optimise"
                )
                ManufacturerTip(
                    brand = "Oppo / Realme / ColorOS",
                    tip = "Phone Manager → Privacy Permissions → Startup manager → enable Appdar"
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Not sure which applies to you? Open Battery Settings above and search for Appdar.",
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun ManufacturerTip(brand: String, tip: String) {
    Column(modifier = Modifier.padding(vertical = 4.dp)) {
        Text(
            text = brand,
            fontWeight = FontWeight.Medium,
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            text = tip,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun WidgetStepContent() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = "The widget lives on your home screen and shows nearby businesses as clickable app icons.",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(modifier = Modifier.height(20.dp))
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                NumberedStep(number = "1", text = "Go to your home screen")
                NumberedStep(number = "2", text = "Long-press on an empty area")
                NumberedStep(number = "3", text = "Tap \"Widgets\"")
                NumberedStep(number = "4", text = "Find \"Appdar\" in the list")
                NumberedStep(number = "5", text = "Drag it to your home screen and resize as needed")
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Tap the refresh button on the widget any time to update the list. It also refreshes automatically based on your settings.",
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun DoneStepContent() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = "Appdar is ready to use. Here's a quick reminder of what you can do:",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(modifier = Modifier.height(20.dp))
        SetupItem(icon = Icons.Filled.LocationOn, text = "Nearby tab — see businesses close to you now")
        SetupItem(icon = Icons.Filled.Home, text = "Location Profiles — pick apps for Home, Work, and custom locations")
        SetupItem(icon = Icons.Filled.Star, text = "My Businesses — add your own places")
        SetupItem(icon = Icons.Filled.Widgets, text = "Widget — live on your home screen")
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Access this guide any time from the drawer → Guide.",
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center
        )
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun RegionStepContent(settingsViewModel: SettingsViewModel) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var selected by remember { mutableStateOf(RegionPreference.AUTO) }

    // Auto-detect from last known location and pre-select the dropdown
    LaunchedEffect(Unit) {
        val lm = context.getSystemService(LocationManager::class.java)
        val loc = lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            ?: lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        if (loc != null) {
            val detected = when {
                loc.latitude in 49.5..61.0   && loc.longitude in -11.0..2.0     -> RegionPreference.UK
                loc.latitude in 24.0..49.5   && loc.longitude in -125.0..-66.0  -> RegionPreference.US
                loc.latitude in -43.6..-10.0 && loc.longitude in 113.3..153.6   -> RegionPreference.AU
                loc.latitude in -47.4..-34.4 && loc.longitude in 166.4..178.6   -> RegionPreference.NZ
                else -> RegionPreference.AUTO
            }
            selected = detected
            settingsViewModel.updateRegionPreference(detected)
        }
    }

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = "Tell Appdar where you are so it can show the right brands and download the correct map data.",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(modifier = Modifier.height(20.dp))
        RegionDropdown(
            selected = selected,
            onSelect = { pref ->
                selected = pref
                settingsViewModel.updateRegionPreference(pref)
            }
        )
        Spacer(modifier = Modifier.height(12.dp))
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "Currently available in UK+Ireland, US, Australia, and New Zealand. More regions coming soon.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "You can change this any time in Settings → Region.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun DownloadStepContent(
    statusMessage: String?,
    downloadProgress: Pair<Int, Int>?,
    dashboardState: DashboardState,
    onTriggerDownload: () -> Unit
) {
    val downloadCompleted = dashboardState is DashboardState.Nearby || dashboardState is DashboardState.AtProfile
    val setupFailed = dashboardState is DashboardState.Error || dashboardState is DashboardState.NoLocation

    val cyclingMessages = remember {
        listOf(
            "This only happens once — updates silently every 30 days after that",
            "Storing branch locations locally for offline use too",
            "Once saved, your nearest branch loads instantly — no waiting",
            "No need to stay on this screen — it'll open automatically",
            "Asking Overpass API very nicely for all of this...",
            "After this, results update in under a second as you move"
        )
    }
    var msgIndex by remember { mutableStateOf(0) }

    // Start once after location permission and region selection, not on every recomposition.
    LaunchedEffect(Unit) { onTriggerDownload() }
    LaunchedEffect(Unit) {
        while (true) {
            delay(4_000L)
            msgIndex = (msgIndex + 1) % cyclingMessages.size
        }
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = when {
                downloadCompleted -> "All done! Location data is ready."
                setupFailed -> "Location data is not ready yet. You can retry or continue setup."
                else -> "Preparing local branch locations. A bundled starter pack loads without a network download."
            },
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = "Locations are saved on your device for offline use. A missing country pack is downloaded from OpenStreetMap.",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (!downloadCompleted && !setupFailed) {
            AppdarRadarAnimation(Modifier.size(96.dp))
            Spacer(Modifier.height(4.dp))
        }

        val dpCurrent = downloadProgress?.first ?: 0
        val dpTotal   = downloadProgress?.second ?: 0
        if (dpTotal > 0 && !setupFailed) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    repeat(dpTotal) { i ->
                        Box(
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .size(if (i == dpCurrent - 1) 12.dp else 8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (i < dpCurrent) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant
                                )
                        )
                    }
                }
                Text(
                    text = if (downloadCompleted) "Complete" else "$dpCurrent of $dpTotal",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LinearProgressIndicator(
                    progress = { dpCurrent.toFloat() / dpTotal },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }
        } else if (!downloadCompleted && !setupFailed) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
        }
        Text(
            text = when {
                downloadCompleted -> "Location data saved — ready to go!"
                dashboardState is DashboardState.Error -> dashboardState.message
                setupFailed -> "Check location permission and try again."
                else -> statusMessage ?: "Starting up…"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        if (setupFailed) OutlinedButton(onClick = onTriggerDownload) { Text("Retry") }
        if (!downloadCompleted && !setupFailed) AnimatedContent(
            targetState = msgIndex,
            transitionSpec = { fadeIn(tween(600)) togetherWith fadeOut(tween(600)) },
            label = "download_msg"
        ) { idx ->
            Text(
                text = cyclingMessages[idx],
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

// ── Small shared composables ───────────────────────────────────────────────

@Composable
private fun SetupItem(icon: ImageVector, text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun NumberedStep(number: String, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(28.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = number,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun StatusCard(granted: Boolean, title: String, body: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (granted) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = if (granted) "✅  $title" else "❌  $title",
                fontWeight = FontWeight.SemiBold,
                color = if (granted) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onErrorContainer
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = if (granted) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onErrorContainer
            )
        }
    }
}
