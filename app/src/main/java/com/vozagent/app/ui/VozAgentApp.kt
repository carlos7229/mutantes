package com.vozagent.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ListAlt
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vozagent.app.ui.screens.CommandsScreen
import com.vozagent.app.ui.screens.DashboardScreen
import com.vozagent.app.ui.screens.SettingsScreen

private enum class VozTab(val label: String, val icon: ImageVector) {
    DASHBOARD("Agente", Icons.Rounded.GraphicEq),
    COMMANDS("Comandos", Icons.AutoMirrored.Rounded.ListAlt),
    SETTINGS("Ajustes", Icons.Rounded.Tune)
}

@Composable
fun VozAgentApp(
    viewModel: VozAgentViewModel,
    onRequestMicPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppInfoSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onPickModelZip: () -> Unit,
    onPickLocalLlmModel: () -> Unit,
    onPickLoraAdapter: () -> Unit,
    onExportTrainingDataset: () -> Unit,
    onExportDiagnostics: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var selectedTabIndex by rememberSaveable { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.transientMessage) {
        val msg = uiState.transientMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearTransientMessage()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                VozTab.entries.forEachIndexed { index, tab ->
                    NavigationBarItem(
                        selected = selectedTabIndex == index,
                        onClick = { selectedTabIndex = index },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) }
                    )
                }
            }
        }
    ) { innerPadding ->
        when (VozTab.entries[selectedTabIndex]) {
            VozTab.DASHBOARD -> DashboardScreen(
                uiState = uiState,
                onStartListening = viewModel::startListeningService,
                onStopListening = viewModel::stopListeningService,
                onPushToTalk = viewModel::triggerPushToTalk,
                onSubmitTextCommand = viewModel::executeManualCommand,
                onRequestMicPermission = onRequestMicPermission,
                onRequestNotificationPermission = onRequestNotificationPermission,
                onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                onOpenAppInfoSettings = onOpenAppInfoSettings,
                onOpenBatterySettings = onOpenBatterySettings,
                onOpenModelSetup = { selectedTabIndex = VozTab.SETTINGS.ordinal },
                modifier = Modifier.padding(innerPadding)
            )

            VozTab.COMMANDS -> CommandsScreen(
                history = uiState.runtime.history,
                onRunCommand = viewModel::executeManualCommand,
                onTeachCorrection = viewModel::teachCorrection,
                onClearHistory = viewModel::clearHistory,
                modifier = Modifier.padding(innerPadding)
            )

            VozTab.SETTINGS -> SettingsScreen(
                uiState = uiState,
                onPrepareBundledModel = viewModel::prepareBundledSpanishModel,
                onPickLocalModelZip = onPickModelZip,
                onDeleteModel = viewModel::deleteInstalledModel,
                onPickLocalLlmModel = onPickLocalLlmModel,
                onPickLoraAdapter = onPickLoraAdapter,
                onDeleteLocalLlmModel = viewModel::deleteLocalLlmModel,
                onDeleteLoraAdapter = viewModel::deleteLoraAdapter,
                onExportTrainingDataset = onExportTrainingDataset,
                onDeleteLearnedAlias = viewModel::deleteLearnedAlias,
                onDeleteLearnedRoutine = viewModel::deleteLearnedRoutine,
                onClearTrainingExamples = viewModel::clearTrainingExamples,
                onUpdateWakeWord = viewModel::updateWakeWord,
                onToggleWakeWord = viewModel::setWakeWordEnabled,
                onToggleContinuousConversation = viewModel::setContinuousConversationEnabled,
                onToggleGuidedConfirmation = viewModel::setGuidedConfirmationEnabled,
                onSelectSpeechEngineMode = viewModel::setSpeechEngineMode,
                onTriggerSpanishPackDownload = viewModel::triggerSpanishOnDevicePackDownload,
                onToggleTts = viewModel::setTtsFeedbackEnabled,
                onToggleLlmFallback = viewModel::setLocalLlmFallbackEnabled,
                onToggleFinancialShield = viewModel::setFinancialShieldEnabled,
                onToggleStrictAllowlist = viewModel::setStrictAllowlistMode,
                onToggleCustomBlockedPackage = viewModel::toggleCustomBlockedPackage,
                onToggleCustomAllowedPackage = viewModel::toggleCustomAllowedPackage,
                onRefreshInstalledApps = viewModel::loadInstalledApps,
                onCommandWindowChanged = viewModel::setCommandWindowSeconds,
                onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                onExportDiagnostics = onExportDiagnostics,
                onClearDiagnostics = viewModel::clearDiagnosticLogs,
                modifier = Modifier.padding(innerPadding)
            )
        }
    }
}
