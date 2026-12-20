package com.junkfood.seal.download

import com.junkfood.seal.database.objects.CommandTemplate
import com.junkfood.seal.download.Task.DownloadState
import com.junkfood.seal.download.Task.PauseReason
import com.junkfood.seal.download.Task.RestartableAction
import com.junkfood.seal.util.DownloadUtil.DownloadPreferences
import kotlinx.coroutines.Job
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class TaskRecoveryTest {
    private fun task(type: Task.TypeInfo = Task.TypeInfo.URL) =
        Task("https://example.com/video", type, DownloadPreferences.EMPTY, id = "test-task")

    private fun command() = task(Task.TypeInfo.CustomCommand(CommandTemplate(1, "Audio", "-x")))

    @Test
    fun commandsResumeAndRetryWithoutVideoInfo() {
        val command = command()
        val states =
            listOf(
                DownloadState.Paused(RestartableAction.Download),
                DownloadState.Canceled(RestartableAction.Download),
                DownloadState.Error(action = RestartableAction.Download),
                DownloadState.WaitingForNetwork(RestartableAction.Download),
            )
        states.forEach { state ->
            assertEquals(
                DownloadState.Idle,
                command.queuedStateFor((state as DownloadState.Restartable).action),
            )
        }
        assertEquals(DownloadState.Idle, command.queuedStateFor(RestartableAction.FetchInfo))
    }

    @Test
    fun normalAndPlaylistTasksResumeAtTheCorrectStage() {
        listOf(task(), task(Task.TypeInfo.Playlist(2))).forEach {
            assertEquals(DownloadState.Idle, it.queuedStateFor(RestartableAction.FetchInfo))
            assertEquals(DownloadState.ReadyWithInfo, it.queuedStateFor(RestartableAction.Download))
        }
    }

    @Test
    fun briefDisconnectLeavesNoDeadRunningSlot() {
        val running = DownloadState.Running(Job(), "test-task", 0.42f)
        val waiting = running.afterNetworkFailure(withinGracePeriod = true)
        assertEquals(DownloadState.WaitingForNetwork(RestartableAction.Download, 0.42f), waiting)
        assertFalse(waiting is DownloadState.Cancelable)
        // Grace-period recovery is not a long network pause, even with auto-resume disabled.
        assertTrue(waiting!!.shouldResumeOnNetwork(autoResume = false))
        assertEquals(
            DownloadState.ReadyWithInfo,
            task().queuedStateFor((waiting as DownloadState.Restartable).action),
        )
    }

    @Test
    fun fetchingInfoCanRecoverFromABriefDisconnect() {
        val waiting =
            DownloadState.FetchingInfo(Job(), "test-task")
                .afterNetworkFailure(withinGracePeriod = true)
        assertEquals(DownloadState.WaitingForNetwork(RestartableAction.FetchInfo), waiting)
        assertEquals(
            DownloadState.Idle,
            task().queuedStateFor((waiting as DownloadState.Restartable).action),
        )
    }

    @Test
    fun longNetworkPauseRespectsAutoResumeSetting() {
        val paused =
            DownloadState.Running(Job(), "test-task", 0.25f)
                .afterNetworkFailure(withinGracePeriod = false)!!
        assertEquals(
            DownloadState.Paused(RestartableAction.Download, 0.25f, PauseReason.Network),
            paused,
        )
        assertFalse(paused.shouldResumeOnNetwork(autoResume = false))
        assertTrue(paused.shouldResumeOnNetwork(autoResume = true))
    }

    @Test
    fun lateFailuresNeverOverwriteUserActions() {
        val states =
            listOf(
                DownloadState.Paused(RestartableAction.Download, 0.5f, PauseReason.User),
                DownloadState.Canceled(RestartableAction.Download),
                DownloadState.Completed("/downloads/video.mp4"),
                DownloadState.Error(action = RestartableAction.Download),
            )
        states.forEach {
            assertNull(it.afterNetworkFailure(withinGracePeriod = true))
            assertFalse(it.shouldResumeOnNetwork(autoResume = true))
        }
    }

    @Test
    fun restoredJobsKeepProgressAndManualPauses() {
        val userPause = DownloadState.Paused(RestartableAction.Download, 0.5f, PauseReason.User)
        assertSame(userPause, userPause.restoredState())
        assertEquals(userPause, DownloadState.Running(Job(), "test-task", 0.5f).restoredState())
        assertEquals(
            DownloadState.Canceled(RestartableAction.FetchInfo),
            DownloadState.FetchingInfo(Job(), "test-task").restoredState(),
        )
    }

    @Test
    fun gracePeriodWaitKeepsForegroundProtectionWithoutARunningSlot() {
        val waiting: DownloadState = DownloadState.WaitingForNetwork(RestartableAction.Download)
        assertTrue(waiting.keepsServiceAlive())
        assertFalse(waiting is DownloadState.Cancelable)
        assertFalse(DownloadState.Paused(RestartableAction.Download).keepsServiceAlive())
        assertFalse(DownloadState.Completed(null).keepsServiceAlive())
    }

    @Test
    fun pausedFileTransfersRestoreAndQueueWithoutDownloadingAgain() {
        val progress =
            com.junkfood.seal.util.storage.TransferProgress(1, 3, 12L, 40L, "clip.mp4", "SAF")
        val running: DownloadState =
            DownloadState.Running(Job(), "test-task", 0.3f, transferProgress = progress)
        assertEquals(RestartableAction.Transfer, (running as DownloadState.Running).action)
        val restored = running.restoredState() as DownloadState.Paused
        assertEquals(RestartableAction.Transfer, restored.action)
        assertEquals(DownloadState.ReadyWithInfo, task().queuedStateFor(restored.action))
        val roundTrip =
            Json.decodeFromString<DownloadState>(Json.encodeToString<DownloadState>(running))
                as DownloadState.Running
        assertEquals(RestartableAction.Transfer, roundTrip.action)
        assertEquals(progress, roundTrip.transferProgress)
    }

    @Test
    fun waitingStateRoundTripsAndRestoresAsANetworkPause() {
        val waiting: DownloadState =
            DownloadState.WaitingForNetwork(RestartableAction.Download, 0.75f)
        val restored = Json.decodeFromString<DownloadState>(Json.encodeToString(waiting))
        assertEquals(waiting, restored)
        assertEquals(
            DownloadState.Paused(RestartableAction.Download, 0.75f, PauseReason.Network),
            restored.restoredState(),
        )
    }
}
