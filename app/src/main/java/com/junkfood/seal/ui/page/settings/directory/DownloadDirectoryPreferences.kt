@file:OptIn(ExperimentalPermissionsApi::class)

package com.junkfood.seal.ui.page.settings.directory

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.SdCardAlert
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderDelete
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderSpecial
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.SdCard
import androidx.compose.material.icons.outlined.SnippetFolder
import androidx.compose.material.icons.outlined.Spellcheck
import androidx.compose.material.icons.outlined.TabUnselected
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.PermissionStatus
import com.google.accompanist.permissions.rememberPermissionState
import com.junkfood.seal.App
import com.junkfood.seal.R
import com.junkfood.seal.ui.common.booleanState
import com.junkfood.seal.ui.component.BackButton
import com.junkfood.seal.ui.component.ConfirmButton
import com.junkfood.seal.ui.component.DialogSingleChoiceItem
import com.junkfood.seal.ui.component.DismissButton
import com.junkfood.seal.ui.component.LinkButton
import com.junkfood.seal.ui.component.OutlinedButtonChip
import com.junkfood.seal.ui.component.PreferenceInfo
import com.junkfood.seal.ui.component.PreferenceItem
import com.junkfood.seal.ui.component.PreferenceSubtitle
import com.junkfood.seal.ui.component.PreferenceSwitch
import com.junkfood.seal.ui.component.PreferenceSwitchWithDivider
import com.junkfood.seal.ui.component.PreferencesHintCard
import com.junkfood.seal.ui.component.SealDialog
import com.junkfood.seal.util.COMMAND_DIRECTORY
import com.junkfood.seal.util.CUSTOM_COMMAND
import com.junkfood.seal.util.CUSTOM_OUTPUT_TEMPLATE
import com.junkfood.seal.util.DownloadUtil
import com.junkfood.seal.util.FileUtil
import com.junkfood.seal.util.FileUtil.getConfigDirectory
import com.junkfood.seal.util.FileUtil.getExternalTempDir
import com.junkfood.seal.util.OUTPUT_TEMPLATE
import com.junkfood.seal.util.PRIVATE_DIRECTORY
import com.junkfood.seal.util.PreferenceUtil
import com.junkfood.seal.util.PreferenceUtil.getBoolean
import com.junkfood.seal.util.PreferenceUtil.getString
import com.junkfood.seal.util.PreferenceUtil.updateBoolean
import com.junkfood.seal.util.PreferenceUtil.updateString
import com.junkfood.seal.util.RESTRICT_FILENAMES
import com.junkfood.seal.util.SDCARD_DOWNLOAD
import com.junkfood.seal.util.SDCARD_URI
import com.junkfood.seal.util.SHIZUKU_MOVE_ENABLED
import com.junkfood.seal.util.SUBDIRECTORY_EXTRACTOR
import com.junkfood.seal.util.SUBDIRECTORY_PLAYLIST_TITLE
import com.junkfood.seal.util.ShizukuFileAccess
import com.junkfood.seal.util.ShizukuFileAccess.ShizukuStatus
import com.junkfood.seal.util.storage.DestinationProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

private const val ytdlpOutputTemplateReference = "https://github.com/yt-dlp/yt-dlp#output-template"
private val PublicDownloadsDirectory =
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).path
private val PublicDocumentDirectory =
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).path
private const val ytdlpFilesystemReference = "https://github.com/yt-dlp/yt-dlp#filesystem-options"

private fun String.isValidDirectory(): Boolean {
    val normalized = replace('\\', '/').trimEnd('/')
    return isBlank() ||
        listOf(PublicDownloadsDirectory, PublicDocumentDirectory).any { root ->
            normalized == root || normalized.startsWith("$root/")
        }
}

