package com.example

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ai.configureAppCheck
import com.example.core.NairoCoordinator
import com.example.ui.MemoryVaultScreen
import com.example.ui.NairoViewModel
import com.example.ui.SystemControlsScreen
import com.example.ui.VoiceConsoleScreen
import com.example.ui.theme.NairoTheme

private enum class NairoDestination {
    VOICE,
    MEMORY,
    CONTROLS
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1: Configure Firebase App Check with launch Intent before UI or ViewModels.
        configureAppCheck(this, intent)

        // STEP 2: Enable Edge-to-Edge layout and render NAIRO UI.
        enableEdgeToEdge()
        setContent {
            NairoTheme {
                NairoRootApp()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val coordinator = NairoCoordinator.getInstance(this)
        coordinator.refreshPermissions()
        coordinator.refreshVoices()
    }

    override fun onDestroy() {
        if (isFinishing && !com.example.service.FloatingBubbleService.isRunning) {
            NairoCoordinator.getInstance(this).releaseVoiceResources()
        }
        super.onDestroy()
    }
}

@Composable
private fun NairoRootApp(
    viewModel: NairoViewModel = viewModel()
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val memories by viewModel.filteredMemories.collectAsStateWithLifecycle()
    val memorySearch by viewModel.memorySearchQuery.collectAsStateWithLifecycle()

    var currentTab by rememberSaveable { mutableStateOf(NairoDestination.VOICE) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshPermissions()
        if (granted) {
            viewModel.toggleVoiceListening()
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshPermissions()
    }

    val overlaySettingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshPermissions()
        if (Settings.canDrawOverlays(context)) {
            viewModel.setBubbleEnabled(true)
        }
    }

    val accessibilitySettingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshPermissions()
    }

    fun requestMicrophoneOrToggle() {
        if (uiState.isMicGranted) {
            viewModel.toggleVoiceListening()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun requestOverlayPermission() {
        if (!Settings.canDrawOverlays(context)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            overlaySettingsLauncher.launch(intent)
        } else {
            viewModel.setBubbleEnabled(!uiState.isBubbleRunning)
        }
    }

    fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        accessibilitySettingsLauncher.launch(intent)
    }

    fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.refreshPermissions()
        }
    }

    // Ensure system Back returns from secondary tabs to the Voice Console.
    BackHandler(enabled = currentTab != NairoDestination.VOICE) {
        currentTab = NairoDestination.VOICE
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                brush = Brush.radialGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                        MaterialTheme.colorScheme.secondary.copy(alpha = 0.08f),
                        MaterialTheme.colorScheme.background
                    ),
                    center = Offset(520f, 180f),
                    radius = 1100f
                )
            )
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)
                ) {
                    NavigationBarItem(
                        selected = currentTab == NairoDestination.VOICE,
                        onClick = { currentTab = NairoDestination.VOICE },
                        modifier = Modifier.testTag("nav_voice_tab"),
                        icon = {
                            Icon(
                                imageVector = if (currentTab == NairoDestination.VOICE) {
                                    Icons.Filled.GraphicEq
                                } else {
                                    Icons.Outlined.GraphicEq
                                },
                                contentDescription = stringResource(R.string.nav_voice)
                            )
                        },
                        label = { Text(stringResource(R.string.nav_voice)) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer
                        )
                    )
                    NavigationBarItem(
                        selected = currentTab == NairoDestination.MEMORY,
                        onClick = { currentTab = NairoDestination.MEMORY },
                        modifier = Modifier.testTag("nav_memory_tab"),
                        icon = {
                            Icon(
                                imageVector = if (currentTab == NairoDestination.MEMORY) {
                                    Icons.Filled.Psychology
                                } else {
                                    Icons.Outlined.Psychology
                                },
                                contentDescription = stringResource(R.string.nav_memories)
                            )
                        },
                        label = { Text(stringResource(R.string.nav_memories)) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer
                        )
                    )
                    NavigationBarItem(
                        selected = currentTab == NairoDestination.CONTROLS,
                        onClick = { currentTab = NairoDestination.CONTROLS },
                        modifier = Modifier.testTag("nav_controls_tab"),
                        icon = {
                            Icon(
                                imageVector = if (currentTab == NairoDestination.CONTROLS) {
                                    Icons.Filled.Tune
                                } else {
                                    Icons.Outlined.Tune
                                },
                                contentDescription = stringResource(R.string.nav_controls)
                            )
                        },
                        label = { Text(stringResource(R.string.nav_controls)) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer
                        )
                    )
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                AnimatedContent(
                    targetState = currentTab,
                    label = "nairo_tab_transition"
                ) { destination ->
                    when (destination) {
                        NairoDestination.VOICE -> VoiceConsoleScreen(
                            uiState = uiState,
                            onToggleVoice = ::requestMicrophoneOrToggle,
                            onStopVoice = viewModel::stopAllVoice,
                            onSendText = viewModel::sendQuery,
                            onToggleAutoSpeak = viewModel::setAutoSpeak,
                            onToggleBubble = ::requestOverlayPermission,
                            onClearChat = viewModel::clearConversation,
                            onDismissError = viewModel::dismissError,
                            onOpenControls = { currentTab = NairoDestination.CONTROLS }
                        )

                        NairoDestination.MEMORY -> MemoryVaultScreen(
                            memories = memories,
                            searchQuery = memorySearch,
                            onSearchChange = viewModel::updateMemorySearch,
                            onAddMemory = viewModel::saveManualMemory,
                            onDeleteMemory = viewModel::deleteMemory,
                            onClearAllMemories = viewModel::clearAllMemories
                        )

                        NairoDestination.CONTROLS -> SystemControlsScreen(
                            uiState = uiState,
                            onRequestMicPermission = {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            },
                            onRequestOverlayPermission = ::requestOverlayPermission,
                            onOpenAccessibilitySettings = ::openAccessibilitySettings,
                            onRequestNotificationPermission = ::requestNotifications,
                            onToggleBubble = { enabled ->
                                if (enabled && !uiState.isOverlayGranted) {
                                    requestOverlayPermission()
                                } else {
                                    viewModel.setBubbleEnabled(enabled)
                                }
                            },
                            onToggleAutoSpeak = viewModel::setAutoSpeak,
                            onSelectVoice = viewModel::selectVoice,
                            onUpdateSpeechTuning = viewModel::updateSpeechTuning,
                            onTestVoice = viewModel::testCurrentVoice,
                            onOpenTtsVoiceData = {
                                try {
                                    context.startActivity(viewModel.buildInstallTtsDataIntent())
                                } catch (_: Exception) {
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}
