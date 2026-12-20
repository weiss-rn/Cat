package com.junkfood.seal.download

/** Clearing completed tasks removes queue entries only, never files or download history. */
enum class QueueAction {
    ResumeAll,
    RetryFailed,
    ClearCompleted;

    fun matches(state: Task.DownloadState): Boolean =
        when (this) {
            ResumeAll -> state is Task.DownloadState.Paused
            RetryFailed -> state is Task.DownloadState.Error
            ClearCompleted -> state is Task.DownloadState.Completed
        }
}