enum class Directory {
    AUDIO,
    VIDEO,
    SDCARD,
    CUSTOM_COMMAND,
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun DownloadDirectoryPreferences(onNavigateBack: () -> Unit) {

    val uriHandler = LocalUriHandler.current
    val clipboardManager = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val scrollBehavior =
        TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
            rememberTopAppBarState(),
            canScroll = { true },
        )
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    var showSubdirectoryDialog by remember { mutableStateOf(false) }

    var isPrivateDirectoryEnabled by remember { mutableStateOf(PRIVATE_DIRECTORY.getBoolean()) }

    var videoDirectoryText by
        remember(isPrivateDirectoryEnabled) {
            mutableStateOf(
                if (!isPrivateDirectoryEnabled) App.videoDownloadDir else App.privateDownloadDir
            )
        }
    var audioDirectoryText by
        remember(isPrivateDirectoryEnabled) {
            mutableStateOf(
                if (!isPrivateDirectoryEnabled) App.audioDownloadDir else App.privateDownloadDir
            )
        }
    var sdcardUri by remember { mutableStateOf(SDCARD_URI.getString()) }
    var customCommandDirectory by remember { mutableStateOf(COMMAND_DIRECTORY.getString()) }
    var customCommandDraft by remember { mutableStateOf(customCommandDirectory) }

    var sdcardDownload by remember { mutableStateOf(SDCARD_DOWNLOAD.getBoolean()) }

    var shizukuMoveEnabled by remember { mutableStateOf(SHIZUKU_MOVE_ENABLED.getBoolean()) }
    var shizukuStatus by remember { mutableStateOf(ShizukuFileAccess.currentStatus()) }
    var hasAllFilesAccess by remember {
        mutableStateOf(Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager())
    }

    var showClearTempDialog by remember { mutableStateOf(false) }
    var showCustomCommandDirectoryDialog by remember { mutableStateOf(false) }

    var editingDirectory by remember { mutableStateOf(Directory.VIDEO) }

    val isCustomCommandEnabled by remember { mutableStateOf(CUSTOM_COMMAND.getBoolean()) }

    var showOutputTemplateDialog by remember { mutableStateOf(false) }
    var pathCheck by remember { mutableStateOf<PathCheck>(PathCheck.Blank) }
    var pathCheckInFlight by remember { mutableStateOf(false) }
    val pathValidation = remember { LatestPathValidation() }
    var pathCheckJob by remember { mutableStateOf<Job?>(null) }
    var destinationProbe by remember { mutableStateOf<DestinationProbe?>(null) }
    var destinationProbeError by remember { mutableStateOf<String?>(null) }
    var destinationProbeInFlight by remember { mutableStateOf(false) }
    var showDestinationProbe by remember { mutableStateOf(false) }
    val probeValidation = remember { LatestPathValidation() }
    var destinationProbeJob by remember { mutableStateOf<Job?>(null) }

    fun validateCommandPath(path: String, commit: Boolean = false) {
        pathCheckJob?.cancel()
        val request = pathValidation.begin(path)
        pathCheck = PathCheck.Blank
        pathCheckInFlight = true
        pathCheckJob =
            scope.launch {
                val result = withContext(Dispatchers.IO) { checkDirectOutputPath(path) }
                if (
                    pathValidation.isCurrent(request) &&
                        showCustomCommandDirectoryDialog &&
                        customCommandDraft == request.path
                ) {
                    pathCheck = result
                    pathCheckInFlight = false
                    if (commit && result.canCommit) {
                        customCommandDirectory = if (path.isBlank()) "" else path
                        COMMAND_DIRECTORY.updateString(customCommandDirectory)
                        showCustomCommandDirectoryDialog = false
                        pathValidation.invalidate()
                    }
                }
            }
    }

    fun dismissCommandPath() {
        showCustomCommandDirectoryDialog = false
        pathValidation.invalidate()
        pathCheckJob?.cancel()
        pathCheckInFlight = false
    }

    fun clearDestinationProbe() {
        probeValidation.invalidate()
        destinationProbeJob?.cancel()
        destinationProbe = null
        destinationProbeError = null
        destinationProbeInFlight = false
        showDestinationProbe = false
    }

