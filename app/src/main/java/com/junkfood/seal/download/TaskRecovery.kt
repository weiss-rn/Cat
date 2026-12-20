package com.junkfood.seal.download

import com.junkfood.seal.download.Task.DownloadState
import com.junkfood.seal.download.Task.PauseReason
import com.junkfood.seal.download.Task.RestartableAction

/** Custom commands never fetch video info, including when recovering an older saved task. */
internal fun Task.queuedStateFor(action: RestartableAction): DownloadState =
    when {
        type is Task.TypeInfo.CustomCommand -> DownloadState.Idle
        action == RestartableAction.FetchInfo -> DownloadState.Idle
        else -> DownloadState.ReadyWithInfo
    }

internal fun DownloadState.savedProgress(): Float? =
    when (this) {
        is DownloadState.Running -> progress
        is DownloadState.WaitingForNetwork -> progress
        is DownloadState.Paused -> progress
        is DownloadState.Canceled -> progress
        else -> null
    }

/** Never let a late process failure overwrite a user pause/cancel or a completed task. */
internal fun DownloadState.afterNetworkFailure(withinGracePeriod: Boolean): DownloadState? {
    val activeState = this as? DownloadState.Cancelable ?: return null
    return if (withinGracePeriod) {
        DownloadState.WaitingForNetwork(activeState.action, savedProgress())
    } else {
        DownloadState.Paused(activeState.action, savedProgress(), PauseReason.Network)
    }
}

internal fun DownloadState.shouldResumeOnNetwork(autoResume: Boolean): Boolean =
    this is DownloadState.WaitingForNetwork ||
        (this is DownloadState.Paused && reason == PauseReason.Network && autoResume)

/** Keep foreground protection during a short grace-period wait, but not during full pauses. */
internal fun DownloadState.keepsServiceAlive(): Boolean =
    this is DownloadState.Running ||
        this is DownloadState.FetchingInfo ||
        this is DownloadState.WaitingForNetwork

/** Jobs cannot survive process death; retain progress and manual pauses in the backup. */
internal fun DownloadState.restoredState(): DownloadState =
    when (this) {
        is DownloadState.FetchingInfo,
        DownloadState.Idle -> DownloadState.Canceled(RestartableAction.FetchInfo)
        is DownloadState.Running -> DownloadState.Paused(action, progress)
        DownloadState.ReadyWithInfo -> DownloadState.Paused(RestartableAction.Download)
        is DownloadState.WaitingForNetwork ->
            DownloadState.Paused(action, progress, PauseReason.Network)
        else -> this
    }
