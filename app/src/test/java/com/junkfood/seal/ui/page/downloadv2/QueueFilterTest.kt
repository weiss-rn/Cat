package com.junkfood.seal.ui.page.downloadv2

import com.junkfood.seal.download.Task
import com.junkfood.seal.download.Task.DownloadState
import com.junkfood.seal.download.Task.PauseReason
import com.junkfood.seal.download.Task.RestartableAction
import com.junkfood.seal.util.DownloadUtil.DownloadPreferences
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test

class QueueFilterTest {
    private fun entry(state: DownloadState): Pair<Task, Task.State> =
        Task(
            "https://example.com/v",
            preferences = DownloadPreferences.EMPTY,
            id = "filter-test",
        ) to Task.State(state, null, Task.ViewState())

    @Test
    fun pausedFilterIncludesManualNetworkAndGracePeriodWaits() {
        listOf(
                DownloadState.Paused(RestartableAction.Download),
                DownloadState.Paused(RestartableAction.Download, reason = PauseReason.Network),
                DownloadState.WaitingForNetwork(RestartableAction.FetchInfo),
            )
            .forEach {
                assertTrue(Filter.Paused.predict(entry(it)))
                assertFalse(Filter.Downloading.predict(entry(it)))
            }
    }

    @Test
    fun pausedFilterExcludesOtherStates() {
        listOf(
                DownloadState.Idle,
                DownloadState.ReadyWithInfo,
                DownloadState.Running(Job(), "filter-test"),
                DownloadState.Completed(null),
                DownloadState.Canceled(RestartableAction.Download),
                DownloadState.Error(action = RestartableAction.Download),
            )
            .forEach { assertFalse(Filter.Paused.predict(entry(it))) }
    }
}
