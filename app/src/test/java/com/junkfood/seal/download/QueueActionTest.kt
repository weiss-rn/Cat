package com.junkfood.seal.download

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import com.junkfood.seal.download.Task.DownloadState
import com.junkfood.seal.download.Task.RestartableAction
import com.junkfood.seal.util.DownloadUtil.DownloadPreferences
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test

class QueueActionTest {
    private class Queue : DownloaderV2 {
        val map = mutableStateMapOf<Task, Task.State>()
        val resumed = mutableListOf<Task>()
        val retried = mutableListOf<Task>()
        val removed = mutableListOf<Task>()

        override fun getTaskStateMap(): SnapshotStateMap<Task, Task.State> = map

        override fun cancel(task: Task) = false

        override fun pause(task: Task) = false

        override fun resume(task: Task): Boolean {
            val state = map[task] ?: return false
            val paused = state.downloadState as? DownloadState.Paused ?: return false
            resumed += task
            map[task] = state.copy(downloadState = task.queuedStateFor(paused.action))
            return true
        }

        override fun restart(task: Task) {
            val state = map[task] ?: return
            val restartable = state.downloadState as? DownloadState.Restartable ?: return
            retried += task
            map[task] = state.copy(downloadState = task.queuedStateFor(restartable.action))
        }

        override fun enqueue(task: Task) =
            enqueue(task, Task.State(DownloadState.Idle, null, Task.ViewState()))

        override fun enqueue(task: Task, state: Task.State) {
            map[task] = state
        }

        override fun remove(task: Task): Boolean {
            removed += task
            return map.remove(task) != null
        }

        fun add(id: String, state: DownloadState): Task {
            val task =
                Task("https://example.com/$id", preferences = DownloadPreferences.EMPTY, id = id)
            enqueue(task, Task.State(state, null, Task.ViewState()))
            return task
        }
    }

    @Test
    fun bulkActionsOnlyTouchMatchingStates() {
        val queue = Queue()
        val paused = queue.add("paused", DownloadState.Paused(RestartableAction.Download))
        val failed = queue.add("failed", DownloadState.Error(action = RestartableAction.Download))
        val completed = queue.add("completed", DownloadState.Completed("/downloads/kept.mp4"))
        val canceled = queue.add("canceled", DownloadState.Canceled(RestartableAction.Download))
        val running = queue.add("running", DownloadState.Running(Job(), "running"))
        val waiting =
            queue.add("waiting", DownloadState.WaitingForNetwork(RestartableAction.Download))

        assertEquals(1, queue.applyQueueAction(QueueAction.ResumeAll))
        assertEquals(listOf(paused), queue.resumed)
        assertEquals(1, queue.applyQueueAction(QueueAction.RetryFailed))
        assertEquals(listOf(failed), queue.retried)
        assertEquals(1, queue.applyQueueAction(QueueAction.ClearCompleted))
        assertEquals(listOf(completed), queue.removed)
        assertFalse(queue.map.containsKey(completed))
        assertTrue(queue.map[canceled]!!.downloadState is DownloadState.Canceled)
        assertTrue(queue.map[running]!!.downloadState is DownloadState.Running)
        assertTrue(queue.map[waiting]!!.downloadState is DownloadState.WaitingForNetwork)
        assertEquals(0, queue.applyQueueAction(QueueAction.ClearCompleted))
    }
}
