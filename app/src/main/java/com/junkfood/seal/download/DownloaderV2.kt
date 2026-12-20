package com.junkfood.seal.download

import android.app.PendingIntent
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import com.junkfood.seal.App
import com.junkfood.seal.R
import com.junkfood.seal.download.Task.DownloadState
import com.junkfood.seal.download.Task.DownloadState.Canceled
import com.junkfood.seal.download.Task.DownloadState.Completed
import com.junkfood.seal.download.Task.DownloadState.Error
import com.junkfood.seal.download.Task.DownloadState.FetchingInfo
import com.junkfood.seal.download.Task.DownloadState.Idle
import com.junkfood.seal.download.Task.DownloadState.Paused
import com.junkfood.seal.download.Task.DownloadState.ReadyWithInfo
import com.junkfood.seal.download.Task.DownloadState.Running
import com.junkfood.seal.download.Task.DownloadState.WaitingForNetwork
import com.junkfood.seal.download.Task.PauseReason
import com.junkfood.seal.download.Task.RestartableAction.Download
import com.junkfood.seal.download.Task.RestartableAction.FetchInfo
import com.junkfood.seal.download.Task.RestartableAction.Transfer
import com.junkfood.seal.download.Task.TypeInfo
import com.junkfood.seal.util.AUTO_RESUME_ON_RECONNECT
import com.junkfood.seal.util.DownloadUtil
import com.junkfood.seal.util.FileUtil
import com.junkfood.seal.util.MAX_CONCURRENT_DOWNLOADS
import com.junkfood.seal.util.NotificationUtil
import com.junkfood.seal.util.PreferenceUtil
import com.junkfood.seal.util.PreferenceUtil.getBoolean
import com.junkfood.seal.util.PreferenceUtil.getInt
import com.junkfood.seal.util.VideoInfo
import com.junkfood.seal.util.storage.TransferProgress
import com.yausername.youtubedl_android.YoutubeDL
import kotlin.collections.set
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent

private const val TAG = "DownloaderV2"

interface DownloaderV2 {
    fun getTaskStateMap(): SnapshotStateMap<Task, Task.State>

    fun cancel(task: Task): Boolean

    fun cancel(taskId: String): Boolean {
        return getTaskStateMap().keys.find { it.id == taskId }?.let { cancel(it) } ?: false
    }

    fun pause(task: Task): Boolean

    fun pause(taskId: String): Boolean {
        return getTaskStateMap().keys.find { it.id == taskId }?.let { pause(it) } ?: false
    }

    fun resume(task: Task): Boolean

    fun resume(taskId: String): Boolean {
        return getTaskStateMap().keys.find { it.id == taskId }?.let { resume(it) } ?: false
    }

    fun restart(task: Task)

    /** Enqueue a [Task] with an empty [Task.State] */
    fun enqueue(task: Task)

    fun enqueue(task: Task, state: Task.State)

    fun enqueue(taskWithState: TaskFactory.TaskWithState) {
        val (task, state) = taskWithState
        enqueue(task, state)
    }

    fun remove(task: Task): Boolean

    /** Apply to the whole queue, not just the currently visible filter. */
    fun applyQueueAction(action: QueueAction): Int {
        val tasks = getTaskStateMap().toMap().filterValues { action.matches(it.downloadState) }.keys
        return tasks.count { task ->
            val state = getTaskStateMap()[task]?.downloadState
            if (state == null || !action.matches(state)) false
            else
                when (action) {
                    QueueAction.ResumeAll -> resume(task)
                    QueueAction.RetryFailed -> {
                        restart(task)
                        true
                    }
                    QueueAction.ClearCompleted -> remove(task)
                }
        }
    }

    fun cleanup() {}
}

internal object FakeDownloaderV2 : DownloaderV2 {
    override fun getTaskStateMap(): SnapshotStateMap<Task, Task.State> {
        return mutableStateMapOf()
    }

    override fun cancel(task: Task): Boolean {
        return false
    }

    override fun pause(task: Task): Boolean {
        return false
    }

    override fun resume(task: Task): Boolean {
        return false
    }

    override fun restart(task: Task) {}

    override fun enqueue(task: Task) {}

    override fun enqueue(task: Task, state: Task.State) {}

    override fun remove(task: Task): Boolean {
        return true
    }
}

