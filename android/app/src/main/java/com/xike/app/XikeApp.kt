package com.xike.app

import android.net.Uri
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.xike.app.data.BackupRestoreMode
import com.xike.app.data.BackupSummary
import com.xike.app.data.JournalEntry
import com.xike.app.data.Mood
import com.xike.app.data.model.JournalDraft
import com.xike.app.feature.archive.JournalArchiveScreen
import com.xike.app.feature.insights.JournalInsightsScreen
import com.xike.app.feature.lock.AppLockTimeout
import com.xike.app.feature.moment.MomentScreen
import com.xike.app.feature.settings.ProfileSettingsScreen
import com.xike.app.outdoor.OutdoorCityCandidate
import com.xike.app.ui.components.AppScreen
import com.xike.app.ui.components.XikeNavigationBar
import com.xike.app.ui.components.XikeNotice
import com.xike.app.ui.theme.AppStyle
import com.xike.app.ui.theme.AppTheme
import com.xike.app.ui.theme.MoodIconStyle
import java.io.File
import java.io.InputStream

@Composable
internal fun XikeApp(
    // Journal pages and media readers.
    readRepository: JournalReadRepository,
    libraryState: JournalLibraryState,
    entriesLoading: Boolean,
    openImage: (String) -> InputStream?,
    openAudio: (String) -> InputStream?,
    // Moment draft state and actions.
    draft: JournalDraft,
    hasResumedDraft: Boolean,
    isDraftSaving: Boolean,
    onDraftMoodChange: (Mood?) -> Unit,
    onDraftFeelingsChange: (List<String>) -> Unit = {},
    onDraftNoteChange: (String) -> Unit,
    onDraftTagToggle: (String) -> Unit,
    onDraftRecordedAtChange: (Long?) -> Unit,
    onDraftDiscard: () -> Unit,
    onSave: suspend (JournalEntry, List<Uri>) -> Result<Unit>,
    // Outdoor and system media results.
    isDraftOutdoorLoading: Boolean,
    draftOutdoorWeatherError: String? = null,
    onAttachCurrentOutdoor: suspend () -> Result<Unit>,
    onSearchOutdoorCities: suspend (String) -> Result<List<OutdoorCityCandidate>> = {
        Result.failure(IllegalStateException(localizedText("城市天气暂时不可用。")))
    },
    onAttachOutdoorCityCandidate: suspend (OutdoorCityCandidate) -> Result<Unit> = {
        Result.failure(IllegalStateException(localizedText("城市天气暂时不可用。")))
    },
    onAttachOutdoorForCity: suspend (String) -> Result<Unit>,
    onAttachManualOutdoorPlace: suspend (String) -> Result<Unit>,
    onRetryOutdoorWeather: suspend () -> Result<Unit>,
    onCancelOutdoorRequest: () -> Unit = {},
    onClearDraftOutdoor: () -> Unit,
    onDraftImagesAdded: (List<Uri>) -> Boolean,
    onDraftImageResultPending: (String, Boolean) -> Unit,
    isDraftImageResultPending: Boolean,
    draftImageResultsReady: Boolean,
    onDraftImageRemoved: (String) -> Unit,
    pendingDraftAudio: PendingDraftAudio?,
    isDraftAudioSaving: Boolean,
    draftAudioSaveError: String?,
    onDraftAudioRecorded: (File, Long) -> Unit,
    onDraftAudioRetry: () -> Unit,
    onDraftAudioDiscard: () -> Unit,
    onDraftAudioRemoved: () -> Unit,
    // Archive operations.
    onUpdate: suspend (JournalEntry, List<String>, List<Uri>) -> Result<JournalEntry>,
    onSetFavorite: (suspend (String, Boolean) -> Result<JournalEntry>)? = null,
    onDelete: suspend (JournalEntry) -> Result<Unit>,
    pendingUndoDeleteEntryId: String? = null,
    onUndoDelete: suspend (String) -> Result<Unit>,
    onFinalizeDelete: suspend (String) -> Result<Unit>,
    onSearch: suspend (JournalSearchQuery, Int, Int) -> Result<JournalSearchPage>,
    // Appearance, security and reminders.
    selectedTheme: AppTheme,
    selectedStyle: AppStyle,
    selectedMoodIconStyle: MoodIconStyle = MoodIconStyle.CLASSIC,
    appLockEnabled: Boolean,
    appLockTimeout: AppLockTimeout,
    authenticationAvailable: Boolean,
    reminderSettings: ReminderSettings,
    dailyPromptSettings: DailyPromptSettings,
    notificationPermissionGranted: Boolean,
    onThemeChange: (AppTheme) -> Unit,
    onStyleChange: (AppStyle) -> Unit,
    onMoodIconStyleChange: (MoodIconStyle) -> Unit = {},
    onAppLockChange: (Boolean) -> Unit,
    onAppLockTimeoutChange: (AppLockTimeout) -> Unit,
    onLockNow: () -> Unit,
    onReminderEnabledChange: (Boolean) -> Unit,
    onReminderSettingsChange: (ReminderSettings) -> Unit,
    onDailyPromptSettingsChange: (DailyPromptSettings) -> Unit,
    // Backup operations.
    isBackupExporting: Boolean,
    backupRestoreState: BackupRestoreState,
    onExportBackup: (Uri, String?) -> Unit,
    onBackupRequiresPassword: suspend (Uri) -> Result<Boolean>,
    onPreviewBackup:
        suspend (Uri, String?, suspend (BackupSummary) -> BackupRestoreMode?) -> Result<Unit>,
    canUndoRestore: Boolean,
    onUndoRestore: suspend () -> Result<Int>,
    // Navigation requests.
    quickRecordRequest: Int,
    onReadError: (String) -> Unit = {},
) {
    val context = LocalContext.current
    var screen by rememberSaveable { mutableStateOf(AppScreen.HOME) }
    var isVoiceCaptureActive by remember { mutableStateOf(false) }
    var hideBottomBar by remember { mutableStateOf(false) }
    val screenStateHolder = rememberSaveableStateHolder()

    LaunchedEffect(quickRecordRequest) {
        if (quickRecordRequest > 0) screen = AppScreen.HOME
    }

    XikeBackupFlow(
        localEntryCount = libraryState.totalCount,
        isBackupExporting = isBackupExporting,
        restoreState = backupRestoreState,
        canUndoRestore = canUndoRestore,
        onExportBackup = onExportBackup,
        onBackupRequiresPassword = onBackupRequiresPassword,
        onPreviewBackup = onPreviewBackup,
        onUndoRestore = onUndoRestore,
    ) { onExport, onImport, onUndoRestore, snackbarHostState ->
        LaunchedEffect(pendingUndoDeleteEntryId) {
            val entryId = pendingUndoDeleteEntryId ?: return@LaunchedEffect
            val snackbarResult =
                snackbarHostState.showSnackbar(
                    message = localizedText("记录已删除"),
                    actionLabel = localizedText("撤销"),
                    withDismissAction = true,
                    duration = SnackbarDuration.Long,
                )
            when (snackbarResult) {
                SnackbarResult.ActionPerformed -> {
                    onUndoDelete(entryId)
                        .onSuccess {
                            XikeNotice.makeText(
                                    context,
                                    localizedText("记录已恢复"),
                                    XikeNotice.LENGTH_SHORT,
                                )
                                .show()
                        }
                        .onFailure { error ->
                            XikeNotice.makeText(
                                    context,
                                    error.message ?: localizedText("撤销删除失败"),
                                    XikeNotice.LENGTH_LONG,
                                )
                                .show()
                        }
                }
                SnackbarResult.Dismissed -> {
                    onFinalizeDelete(entryId)
                }
            }
        }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!hideBottomBar) {
                    XikeNavigationBar(
                        selected = screen,
                        onSelected = { selected ->
                            if (isVoiceCaptureActive && selected != AppScreen.HOME) {
                                XikeNotice.makeText(
                                        context,
                                        localizedText("请先完成或取消录音"),
                                        XikeNotice.LENGTH_SHORT,
                                    )
                                    .show()
                            } else {
                                screen = selected
                            }
                        },
                    )
                }
            },
        ) { innerPadding ->
            screenStateHolder.SaveableStateProvider(screen.name) {
                when (screen) {
                    AppScreen.HOME ->
                        MomentScreen(
                            padding = innerPadding,
                            entries = emptyList(),
                            recordedTodayCount = libraryState.todayCount,
                            draft = draft,
                            dailyPromptSettings = dailyPromptSettings,
                            onDraftMoodChange = onDraftMoodChange,
                            onDraftFeelingsChange = onDraftFeelingsChange,
                            onDraftNoteChange = onDraftNoteChange,
                            onDraftTagToggle = onDraftTagToggle,
                            onDraftRecordedAtChange = onDraftRecordedAtChange,
                            onAttachCurrentOutdoor = onAttachCurrentOutdoor,
                            isDraftOutdoorLoading = isDraftOutdoorLoading,
                            draftOutdoorWeatherError = draftOutdoorWeatherError,
                            onSearchOutdoorCities = onSearchOutdoorCities,
                            onAttachOutdoorCityCandidate = onAttachOutdoorCityCandidate,
                            onAttachOutdoorForCity = onAttachOutdoorForCity,
                            onAttachManualOutdoorPlace = onAttachManualOutdoorPlace,
                            onRetryOutdoorWeather = onRetryOutdoorWeather,
                            onCancelOutdoorRequest = onCancelOutdoorRequest,
                            onClearDraftOutdoor = onClearDraftOutdoor,
                            onDraftImagesAdded = onDraftImagesAdded,
                            onDraftImageResultPending = onDraftImageResultPending,
                            isDraftImageResultPending = isDraftImageResultPending,
                            draftImageResultsReady = draftImageResultsReady,
                            onDraftImageRemoved = onDraftImageRemoved,
                            pendingDraftAudio = pendingDraftAudio,
                            isDraftAudioSaving = isDraftAudioSaving,
                            draftAudioSaveError = draftAudioSaveError,
                            onDraftAudioRecorded = onDraftAudioRecorded,
                            onDraftAudioRetry = onDraftAudioRetry,
                            onDraftAudioDiscard = onDraftAudioDiscard,
                            onDraftAudioRemoved = onDraftAudioRemoved,
                            openAudio = openAudio,
                            onVoiceCaptureStateChange = { isVoiceCaptureActive = it },
                            onDraftDiscard = onDraftDiscard,
                            hasResumedDraft = hasResumedDraft,
                            onSave = onSave,
                            isDraftSaving = isDraftSaving,
                            saveFeedbackHandledExternally = true,
                        )
                    AppScreen.INSIGHTS ->
                        JournalInsightsScreen(
                            innerPadding,
                            emptyList(),
                            openImage,
                            openAudio,
                            readRepository,
                            libraryState.revision,
                            onReadError,
                            onFullScreenOverlayChange = { hideBottomBar = it },
                        )
                    AppScreen.ARCHIVE ->
                        JournalArchiveScreen(
                            padding = innerPadding,
                            entries = emptyList(),
                            entriesLoading = entriesLoading,
                            readRepository = readRepository,
                            libraryState = libraryState,
                            onReadError = onReadError,
                            onSearch = onSearch,
                            onUpdate = onUpdate,
                            onSetFavorite = onSetFavorite,
                            onDelete = onDelete,
                            onUndoDelete = onUndoDelete,
                            onFinalizeDelete = onFinalizeDelete,
                            managedUndoDelete = true,
                            openImage = openImage,
                            openAudio = openAudio,
                        )
                    AppScreen.SETTINGS ->
                        ProfileSettingsScreen(
                            padding = innerPadding,
                            selectedTheme = selectedTheme,
                            selectedStyle = selectedStyle,
                            selectedMoodIconStyle = selectedMoodIconStyle,
                            appLockEnabled = appLockEnabled,
                            appLockTimeout = appLockTimeout,
                            authenticationAvailable = authenticationAvailable,
                            reminderSettings = reminderSettings,
                            dailyPromptSettings = dailyPromptSettings,
                            notificationPermissionGranted = notificationPermissionGranted,
                            onThemeChange = onThemeChange,
                            onStyleChange = onStyleChange,
                            onMoodIconStyleChange = onMoodIconStyleChange,
                            onAppLockChange = onAppLockChange,
                            onAppLockTimeoutChange = onAppLockTimeoutChange,
                            onLockNow = onLockNow,
                            onReminderEnabledChange = onReminderEnabledChange,
                            onReminderSettingsChange = onReminderSettingsChange,
                            onDailyPromptSettingsChange = onDailyPromptSettingsChange,
                            onExport = onExport,
                            onImport = onImport,
                            canUndoRestore = canUndoRestore,
                            onUndoRestore = onUndoRestore,
                        )
                }
            }
        }
    }
}
