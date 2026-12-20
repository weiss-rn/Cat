package com.junkfood.seal.ui.page.downloadv2.configure

import com.junkfood.seal.database.objects.CommandTemplate
import com.junkfood.seal.download.DownloaderV2
import com.junkfood.seal.download.FakeDownloaderV2
import com.junkfood.seal.download.Task
import com.junkfood.seal.ui.page.downloadv2.configure.DownloadDialogViewModel.Action
import com.junkfood.seal.ui.page.downloadv2.configure.DownloadDialogViewModel.SheetState
import com.junkfood.seal.util.DownloadUtil.DownloadPreferences
import org.junit.Assert.*
import org.junit.Test

class DownloadDialogViewModelTest {
    private class RecordingDownloader : DownloaderV2 by FakeDownloaderV2 {
        val enqueued = mutableListOf<Task>()

        override fun enqueue(task: Task) {
            enqueued += task
        }

        override fun enqueue(task: Task, state: Task.State) {
            enqueued += task
        }
    }

    private val preferences = DownloadPreferences.EMPTY

    @Test
    fun blankProceedDoesNotReachConfiguration() {
        val vm = DownloadDialogViewModel(RecordingDownloader())
        vm.postAction(Action.ProceedWithURLs(listOf(" ")))
        assertTrue(vm.sheetStateFlow.value is SheetState.Error)
    }

    @Test
    fun proceedNormalizesMultipleLinks() {
        val vm = DownloadDialogViewModel(RecordingDownloader())
        vm.postAction(Action.ProceedWithURLs(listOf(" https://a.example/v  https://b.example/v ")))
        assertEquals(
            listOf("https://a.example/v", "https://b.example/v"),
            (vm.sheetStateFlow.value as SheetState.Configure).urlList,
        )
    }

    @Test
    fun invalidBatchNeverEnqueuesPartialDownloads() {
        val downloader = RecordingDownloader()
        val vm = DownloadDialogViewModel(downloader)
        vm.postAction(
            Action.DownloadWithPreset(listOf("https://example.com/v", "bad-input"), preferences)
        )
        assertTrue(downloader.enqueued.isEmpty())
        assertTrue(vm.sheetStateFlow.value is SheetState.Error)
    }

    @Test
    fun presetsTrimAndDeduplicateBeforeEnqueueing() {
        val downloader = RecordingDownloader()
        val vm = DownloadDialogViewModel(downloader)
        vm.postAction(
            Action.DownloadWithPreset(
                listOf(" https://a.example/v ", "https://a.example/v", "https://b.example/v"),
                preferences,
            )
        )
        assertEquals(
            listOf("https://a.example/v", "https://b.example/v"),
            downloader.enqueued.map { it.url },
        )
    }

    @Test
    fun invalidFetchRequestsAreRejectedBeforeStartingCoroutines() {
        val vm = DownloadDialogViewModel(RecordingDownloader())
        vm.postAction(Action.FetchFormats("", false, preferences))
        assertTrue(vm.sheetStateFlow.value is SheetState.Error)
        vm.postAction(Action.FetchPlaylist("ftp://example.com/v", preferences))
        assertTrue(vm.sheetStateFlow.value is SheetState.Error)
    }

    @Test
    fun commandLinksAreNormalizedAndTheSheetCloses() {
        val downloader = RecordingDownloader()
        val vm = DownloadDialogViewModel(downloader)
        vm.postAction(Action.ShowSheet(listOf("https://a.example/v")))
        vm.postAction(
            Action.RunCommand(
                " https://a.example/v\t https://b.example/v ",
                CommandTemplate(1, "Audio", "-x"),
                preferences,
            )
        )
        assertEquals("https://a.example/v\nhttps://b.example/v", downloader.enqueued.single().url)
        assertEquals(DownloadDialogViewModel.SheetValue.Hidden, vm.sheetValueFlow.value)
    }

    @Test
    fun invalidSharedUrlsCanReturnToUrlEntry() {
        val vm = DownloadDialogViewModel(RecordingDownloader())
        vm.postAction(Action.ShowSheet(listOf("invalid")))
        val error = vm.sheetStateFlow.value as SheetState.Error
        vm.postAction(error.action)
        assertEquals(SheetState.InputUrl, vm.sheetStateFlow.value)
    }
}
