package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.engine.build.ResultBundlePackager
import com.example.model.BuildArtifact
import com.example.ui.Zip2ApkViewModel
import com.example.ui.navigation.Routes
import com.example.ui.screens.DiagnosticsScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.ResultScreen
import com.example.ui.theme.Zip2ApkTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            Zip2ApkTheme {
                Zip2ApkApp()
            }
        }
    }
}

@Composable
fun Zip2ApkApp(
    viewModel: Zip2ApkViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val context = LocalContext.current

    var pendingExportArtifact by remember { mutableStateOf<BuildArtifact?>(null) }
    var pendingExportBundle by remember { mutableStateOf<com.example.model.BuildResult?>(null) }

    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.onZipSelected(uri)
        }
    }

    val toolchainPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importToolchainPack(uri)
        }
    }

    val createArtifactLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")
    ) { destUri ->
        val artifact = pendingExportArtifact
        pendingExportArtifact = null
        if (destUri != null && artifact != null) {
            viewModel.exportArtifactToUri(artifact, destUri)
        }
    }

    val createAabLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { destUri ->
        val artifact = pendingExportArtifact
        pendingExportArtifact = null
        if (destUri != null && artifact != null) {
            viewModel.exportArtifactToUri(artifact, destUri)
        }
    }

    val createBundleZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { destUri ->
        val bundle = pendingExportBundle
        pendingExportBundle = null
        if (destUri != null && bundle != null) {
            viewModel.exportOutputsZipToUri(bundle, destUri)
        }
    }

    LaunchedEffect(uiState.pendingNavigateToResult) {
        if (uiState.pendingNavigateToResult) {
            viewModel.consumeResultNavigation()
            navController.navigate(Routes.ROUTE_RESULT) {
                launchSingleTop = true
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = Routes.ROUTE_HOME
    ) {
        composable(Routes.ROUTE_HOME) {
            HomeScreen(
                uiState = uiState,
                onSelectZipClick = {
                    zipPickerLauncher.launch(
                        arrayOf(
                            "application/zip",
                            "application/x-zip-compressed",
                            "application/octet-stream",
                            "*/*"
                        )
                    )
                },
                onClearZipClick = viewModel::clearSelectedZip,
                onStartApkClick = viewModel::startApkBuild,
                onOpenResultClick = {
                    navController.navigate(Routes.ROUTE_RESULT) {
                        launchSingleTop = true
                    }
                },
                onOpenDiagnosticsClick = {
                    viewModel.refreshDiagnostics()
                    navController.navigate(Routes.ROUTE_DIAGNOSTICS) {
                        launchSingleTop = true
                    }
                },
                onUpdateBuildOptions = viewModel::updateBuildOptions,
                onSnackbarDismissed = viewModel::clearSnackbar
            )
        }

        composable(Routes.ROUTE_RESULT) {
            ResultScreen(
                buildResult = viewModel.currentBuildResult(),
                installStatus = uiState.installStatus,
                onBackClick = { navController.popBackStack() },
                onInstallApk = { artifact ->
                    viewModel.installApk(artifact) { confirmIntent ->
                        runCatching { context.startActivity(confirmIntent) }
                    }
                },
                onOpenInstallSettings = {
                    runCatching { context.startActivity(viewModel.createUnknownAppSourcesIntent()) }
                },
                onLaunchInstalledApp = { packageName ->
                    viewModel.launchInstalledApp(packageName)
                },
                onDownloadArtifact = { artifact ->
                    pendingExportArtifact = artifact
                    if (artifact.variant == com.example.model.ArtifactVariant.RELEASE_AAB) {
                        createAabLauncher.launch(artifact.fileName)
                    } else {
                        createArtifactLauncher.launch(artifact.fileName)
                    }
                },
                onDownloadOutputsZip = { result ->
                    pendingExportBundle = result
                    createBundleZipLauncher.launch("${ResultBundlePackager.buildOutputsFolderName(result)}.zip")
                },
                onShareArtifact = { artifact ->
                    viewModel.buildShareIntent(artifact)?.let { shareIntent ->
                        runCatching {
                            context.startActivity(Intent.createChooser(shareIntent, "Share ${artifact.fileName}"))
                        }
                    }
                },
                onShareOutputsZip = { result ->
                    viewModel.buildShareOutputsZipIntent(result)?.let { shareIntent ->
                        runCatching {
                            context.startActivity(Intent.createChooser(shareIntent, "Share APK Outputs Folder ZIP"))
                        }
                    }
                },
                onBuildAgainClick = {
                    viewModel.resetForNewBuild()
                    navController.popBackStack(Routes.ROUTE_HOME, inclusive = false)
                }
            )
        }

        composable(Routes.ROUTE_DIAGNOSTICS) {
            DiagnosticsScreen(
                assessment = uiState.pipeline.toolchainAssessment,
                isImporting = uiState.isImportingToolchain,
                onBackClick = { navController.popBackStack() },
                onImportToolchainClick = {
                    toolchainPickerLauncher.launch(
                        arrayOf(
                            "application/zip",
                            "application/x-zip-compressed",
                            "application/octet-stream",
                            "*/*"
                        )
                    )
                }
            )
        }
    }
}