/**
 * TODO:
 *     - Notification
 *     - Custom commands
 *     - States for ViewModels
 */
@OptIn(FlowPreview::class)
class DownloaderV2Impl(private val appContext: Context) : DownloaderV2, KoinComponent {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val taskStateMap = mutableStateMapOf<Task, Task.State>()
    private val stateLock = Any()
    private val resumedProgressMap = java.util.concurrent.ConcurrentHashMap<String, Float>()
    private val resumedActionMap =
        java.util.concurrent.ConcurrentHashMap<String, Task.RestartableAction>()
    // Tracks how many auto-retries have been attempted for each task (keyed by task ID).
    // Cleared on success or after MAX_AUTO_RETRIES exhausted.
    private val retryCountMap = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var networkPauseJob: Job? = null
    @Volatile private var networkDegradedAtMs: Long = 0L

    // Held while a task is running or in a short network grace-period wait. Full/user pauses
    // release it. Without this, Doze mode can
    // suspend the CPU mid-download even while the foreground service notification is showing —
    // the yt-dlp process gets frozen (not killed) and the download stalls or eventually errors
    // out. Reopening the app wakes the CPU again, which is why "resume" appears to fix it: the
    // real fix is holding the CPU awake for the download's duration in the first place.
    private val wakeLock: PowerManager.WakeLock by lazy {
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Cat::DownloadWakeLock").apply {
            setReferenceCounted(false)
        }
    }

    private fun acquireDownloadWakeLock() {
        runCatching {
            if (!wakeLock.isHeld) {
                // Safety timeout (2h) in case a task gets stuck in Running without transitioning
                // out — prevents an indefinitely-held wake lock from draining the battery.
                wakeLock.acquire(2 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseDownloadWakeLock() {
        runCatching { if (wakeLock.isHeld) wakeLock.release() }
    }

    companion object {
        private const val MAX_AUTO_RETRIES = 3
        private const val RETRY_DELAY_MS = 5_000L
        private val NETWORK_ERROR_KEYWORDS =
            listOf(
                "Unable to connect",
                "Connection reset",
                "timed out",
                "connect timed out",
                "HTTP Error 5",
                "Network is unreachable",
                "nodename nor servname",
                "Failed to establish",
                "RemoteDisconnected",
                "SSLError",
            )

        // yt-dlp emits a progress line on essentially every stdout flush, which on a fast
        // connection can fire many times per second, with no throttling from this app or the
        // underlying youtubedl-android callback. Writing Compose state (which the Home screen's
        // active-download list observes) and posting a notification (a Binder IPC into
        // system_server) on every single tick can flood the main thread with recomposition/
        // layout/draw work and IPC churn. On some heavily-customized OEM ROMs this is enough to
        // starve touch-input dispatch, making the navigation drawer appear unclickable for as
        // long as a download keeps ticking (see: menu items unresponsive while downloading).
        // Capping both to a bounded cadence keeps the UI/notification smooth while freeing up
        // the main thread to service input in between updates.
        private const val PROGRESS_UI_UPDATE_THROTTLE_MS = 200L
        private const val PROGRESS_NOTIFICATION_THROTTLE_MS = 750L
    }

    private val snapshotFlow = snapshotFlow { taskStateMap.toMap() }

    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = handleNetworkChange()

            override fun onLost(network: Network) = handleNetworkChange()

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                handleNetworkChange()
            }
        }

    private fun handleNetworkChange() {
        if (PreferenceUtil.isNetworkAvailableForDownload()) {
            clearNetworkDegraded()
            resumeNetworkPausedTasks()
            doYourWork()
        } else {
            markNetworkDegraded()
        }
    }

    init {
        // Re-trigger doYourWork() when suitable network becomes available
        // (e.g. WiFi reconnects after the restriction blocked queued tasks).
        App.connectivityManager.registerDefaultNetworkCallback(networkCallback)

        scope.launch(Dispatchers.Default) {
            // Only trigger doYourWork() when a state TYPE changes (not on every progress tick).
            // Progress updates change Running.progress/progressText every ~200ms — filtering those
            // out prevents hundreds of redundant doYourWork() calls per second.
            snapshotFlow
                .map { map -> map.mapValues { (_, state) -> state.downloadState::class } }
                .distinctUntilChanged()
                .onEach { doYourWork() }
                .map {
                    synchronized(stateLock) {
                        taskStateMap.values.count { it.downloadState.keepsServiceAlive() }
                    }
                }
                .distinctUntilChanged()
                .collect { activeCount ->
                    if (activeCount > 0) {
                        App.startService()
                        acquireDownloadWakeLock()
                    } else {
                        App.stopService()
                        releaseDownloadWakeLock()
                    }
                }
        }

        scope.launch(Dispatchers.IO) {
            // don't write before we read
            enqueueFromBackup()

            // Only write backup when a structurally important state changes.
            // Strip volatile Running.progress/progressText before comparing so that the constant
            // stream of progress callbacks (~5/sec) does NOT trigger a full MMKV serialization.
            snapshotFlow
                .map { map ->
                    map.filter { (_, state) -> state.downloadState !is Completed }
                        .mapValues { (_, state) ->
                            state.copy(
                                downloadState =
                                    when (val ds = state.downloadState) {
                                        is Running ->
                                            ds.copy(
                                                progress = -1f,
                                                progressText = "",
                                                transferProgress =
                                                    ds.transferProgress?.copy(
                                                        completedFiles = 0,
                                                        bytesCopied = 0L,
                                                        currentFile = null,
                                                    ),
                                            )
                                        else -> ds
                                    }
                            )
                        }
                }
                .distinctUntilChanged()
                .collect { snapshot ->
                    snapshot.forEach { (_, state) -> Log.d(TAG, state.viewState.title) }
                    // Write back original map (with real progress) so paused-on-kill tasks
                    // restore with the last known progress value.
                    val original =
                        synchronized(stateLock) {
                            taskStateMap
                                .toMap()
                                .filter { (_, state) -> state.downloadState !is Completed }
                                .mapValues { (task, state) ->
                                    if (
                                        state.downloadState == ReadyWithInfo &&
                                            resumedActionMap[task.id] == Transfer
                                    ) {
                                        state.copy(
                                            downloadState =
                                                Paused(Transfer, resumedProgressMap[task.id])
                                        )
                                    } else state
                                }
                        }
                    PreferenceUtil.encodeTaskListBackup(original)
                }
        }
    }

    private fun enqueueFromBackup() {
        PreferenceUtil.decodeTaskListBackup()
            .filterValues { it.downloadState !is Completed }
            .mapValues { (_, state) ->
                state.copy(downloadState = state.downloadState.restoredState())
            }
            .forEach(::enqueue)
        // The initial network callback may have run before the backup was loaded.
        resumeNetworkPausedTasks()
    }

    private fun Map<Task, Task.State>.countRunning(): Int = count { (_, state) ->
        state.downloadState is Running || state.downloadState is FetchingInfo
    }

    override fun getTaskStateMap(): SnapshotStateMap<Task, Task.State> {
        return taskStateMap
    }

    override fun enqueue(task: Task) =
        synchronized(stateLock) {
            taskStateMap[task] =
                Task.State(Idle, null, Task.ViewState(url = task.url, title = task.url))
        }

    override fun enqueue(task: Task, state: Task.State) =
        synchronized(stateLock) { taskStateMap[task] = state }

    override fun remove(task: Task): Boolean =
        synchronized(stateLock) {
            val state = taskStateMap[task] ?: return@synchronized false
            if (state.downloadState is DownloadState.Cancelable) return@synchronized false
            resumedProgressMap.remove(task.id)
            resumedActionMap.remove(task.id)
            retryCountMap.remove(task.id)
            taskStateMap.remove(task)
            true
        }

    override fun cancel(task: Task): Boolean = task.cancelImpl()

    override fun pause(task: Task): Boolean = task.pauseImpl()

    override fun resume(task: Task): Boolean = task.resumeImpl()

    override fun restart(task: Task) {
        task.restartImpl()
    }

    override fun applyQueueAction(action: QueueAction): Int =
        synchronized(stateLock) {
            taskStateMap.toMap().count { (task, state) ->
                action.matches(state.downloadState) &&
                    when (action) {
                        QueueAction.ResumeAll -> task.resumeImpl()
                        QueueAction.RetryFailed -> task.restartImpl()
                        QueueAction.ClearCompleted -> remove(task)
                    }
            }
        }

    override fun cleanup() {
        runCatching { App.connectivityManager.unregisterNetworkCallback(networkCallback) }
        scope.cancel()
        releaseDownloadWakeLock()
    }

    private val Task.state: Task.State
        get() = taskStateMap[this]!!

    private var Task.downloadState: DownloadState
        get() = state.downloadState
        set(value) {
            val previous = state
            taskStateMap[this] = previous.copy(downloadState = value)
        }

    private val Task.info: VideoInfo?
        get() = state.videoInfo

    private val Task.viewState: Task.ViewState
        get() = state.viewState

    private fun Task.isActiveAttempt(job: Job): Boolean =
        synchronized(stateLock) {
            val active = taskStateMap[this]?.downloadState as? DownloadState.Cancelable
            active?.job === job && job.isActive
        }

    /** Progress and late results from an old attempt must not resurrect paused/deleted tasks. */
    private fun Task.updateActiveState(job: Job, update: (Task.State) -> Task.State): Boolean =
        synchronized(stateLock) {
            val previous = taskStateMap[this] ?: return@synchronized false
            val active = previous.downloadState as? DownloadState.Cancelable
            if (active?.job !== job || !job.isActive) return@synchronized false
            taskStateMap[this] = update(previous)
            true
        }

    private val Task.notificationId: Int
        get() = id.hashCode()

    /** Reserve each slot before starting its job; callbacks can also trigger this scheduler. */
    private fun doYourWork() =
        synchronized(stateLock) {
            val networkAvailable = PreferenceUtil.isNetworkAvailableForDownload()
            val maxConcurrency = MAX_CONCURRENT_DOWNLOADS.getInt()
            val effectiveLimit = if (maxConcurrency == 0) Int.MAX_VALUE else maxConcurrency
            while (taskStateMap.countRunning() < effectiveLimit) {
                val next =
                    taskStateMap.entries
                        .filter { (task, state) ->
                            (state.downloadState == ReadyWithInfo || state.downloadState == Idle) &&
                                (networkAvailable || resumedActionMap[task.id] == Transfer)
                        }
                        .minWithOrNull(
                            compareBy<Map.Entry<Task, Task.State>> { it.value.downloadState }
                                .thenBy { it.key.timeCreated }
                        ) ?: break
                when (next.value.downloadState) {
                    Idle -> next.key.prepare()
                    ReadyWithInfo -> next.key.download()
                    else -> break
                }
            }
        }

    private fun Task.prepare() {
        check(downloadState == Idle)
        if (type is TypeInfo.CustomCommand) {
            execute()
        } else {
            fetchInfo()
        }
    }

    private fun isNetworkError(throwable: Throwable): Boolean {
        return throwable.message?.let { msg ->
            NETWORK_ERROR_KEYWORDS.any { msg.contains(it, ignoreCase = true) }
        } ?: false
    }

    private fun scheduleNetworkPause() {
        networkPauseJob?.cancel()
        val startAt = networkDegradedAtMs
        if (startAt == 0L) return
        val pauseDelayMs = PreferenceUtil.getNetworkPauseDelayMs()
        networkPauseJob =
            scope.launch {
                val elapsed = System.currentTimeMillis() - startAt
                delay((pauseDelayMs - elapsed).coerceAtLeast(0L))
                synchronized(stateLock) {
                    if (
                        !PreferenceUtil.isNetworkAvailableForDownload() &&
                            networkDegradedAtMs == startAt
                    ) {
                        pauseRunningTasksForNetwork()
                    }
                }
            }
    }

    private fun markNetworkDegraded() =
        synchronized(stateLock) {
            if (networkDegradedAtMs == 0L) networkDegradedAtMs = System.currentTimeMillis()
            scheduleNetworkPause()
        }

    private fun ensureNetworkDegradedStart() =
        synchronized(stateLock) {
            if (networkDegradedAtMs == 0L) {
                networkDegradedAtMs = System.currentTimeMillis()
                scheduleNetworkPause()
            }
        }

    private fun clearNetworkDegraded() =
        synchronized(stateLock) {
            networkDegradedAtMs = 0L
            networkPauseJob?.cancel()
        }

    private fun isWithinNetworkGracePeriod(): Boolean {
        val startAt = networkDegradedAtMs
        return startAt != 0L &&
            System.currentTimeMillis() - startAt < PreferenceUtil.getNetworkPauseDelayMs()
    }

    private fun pauseRunningTasksForNetwork() =
        synchronized(stateLock) {
            taskStateMap.toMap().forEach { (task, state) ->
                when (val current = state.downloadState) {
                    is DownloadState.Cancelable ->
                        if (current.action != Transfer) {
                            task.pauseForReason(current, PauseReason.Network)
                        }
                    is WaitingForNetwork ->
                        task.downloadState =
                            Paused(current.action, current.progress, PauseReason.Network)
                    ReadyWithInfo ->
                        if (resumedActionMap[task.id] != Transfer) {
                            task.downloadState = Paused(Download, reason = PauseReason.Network)
                        }
                    Idle -> task.downloadState = Paused(FetchInfo, reason = PauseReason.Network)
                    else -> Unit // Never touch a manual pause, cancellation, error or completion.
                }
            }
        }

    private fun resumeNetworkPausedTasks() =
        synchronized(stateLock) {
            if (!PreferenceUtil.isNetworkAvailableForDownload()) return@synchronized
            val autoResume = AUTO_RESUME_ON_RECONNECT.getBoolean()
            taskStateMap.toMap().forEach { (task, state) ->
                val current = state.downloadState
                if (current.shouldResumeOnNetwork(autoResume)) {
                    val action = (current as DownloadState.Restartable).action
                    current.savedProgress()?.let { resumedProgressMap[task.id] = it }
                    task.downloadState = task.queuedStateFor(action)
                }
            }
        }

    /**
     * A failed process must leave Running/FetchingInfo even if reconnection happens immediately.
     */
    private fun Task.waitForNetwork(job: Job) {
        ensureNetworkDegradedStart()
        val title = synchronized(stateLock) { taskStateMap[this]?.viewState?.title } ?: return
        val changed =
            updateActiveState(job) { previous ->
                previous.copy(
                    downloadState =
                        previous.downloadState.afterNetworkFailure(isWithinNetworkGracePeriod())
                            ?: previous.downloadState
                )
            }
        if (!changed) {
            if (PreferenceUtil.isNetworkAvailableForDownload()) handleNetworkChange()
            return
        }
        retryCountMap.remove(id)
        NotificationUtil.updateNotification(
            notificationId = notificationId,
            title = title,
            text = appContext.getString(R.string.queue_waiting_network),
        )
        // Cover a callback that arrived between checking connectivity and publishing Waiting.
        if (PreferenceUtil.isNetworkAvailableForDownload()) handleNetworkChange()
    }

    private fun Task.fetchInfo() {
        check(downloadState == Idle)
        val playlistIndex = (type as? TypeInfo.Playlist)?.index
        scope
            .launch(start = CoroutineStart.LAZY) {
                val attemptJob = currentCoroutineContext().job
                DownloadUtil.fetchVideoInfoFromUrl(
                        url = url,
                        playlistIndex = playlistIndex,
                        preferences = preferences,
                        taskKey = id,
                    )
                    .onSuccess { videoInfo ->
                        updateActiveState(attemptJob) { previous ->
                            previous.copy(
                                videoInfo = videoInfo,
                                downloadState = ReadyWithInfo,
                                viewState = Task.ViewState.fromVideoInfo(videoInfo),
                            )
                        }
                    }
                    .onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable
                        if (
                            throwable is YoutubeDL.CanceledException || !isActiveAttempt(attemptJob)
                        ) {
                            return@onFailure
                        }
                        if (!PreferenceUtil.isNetworkAvailableForDownload()) {
                            waitForNetwork(attemptJob)
                            return@onFailure
                        }
                        val title =
                            synchronized(stateLock) {
                                taskStateMap[this@fetchInfo]?.viewState?.title
                            }
                        if (
                            updateActiveState(attemptJob) {
                                it.copy(downloadState = Error(throwable, FetchInfo))
                            }
                        ) {
                            NotificationUtil.notifyError(
                                title = title.orEmpty(),
                                textId = R.string.fetch_info_error_msg,
                                notificationId = notificationId,
                                report = throwable.message ?: "Unknown error",
                            )
                        }
                    }
            }
            .also { job ->
                downloadState = FetchingInfo(job = job, taskId = id)
                job.start()
            }
    }

    /** Each attempt gets its own throttle; old attempts cannot publish progress after a pause. */
    private fun Task.createProgressCallback(
        job: Job,
        title: String,
        templateName: String? = null,
    ): (Float, Long, String) -> Unit {
        var lastUiUpdateAtMs = 0L
        var lastNotifiedAtMs = 0L
        var lastNotifiedProgress = -1
        return callback@{ percentage, _, text ->
            if (!isActiveAttempt(job)) return@callback
            val now = System.currentTimeMillis()
            val cleanText = text.removePrefix("[download] ").removePrefix("[download]").trim()
            if (now - lastUiUpdateAtMs >= PROGRESS_UI_UPDATE_THROTTLE_MS) {
                lastUiUpdateAtMs = now
                updateActiveState(job) { previous ->
                    val running = previous.downloadState as Running
                    previous.copy(
                        downloadState =
                            running.copy(progress = percentage / 100f, progressText = cleanText)
                    )
                }
            }
            val progress = percentage.toInt()
            if (
                progress != lastNotifiedProgress &&
                    now - lastNotifiedAtMs >= PROGRESS_NOTIFICATION_THROTTLE_MS &&
                    isActiveAttempt(job)
            ) {
                lastNotifiedAtMs = now
                lastNotifiedProgress = progress
                if (templateName == null) {
                    NotificationUtil.notifyProgress(
                        notificationId = notificationId,
                        progress = progress,
                        text = cleanText,
                        title = title,
                        taskId = id,
                    )
                } else {
                    NotificationUtil.makeNotificationForCustomCommand(
                        notificationId = notificationId,
                        taskId = id,
                        progress = progress,
                        templateName = templateName,
                        taskUrl = url,
                        text = text,
                    )
                }
            }
        }
    }

    private fun Task.transferCallback(job: Job, title: String): (TransferProgress) -> Unit {
        var lastUpdate = 0L
        var lastNotification = 0L
        return { progress ->
            if (isActiveAttempt(job)) {
                val now = System.currentTimeMillis()
                if (
                    lastUpdate == 0L ||
                        now - lastUpdate >= PROGRESS_UI_UPDATE_THROTTLE_MS ||
                        progress.completedFiles == progress.totalFiles
                ) {
                    lastUpdate = now
                    val status =
                        if (progress.totalFiles > 0)
                            appContext.getString(
                                R.string.storage_transfer_progress,
                                progress.completedFiles,
                                progress.totalFiles,
                                progress.backend.ifBlank {
                                    appContext.getString(R.string.storage_backend_generic)
                                },
                            )
                        else appContext.getString(R.string.storage_transfer_preparing)
                    updateActiveState(job) { previous ->
                        val running = previous.downloadState as Running
                        previous.copy(
                            downloadState =
                                running.copy(
                                    progress =
                                        if (progress.totalFiles > 0) progress.fraction else -1f,
                                    progressText = status,
                                    transferProgress = progress,
                                )
                        )
                    }
                    if (
                        now - lastNotification >= PROGRESS_NOTIFICATION_THROTTLE_MS ||
                            progress.completedFiles == progress.totalFiles
                    ) {
                        lastNotification = now
                        NotificationUtil.notifyProgress(
                            notificationId = notificationId,
                            title = title,
                            progress =
                                if (progress.totalFiles > 0) (progress.fraction * 100).toInt()
                                else -1,
                            text = status,
                            taskId = id,
                        )
                    }
                }
            }
        }
    }

    private fun Task.download() {
        // Also tolerate a command restored from an older ReadyWithInfo recovery path.
        if (type is TypeInfo.CustomCommand) {
            downloadState = Idle
            execute()
            return
        }
        check(downloadState == ReadyWithInfo)
        val videoInfo = checkNotNull(info)
        val title = viewState.title
        scope
            .launch(start = CoroutineStart.LAZY) {
                val attemptJob = currentCoroutineContext().job
                val onTransfer = transferCallback(attemptJob, title)
                val transferOnly = resumedActionMap.remove(id) == Transfer
                val result =
                    if (transferOnly) {
                        DownloadUtil.resumeFileTransfer(videoInfo, id, preferences, onTransfer)
                    } else {
                        DownloadUtil.downloadVideo(
                            videoInfo = videoInfo,
                            taskId = id,
                            downloadPreferences = preferences,
                            transferCallback = onTransfer,
                            progressCallback = createProgressCallback(attemptJob, title),
                        )
                    }
                result
                    .onSuccess { pathList ->
                        if (
                            !updateActiveState(attemptJob) {
                                it.copy(downloadState = Completed(pathList.firstOrNull()))
                            }
                        )
                            return@onSuccess
                        retryCountMap.remove(id)
                        val text =
                            appContext.getString(
                                if (pathList.isEmpty()) R.string.status_completed
                                else R.string.download_finish_notification
                            )
                        val intent =
                            FileUtil.createIntentForOpeningFile(pathList.firstOrNull())?.let {
                                PendingIntent.getActivity(
                                    appContext,
                                    0,
                                    it,
                                    PendingIntent.FLAG_IMMUTABLE,
                                )
                            }
                        NotificationUtil.finishNotification(
                            notificationId,
                            title = title,
                            text = text,
                            intent = intent,
                        )
                        if (preferences.downloadDocs) DownloadUtil.writeDocsTextFile(videoInfo)
                    }
                    .onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable
                        if (
                            throwable is YoutubeDL.CanceledException || !isActiveAttempt(attemptJob)
                        ) {
                            return@onFailure
                        }
                        if ((downloadState as? Running)?.action == Transfer) {
                            if (
                                updateActiveState(attemptJob) {
                                    it.copy(downloadState = Error(throwable, Transfer))
                                }
                            ) {
                                NotificationUtil.notifyError(
                                    title = title,
                                    textId = R.string.storage_transfer_failed,
                                    notificationId = notificationId,
                                    report =
                                        throwable.message
                                            ?: "Storage transfer failed; source files were retained",
                                )
                            }
                            return@onFailure
                        }
                        if (!PreferenceUtil.isNetworkAvailableForDownload()) {
                            waitForNetwork(attemptJob)
                            return@onFailure
                        }
                        val retries = retryCountMap.getOrDefault(id, 0)
                        if (isNetworkError(throwable) && retries < MAX_AUTO_RETRIES) {
                            val attempt = retries + 1
                            retryCountMap[id] = attempt
                            val changed =
                                updateActiveState(attemptJob) { previous ->
                                    val running = previous.downloadState as Running
                                    previous.copy(
                                        downloadState =
                                            running.copy(
                                                progressText =
                                                    appContext.getString(
                                                        R.string.queue_retrying,
                                                        attempt,
                                                        MAX_AUTO_RETRIES,
                                                    )
                                            )
                                    )
                                }
                            if (!changed) return@onFailure
                            Log.d(
                                TAG,
                                "Network error — retrying ($attempt/$MAX_AUTO_RETRIES): " +
                                    throwable.message,
                            )
                            delay(RETRY_DELAY_MS)
                            updateActiveState(attemptJob) { previous ->
                                previous.downloadState.savedProgress()?.let {
                                    resumedProgressMap[id] = it
                                }
                                previous.copy(downloadState = queuedStateFor(Download))
                            }
                        } else if (
                            updateActiveState(attemptJob) {
                                it.copy(downloadState = Error(throwable, Download))
                            }
                        ) {
                            retryCountMap.remove(id)
                            NotificationUtil.notifyError(
                                title = title,
                                textId = R.string.download_error_msg,
                                notificationId = notificationId,
                                report = throwable.message ?: "Unknown error",
                            )
                        }
                    }
            }
            .also { job ->
                downloadState =
                    Running(
                        job,
                        id,
                        resumedProgressMap.remove(id) ?: -1f,
                        transferProgress =
                            if (resumedActionMap[id] == Transfer) TransferProgress() else null,
                    )
                job.start()
            }
    }

    private fun Task.pauseImpl(): Boolean =
        synchronized(stateLock) {
            when (val current = taskStateMap[this]?.downloadState) {
                is DownloadState.Cancelable -> pauseForReason(current, PauseReason.User)
                is WaitingForNetwork -> {
                    publishPause(current.action, current.progress, PauseReason.User)
                    true
                }
                Idle -> {
                    publishPause(FetchInfo, null, PauseReason.User)
                    true
                }
                ReadyWithInfo -> {
                    publishPause(
                        resumedActionMap[id] ?: Download,
                        resumedProgressMap[id],
                        PauseReason.User,
                    )
                    true
                }
                is Paused -> {
                    if (current.reason == PauseReason.User) false
                    else {
                        downloadState = current.copy(reason = PauseReason.User)
                        true
                    }
                }
                else -> false
            }
        }

    private fun Task.publishPause(
        action: Task.RestartableAction,
        progress: Float?,
        reason: PauseReason,
    ) {
        downloadState = Paused(action, progress, reason)
        NotificationUtil.updateNotification(
            notificationId = notificationId,
            title = viewState.title,
            text =
                appContext.getString(
                    if (reason == PauseReason.User) R.string.queue_paused_by_user
                    else R.string.queue_paused_network
                ),
        )
    }

    private fun Task.pauseForReason(
        current: DownloadState.Cancelable,
        reason: PauseReason,
    ): Boolean {
        val progress = (current as? Running)?.progress
        // Publish the pause before cancelling so late callbacks cannot overwrite it.
        publishPause(current.action, progress, reason)
        current.job.cancel()
        if (current.action != Transfer) {
            runCatching { YoutubeDL.destroyProcessById(current.taskId) }
                .onFailure { Log.w(TAG, "Failed to stop paused task", it) }
        }
        return true
    }

    private fun Task.resumeImpl(): Boolean =
        synchronized(stateLock) {
            val current = taskStateMap[this]?.downloadState as? Paused ?: return@synchronized false
            current.progress?.let { resumedProgressMap[id] = it }
            resumedActionMap[id] = current.action
            retryCountMap.remove(id)
            downloadState = queuedStateFor(current.action)
            true
        }

    private fun Task.cancelImpl(): Boolean =
        synchronized(stateLock) {
            val current = taskStateMap[this]?.downloadState ?: return@synchronized false
            val action =
                when (current) {
                    is DownloadState.Cancelable -> current.action
                    is Paused -> current.action
                    is WaitingForNetwork -> current.action
                    Idle -> FetchInfo
                    ReadyWithInfo -> resumedActionMap[id] ?: Download
                    else -> return@synchronized false
                }
            downloadState = Canceled(action, current.savedProgress())
            retryCountMap.remove(id)
            resumedProgressMap.remove(id)
            resumedActionMap.remove(id)
            if (current is DownloadState.Cancelable) {
                current.job.cancel()
                if (current.action != Transfer) {
                    runCatching { YoutubeDL.destroyProcessById(current.taskId) }
                        .onFailure { Log.w(TAG, "Failed to stop cancelled task", it) }
                }
            }
            NotificationUtil.cancelNotification(notificationId)
            true
        }

    private fun Task.restartImpl(): Boolean =
        synchronized(stateLock) {
            val current =
                taskStateMap[this]?.downloadState as? DownloadState.Restartable
                    ?: return@synchronized false
            (current as DownloadState).savedProgress()?.let { resumedProgressMap[id] = it }
            resumedActionMap[id] = current.action
            retryCountMap.remove(id)
            downloadState = queuedStateFor(current.action)
            true
        }

    private fun Task.execute() {
        check(downloadState == Idle)
        val template = (type as TypeInfo.CustomCommand).template
        val title = viewState.title
        scope
            .launch(start = CoroutineStart.LAZY) {
                val attemptJob = currentCoroutineContext().job
                DownloadUtil.executeCustomCommandTask(
                        url,
                        id,
                        template,
                        preferences,
                        createProgressCallback(attemptJob, title, template.name),
                    )
                    .onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable
                        if (
                            throwable is YoutubeDL.CanceledException || !isActiveAttempt(attemptJob)
                        ) {
                            return@onFailure
                        }
                        if (!PreferenceUtil.isNetworkAvailableForDownload()) {
                            waitForNetwork(attemptJob)
                        } else if (
                            updateActiveState(attemptJob) {
                                it.copy(downloadState = Error(throwable, Download))
                            }
                        ) {
                            NotificationUtil.notifyError(
                                title = title,
                                textId = R.string.download_error_msg,
                                notificationId = notificationId,
                                report = throwable.message ?: "Unknown error",
                            )
                        }
                    }
                    .onSuccess {
                        if (
                            !updateActiveState(attemptJob) {
                                it.copy(downloadState = Completed(null))
                            }
                        ) {
                            return@onSuccess
                        }
                        NotificationUtil.finishNotification(
                            notificationId = notificationId,
                            title = title,
                            text = appContext.getString(R.string.status_completed),
                            intent = null,
                        )
                    }
            }
            .also { job ->
                downloadState = Running(job, id, resumedProgressMap.remove(id) ?: -1f)
                job.start()
            }
    }
}