    fun refreshStorageAccess() {
        shizukuStatus = ShizukuFileAccess.currentStatus()
        hasAllFilesAccess = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
        clearDestinationProbe()
        if (showCustomCommandDirectoryDialog) validateCommandPath(customCommandDraft)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        // Refresh both granted and denied/revoked outcomes. Binder callbacks are dispatched to
        // the composition scope so state mutation and request tickets stay on the main thread.
        val permissionListener =
            Shizuku.OnRequestPermissionResultListener { _, _ ->
                scope.launch { refreshStorageAccess() }
            }
        val binderReceivedListener =
            Shizuku.OnBinderReceivedListener { scope.launch { refreshStorageAccess() } }
        val binderDeadListener =
            Shizuku.OnBinderDeadListener { scope.launch { refreshStorageAccess() } }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshStorageAccess()
        }
        ShizukuFileAccess.addPermissionResultListener(permissionListener)
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderReceivedListener) }
        runCatching { Shizuku.addBinderDeadListener(binderDeadListener) }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        refreshStorageAccess()
        onDispose {
            ShizukuFileAccess.removePermissionResultListener(permissionListener)
            runCatching { Shizuku.removeBinderReceivedListener(binderReceivedListener) }
            runCatching { Shizuku.removeBinderDeadListener(binderDeadListener) }
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            pathValidation.invalidate()
            pathCheckJob?.cancel()
            probeValidation.invalidate()
            destinationProbeJob?.cancel()
        }
    }

    val storagePermission =
        rememberPermissionState(
            permission = Manifest.permission.WRITE_EXTERNAL_STORAGE,
            onPermissionResult = { refreshStorageAccess() },
        )
    val showDirectoryAlert =
        Build.VERSION.SDK_INT >= 30 &&
            !hasAllFilesAccess &&
            (!audioDirectoryText.isValidDirectory() ||
                !videoDirectoryText.isValidDirectory() ||
                !customCommandDirectory.isValidDirectory())

    val launcher =
        rememberLauncherForActivityResult(
            object : ActivityResultContracts.OpenDocumentTree() {
                override fun createIntent(context: Context, input: Uri?): Intent {
                    return (super.createIntent(context, input)).apply {
                        flags =
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    }
                }
            }
        ) { uri ->
            if (uri != null) {
                when (editingDirectory) {
                    Directory.SDCARD -> {
                        runCatching { App.updateDownloadDir(uri, Directory.SDCARD) }
                            .onSuccess {
                                // The SD branch used to be excluded by its enclosing condition.
                                sdcardUri = uri.toString()
                                sdcardDownload = true
                                SDCARD_DOWNLOAD.updateBoolean(true)
                                clearDestinationProbe()
                            }
                            .onFailure {
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        context.getString(R.string.storage_tree_permission_failed)
                                    )
                                }
                            }
                    }
                    Directory.CUSTOM_COMMAND -> {
                        // A document provider URI is not necessarily an app-readable file path.
                        // Only the shared provider/volume/containment-checked resolver may map it.
                        val request = pathValidation.begin(customCommandDraft)
                        pathCheckJob?.cancel()
                        pathCheckInFlight = true
                        pathCheckJob =
                            scope.launch {
                                val path =
                                    withContext(Dispatchers.IO) {
                                        ShizukuFileAccess.resolveTreeUriRealPath(uri)
                                    }
                                if (
                                    pathValidation.isCurrent(request) &&
                                        showCustomCommandDirectoryDialog
                                ) {
                                    // Hand off this completed resolver job before starting
                                    // validation,
                                    // so cancelling the previous job cannot cancel the feedback
                                    // snackbar.
                                    pathCheckJob = null
                                    if (path == null) {
                                        validateCommandPath(customCommandDraft)
                                        snackbarHostState.showSnackbar(
                                            context.getString(
                                                R.string.storage_provider_no_direct_path
                                            )
                                        )
                                    } else {
                                        customCommandDraft = path
                                        validateCommandPath(path)
                                    }
                                }
                            }
                    }
                    Directory.AUDIO -> {
                        App.updateDownloadDir(uri, Directory.AUDIO)
                        audioDirectoryText = App.audioDownloadDir
                    }
                    Directory.VIDEO -> {
                        App.updateDownloadDir(uri, Directory.VIDEO)
                        videoDirectoryText = App.videoDownloadDir
                    }
                }
            }
        }

    fun openDirectoryChooser(directory: Directory = Directory.VIDEO) {
        editingDirectory = directory
        if (Build.VERSION.SDK_INT > 29 || storagePermission.status == PermissionStatus.Granted)
            launcher.launch(null)
        else storagePermission.launchPermissionRequest()
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
        snackbarHost = {
            SnackbarHost(modifier = Modifier.systemBarsPadding(), hostState = snackbarHostState)
        },
        topBar = {
            LargeTopAppBar(
                title = {
                    Text(
                        modifier = Modifier,
                        text = stringResource(id = R.string.download_directory),
                    )
                },
                navigationIcon = { BackButton { onNavigateBack() } },
                scrollBehavior = scrollBehavior,
            )
        },
    ) {
        LazyColumn(modifier = Modifier, contentPadding = it) {
            if (isCustomCommandEnabled)
                item {
                    PreferenceInfo(text = stringResource(id = R.string.custom_command_enabled_hint))
                }

            if (showDirectoryAlert)
                item {
                    PreferencesHintCard(
                        title = stringResource(R.string.permission_issue),
                        description = stringResource(R.string.permission_issue_desc),
                        icon = Icons.Filled.SdCardAlert,
                    ) {
                        if (
                            Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()
                        ) {
                            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                data = Uri.parse("package:" + context.packageName)
                                if (resolveActivity(context.packageManager) != null)
                                    context.startActivity(this)
                            }
                        }
                    }
                }
            item { PreferenceSubtitle(text = stringResource(R.string.general_settings)) }
            if (!isCustomCommandEnabled) {
                item {
                    PreferenceItem(
                        title = stringResource(id = R.string.video_directory),
                        description = videoDirectoryText,
                        enabled = !isPrivateDirectoryEnabled && !sdcardDownload,
                        icon = Icons.Outlined.VideoLibrary,
                    ) {
                        openDirectoryChooser(directory = Directory.VIDEO)
                    }
                }
                item {
                    PreferenceItem(
                        title = stringResource(id = R.string.audio_directory),
                        description = audioDirectoryText,
                        enabled = !isPrivateDirectoryEnabled && !sdcardDownload,
                        icon = Icons.Outlined.LibraryMusic,
                    ) {
                        openDirectoryChooser(directory = Directory.AUDIO)
                    }
                }
            }
            item {
                PreferenceItem(
                    title = stringResource(id = R.string.custom_command_directory),
                    description =
                        customCommandDirectory.ifEmpty {
                            stringResource(id = R.string.set_directory_desc)
                        },
                    icon = Icons.Outlined.Folder,
                ) {
                    customCommandDraft = COMMAND_DIRECTORY.getString()
                    showCustomCommandDirectoryDialog = true
                    validateCommandPath(customCommandDraft)
                }
            }
            item {
                PreferenceSwitchWithDivider(
                    title = stringResource(id = R.string.sdcard_directory),
                    description =
                        sdcardUri.ifEmpty { stringResource(id = R.string.set_directory_desc) },
                    isChecked = sdcardDownload,
                    enabled = !isCustomCommandEnabled,
                    isSwitchEnabled = !isCustomCommandEnabled,
                    onChecked = {
                        if (sdcardUri.isNotEmpty()) {
                            sdcardDownload = !sdcardDownload
                            PreferenceUtil.updateValue(SDCARD_DOWNLOAD, sdcardDownload)
                        } else {
                            openDirectoryChooser(Directory.SDCARD)
                        }
                    },
                    icon = Icons.Outlined.SdCard,
                    onClick = { openDirectoryChooser(Directory.SDCARD) },
                )
            }
            if (sdcardUri.isNotEmpty()) {
                item {
                    PreferenceItem(
                        title = stringResource(R.string.storage_destination_test),
                        description = stringResource(R.string.storage_destination_test_desc),
                        icon = Icons.Outlined.Terminal,
                        enabled = !destinationProbeInFlight,
                    ) {
                        val selectedUri = sdcardUri
                        val request = probeValidation.begin(selectedUri)
                        destinationProbeJob?.cancel()
                        destinationProbe = null
                        destinationProbeError = null
                        destinationProbeInFlight = true
                        showDestinationProbe = true
                        destinationProbeJob =
                            scope.launch {
                                val result = FileUtil.probeSdcardDestination(Uri.parse(selectedUri))
                                if (
                                    probeValidation.isCurrent(request) && sdcardUri == selectedUri
                                ) {
                                    destinationProbeInFlight = false
                                    destinationProbe = result.getOrNull()
                                    destinationProbeError =
                                        result.exceptionOrNull()?.localizedMessage
                                            ?: if (result.isFailure)
                                                context.getString(R.string.storage_probe_unknown)
                                            else null
                                    shizukuStatus = ShizukuFileAccess.currentStatus()
                                }
                            }
                    }
                }
            }
            item {
                PreferenceItem(
                    title = stringResource(id = R.string.subdirectory),
                    description = stringResource(id = R.string.subdirectory_desc),
                    icon = Icons.Outlined.SnippetFolder,
                    enabled = !isCustomCommandEnabled && !sdcardDownload,
                ) {
                    showSubdirectoryDialog = true
                }
            }
            if (sdcardDownload) {
                item { PreferenceSubtitle(text = stringResource(R.string.shizuku)) }
                item {
                    PreferenceSwitch(
                        title = stringResource(R.string.shizuku_move),
                        description = stringResource(R.string.shizuku_move_desc),
                        icon = Icons.Outlined.Terminal,
                        isChecked = shizukuMoveEnabled,
                        onClick = {
                            shizukuMoveEnabled = !shizukuMoveEnabled
                            PreferenceUtil.updateValue(SHIZUKU_MOVE_ENABLED, shizukuMoveEnabled)
                            clearDestinationProbe()
                            shizukuStatus = ShizukuFileAccess.currentStatus()
                        },
                    )
                }
                item {
                    PreferenceItem(
                        title = stringResource(R.string.shizuku_status_title),
                        description =
                            stringResource(
                                when (shizukuStatus) {
                                    ShizukuStatus.READY -> R.string.shizuku_status_ready
                                    ShizukuStatus.NO_PERMISSION ->
                                        R.string.shizuku_status_no_permission
                                    ShizukuStatus.NOT_RUNNING -> R.string.shizuku_status_not_running
                                    ShizukuStatus.NOT_INSTALLED ->
                                        R.string.shizuku_status_not_installed
                                }
                            ),
                        icon = Icons.Outlined.Key,
                    ) {
                        val currentStatus = ShizukuFileAccess.currentStatus()
                        shizukuStatus = currentStatus
                        when (currentStatus) {
                            ShizukuStatus.NO_PERMISSION -> ShizukuFileAccess.requestPermission()
                            ShizukuStatus.NOT_INSTALLED,
                            ShizukuStatus.NOT_RUNNING -> {
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        context.getString(R.string.shizuku_hint_start_shizuku)
                                    )
                                }
                            }
                            ShizukuStatus.READY -> Unit
                        }
                    }
                }
            }
            item { PreferenceSubtitle(text = stringResource(R.string.privacy)) }
            item {
                PreferenceSwitch(
                    title = stringResource(id = R.string.private_directory),
                    description = stringResource(R.string.private_directory_desc),
                    icon = Icons.Outlined.TabUnselected,
                    enabled = !showDirectoryAlert && !sdcardDownload && !isCustomCommandEnabled,
                    isChecked = isPrivateDirectoryEnabled,
                    onClick = {
                        isPrivateDirectoryEnabled = !isPrivateDirectoryEnabled
                        PreferenceUtil.updateValue(PRIVATE_DIRECTORY, isPrivateDirectoryEnabled)
                    },
                )
            }
            item { PreferenceSubtitle(text = stringResource(R.string.advanced_settings)) }
            item {
                PreferenceItem(
                    title = stringResource(R.string.output_template),
                    description = stringResource(id = R.string.output_template_desc),
                    icon = Icons.Outlined.FolderSpecial,
                    enabled = !isCustomCommandEnabled && !sdcardDownload,
                    onClick = { showOutputTemplateDialog = true },
                )
            }
            item {
                var restrictFilenames by RESTRICT_FILENAMES.booleanState
                PreferenceSwitch(
                    title = stringResource(id = R.string.restrict_filenames),
                    icon = Icons.Outlined.Spellcheck,
                    description = stringResource(id = R.string.restrict_filenames_desc),
                    isChecked = restrictFilenames,
                ) {
                    restrictFilenames = !restrictFilenames
                    RESTRICT_FILENAMES.updateBoolean(restrictFilenames)
                }
            }
            item {
                PreferenceItem(
                    title = stringResource(R.string.clear_temp_files),
                    description = stringResource(R.string.clear_temp_files_desc),
                    icon = Icons.Outlined.FolderDelete,
                    onClick = { showClearTempDialog = true },
                )
            }
        }
    }

    if (showDestinationProbe) {
        AlertDialog(
            onDismissRequest = { clearDestinationProbe() },
            title = { Text(stringResource(R.string.storage_destination_test)) },
            icon = { Icon(Icons.Outlined.Terminal, contentDescription = null) },
            confirmButton = { DismissButton { clearDestinationProbe() } },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.storage_probe_scope))
                    if (destinationProbeInFlight) {
                        Text(
                            stringResource(R.string.storage_probe_running),
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    destinationProbeError?.let { error ->
                        Text(
                            stringResource(R.string.storage_probe_failed, error),
                            modifier = Modifier.padding(top = 12.dp),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    destinationProbe?.let { probe ->
                        val unknown = stringResource(R.string.storage_probe_unknown)
                        fun accessLabel(access: Boolean?): String =
                            context.getString(
                                when (access) {
                                    true -> R.string.storage_probe_access_ok
                                    false -> R.string.storage_probe_access_denied
                                    null -> R.string.storage_probe_unknown
                                }
                            )
                        Text(
                            stringResource(
                                R.string.storage_probe_report,
                                probe.providerAuthority ?: unknown,
                                probe.backend,
                                probe.path
                                    ?: context.getString(R.string.storage_probe_provider_only),
                                accessLabel(probe.appAccess),
                                probe.remoteUid?.toString() ?: unknown,
                                accessLabel(probe.shizukuAccess),
                                context.getString(
                                    if (probe.cleanupComplete) R.string.storage_probe_cleanup_ok
                                    else R.string.storage_probe_cleanup_failed
                                ),
                            ),
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        Text(probe.detail, modifier = Modifier.padding(top = 12.dp))
                    }
                }
            },
        )
    }
    if (showClearTempDialog) {
        AlertDialog(
            onDismissRequest = { showClearTempDialog = false },
            icon = { Icon(Icons.Outlined.FolderDelete, null) },
            title = { Text(stringResource(id = R.string.clear_temp_files)) },
            dismissButton = { DismissButton { showClearTempDialog = false } },
            text = {
                Text(
                    stringResource(
                        R.string.clear_temp_files_info,
                        getExternalTempDir().absolutePath,
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                )
            },
            confirmButton = {
                ConfirmButton {
                    showClearTempDialog = false
                    scope.launch(Dispatchers.IO) {
                        FileUtil.clearTempFiles(context.getConfigDirectory())
                        val count =
                            FileUtil.run {
                                clearTempFiles(getExternalTempDir()) +
                                    clearTempFiles(context.getSdcardTempDir(null)) +
                                    clearTempFiles(context.getInternalTempDir())
                            }

                        withContext(Dispatchers.Main) {
                            snackbarHostState.showSnackbar(
                                context.getString(R.string.clear_temp_files_count).format(count)
                            )
                        }
                    }
                }
            },
        )
    }
    val outputTemplate by
        remember(showOutputTemplateDialog) { mutableStateOf(OUTPUT_TEMPLATE.getString()) }
    val customTemplate by
        remember(showOutputTemplateDialog) { mutableStateOf(CUSTOM_OUTPUT_TEMPLATE.getString()) }
    if (showOutputTemplateDialog) {
        OutputTemplateDialog(
            selectedTemplate = outputTemplate,
            customTemplate = customTemplate,
            onDismissRequest = { showOutputTemplateDialog = false },
            onConfirm = { selected, custom ->
                OUTPUT_TEMPLATE.updateString(selected)
                CUSTOM_OUTPUT_TEMPLATE.updateString(custom)
                showOutputTemplateDialog = false
            },
        )
    }
    if (showCustomCommandDirectoryDialog) {
        AlertDialog(
            onDismissRequest = { dismissCommandPath() },
            icon = { Icon(imageVector = Icons.Outlined.Folder, contentDescription = null) },
            title = {
                Text(
                    text = stringResource(id = R.string.custom_command_directory),
                    textAlign = TextAlign.Center,
                )
            },
            confirmButton = {
                ConfirmButton(enabled = !pathCheckInFlight && pathCheck.canCommit) {
                    // Permissions and the directory may have changed since the displayed result.
                    // Re-check the exact current draft; only this latest request may persist it.
                    validateCommandPath(customCommandDraft, commit = true)
                }
            },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        text = stringResource(R.string.custom_command_directory_desc),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    OutlinedTextField(
                        modifier = Modifier.padding(vertical = 8.dp),
                        value = customCommandDraft,
                        onValueChange = { newPath ->
                            customCommandDraft = newPath
                            validateCommandPath(newPath)
                        },
                        isError = !pathCheckInFlight && !pathCheck.canCommit,
                        leadingIcon = { Text(text = "-P", fontFamily = FontFamily.Monospace) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    )
                    val (statusText, isError) =
                        when (pathCheck) {
                            PathCheck.Blank -> stringResource(R.string.path_entry_desc) to false

                            PathCheck.Ok ->
                                stringResource(R.string.storage_direct_path_valid) to false
                            PathCheck.BlockedRestricted ->
                                stringResource(R.string.storage_direct_path_restricted) to true
                            PathCheck.InvalidPath ->
                                stringResource(R.string.storage_direct_path_invalid) to true
                            PathCheck.NotWritable ->
                                stringResource(R.string.path_entry_invalid) to true
                        }
                    if (pathCheckInFlight) {
                        Text(
                            stringResource(R.string.storage_path_checking),
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        )
                    } else {
                        Text(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                            text = statusText,
                            style = MaterialTheme.typography.bodyMedium,
                            color =
                                if (isError) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        text = stringResource(R.string.storage_direct_path_app_uid),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                        OutlinedButtonChip(
                            modifier = Modifier.padding(end = 8.dp),
                            label = stringResource(id = R.string.folder_picker),
                            icon = Icons.Outlined.FolderOpen,
                        ) {
                            openDirectoryChooser(Directory.CUSTOM_COMMAND)
                        }
                        OutlinedButtonChip(
                            label = stringResource(R.string.yt_dlp_docs),
                            icon = Icons.AutoMirrored.Outlined.OpenInNew,
                        ) {
                            uriHandler.openUri(ytdlpFilesystemReference)
                        }
                    }
                }
            },
            dismissButton = { DismissButton { dismissCommandPath() } },
        )
    }
    if (showSubdirectoryDialog) {
        DirectoryPreferenceDialog(
            onDismissRequest = { showSubdirectoryDialog = false },
            isWebsiteSelected = SUBDIRECTORY_EXTRACTOR.getBoolean(),
            isPlaylistTitleSelected = SUBDIRECTORY_PLAYLIST_TITLE.getBoolean(),
            onConfirm = { isWebsiteSelected, isPlaylistTitleSelected ->
                SUBDIRECTORY_EXTRACTOR.updateBoolean(isWebsiteSelected)
                SUBDIRECTORY_PLAYLIST_TITLE.updateBoolean(isPlaylistTitleSelected)
            },
        )
    }
}

@Composable
@Preview
fun OutputTemplateDialog(
    selectedTemplate: String = DownloadUtil.OUTPUT_TEMPLATE_DEFAULT,
    customTemplate: String = DownloadUtil.OUTPUT_TEMPLATE_ID,
    onDismissRequest: () -> Unit = {},
    onConfirm: (String, String) -> Unit = { s, s1 -> },
) {
    var editingTemplate by remember { mutableStateOf(customTemplate) }

    var selectedItem by remember {
        mutableIntStateOf(
            when (selectedTemplate) {
                DownloadUtil.OUTPUT_TEMPLATE_DEFAULT -> 1
                DownloadUtil.OUTPUT_TEMPLATE_ID -> 2
                else -> 3
            }
        )
    }

    var error by remember { mutableIntStateOf(0) }

    SealDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            ConfirmButton(enabled = error == 0) {
                onConfirm(
                    when (selectedItem) {
                        1 -> DownloadUtil.OUTPUT_TEMPLATE_DEFAULT
                        2 -> DownloadUtil.OUTPUT_TEMPLATE_ID
                        else -> editingTemplate
                    },
                    editingTemplate,
                )
            }
        },
        dismissButton = { DismissButton { onDismissRequest() } },
        title = { Text(text = stringResource(id = R.string.output_template)) },
        icon = { Icon(imageVector = Icons.Outlined.FolderSpecial, contentDescription = null) },
        text = {
            Column {
                Text(
                    text = stringResource(id = R.string.output_template_desc),
                    modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 12.dp),
                    style = MaterialTheme.typography.bodyLarge,
                )

                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    CompositionLocalProvider(
                        LocalTextStyle provides
                            LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace)
                    ) {
                        DialogSingleChoiceItem(
                            text = DownloadUtil.OUTPUT_TEMPLATE_DEFAULT,
                            selected = selectedItem == 1,
                        ) {
                            selectedItem = 1
                        }
                        DialogSingleChoiceItem(
                            text = DownloadUtil.OUTPUT_TEMPLATE_ID,
                            selected = selectedItem == 2,
                        ) {
                            selectedItem = 2
                        }
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 12.dp)
                                    .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Start,
                        ) {
                            RadioButton(
                                modifier = Modifier.clearAndSetSemantics {},
                                selected = selectedItem == 3,
                                onClick = { selectedItem = 3 },
                            )
                            OutlinedTextField(
                                value = editingTemplate,
                                onValueChange = {
                                    error =
                                        if (!it.contains(DownloadUtil.BASENAME)) {
                                            1
                                        } else if (!it.endsWith(DownloadUtil.EXTENSION)) {
                                            2
                                        } else {
                                            0
                                        }
                                    editingTemplate = it
                                },
                                isError = error != 0,
                                supportingText = {
                                    Text(
                                        "Required: ${DownloadUtil.BASENAME}, ${DownloadUtil.EXTENSION}",
                                        fontFamily = FontFamily.Monospace,
                                    )
                                },
                                label = { Text(text = stringResource(id = R.string.custom)) },
                            )
                        }
                    }
                }

                LinkButton(
                    link = ytdlpOutputTemplateReference,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        },
    )
}
