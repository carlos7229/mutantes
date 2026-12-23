package com.vozagent.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.vozagent.app.ui.VozAgentApp
import com.vozagent.app.ui.VozAgentViewModel
import com.vozagent.app.ui.theme.VozAgentTheme

class MainActivity : ComponentActivity() {

    private val viewModel: VozAgentViewModel by viewModels {
        val app = application as VozAgentApplication
        VozAgentViewModel.factory(app, app.container)
    }

    private val requestMicPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshSystemStatus()
    }

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshSystemStatus()
    }

    private val pickModelZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.importLocalModelZip(uri)
        }
    }

    private val pickLocalLlmModelLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.importLocalLlmModel(uri)
        }
    }

    private val pickLoraAdapterLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.importLoraAdapter(uri)
        }
    }

    private val exportDatasetLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/jsonl")
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.exportTrainingDataset(uri)
        }
    }

    private val exportDiagnosticsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.exportDiagnosticsReport(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            VozAgentTheme {
                VozAgentApp(
                    viewModel = viewModel,
                    onRequestMicPermission = {
                        requestMicPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    onRequestNotificationPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onOpenAccessibilitySettings = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onOpenAppInfoSettings = {
                        startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", packageName, null)
                            )
                        )
                    },
                    onOpenBatterySettings = {
                        runCatching {
                            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }.onFailure {
                            startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", packageName, null)
                                )
                            )
                        }
                    },
                    onPickModelZip = {
                        pickModelZipLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
                    },
                    onPickLocalLlmModel = {
                        pickLocalLlmModelLauncher.launch(arrayOf("*/*"))
                    },
                    onPickLoraAdapter = {
                        pickLoraAdapterLauncher.launch(arrayOf("*/*"))
                    },
                    onExportTrainingDataset = {
                        exportDatasetLauncher.launch("vozagent-training-dataset.jsonl")
                    },
                    onExportDiagnostics = {
                        exportDiagnosticsLauncher.launch("vozagent-diagnostico.txt")
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshSystemStatus()
    }
}
