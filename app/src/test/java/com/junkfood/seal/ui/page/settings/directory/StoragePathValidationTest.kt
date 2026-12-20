package com.junkfood.seal.ui.page.settings.directory

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoragePathValidationTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun restrictedSegmentsAreExactNotSubstringMatches() {
        assertTrue(isRestrictedPath("/storage/emulated/0/Android/data/other.app"))
        assertTrue(isRestrictedPath("/storage/1234-5678/Android/obb"))
        assertFalse(isRestrictedPath("/storage/emulated/0/Android/database"))
        assertFalse(isRestrictedPath("/storage/emulated/0/Android/obb-backup"))
        assertFalse(isRestrictedPath("/storage/emulated/0/Documents/data"))
        assertFalse(isRestrictedPath("/storage/emulated/0/MyAndroid/data"))
    }

    @Test
    fun traversalCannotHideARestrictedDestination() {
        assertTrue(isRestrictedPath("/storage/emulated/0/Documents/../Android/data/test"))
        assertTrue(isRestrictedPath("/storage/emulated/0/Android/media/../obb/test"))
        assertFalse(isRestrictedPath("/storage/emulated/0/Android/data/../media/test"))
    }

    @Test
    fun directRestrictedOutputIsNeverAnAffirmativeResult() {
        val android = File(temporaryFolder.root, "Android")
        listOf("data", "obb").forEach { segment ->
            val destination = File(android, segment).apply { mkdirs() }
            assertEquals(PathCheck.BlockedRestricted, checkDirectOutputPath(destination.path))
        }
        assertFalse(PathCheck.BlockedRestricted.canCommit)
    }

    @Test
    fun blankResetsTheOptionalOutputDirectory() {
        assertEquals(PathCheck.Blank, checkDirectOutputPath("  "))
        assertTrue(PathCheck.Blank.canCommit)
    }

    @Test
    fun relativeAndInvalidPathsAreRejected() {
        assertEquals(PathCheck.InvalidPath, checkDirectOutputPath("relative/folder"))
        assertEquals(
            PathCheck.InvalidPath,
            checkDirectOutputPath(temporaryFolder.root.path + "\u0000"),
        )
        assertEquals(PathCheck.InvalidPath, checkDirectOutputPath(temporaryFolder.root.path + "\n"))
        assertEquals(
            PathCheck.InvalidPath,
            checkDirectOutputPath(File(temporaryFolder.root, "one/../two").path),
        )
        assertFalse(PathCheck.InvalidPath.canCommit)
    }

    @Test
    fun existingRegularFileIsNotAnOutputDirectory() {
        val file = temporaryFolder.newFile("existing.txt")
        assertEquals(PathCheck.NotWritable, checkDirectOutputPath(file.path))
        assertEquals(PathCheck.NotWritable, checkDirectOutputPath(File(file, "child").path))
        assertTrue(file.isFile)
    }

    @Test
    fun missingNestedDirectoryUsesWritableAncestorWithoutCreatingAnything() {
        val nested = File(temporaryFolder.root, "one/two/three")
        assertEquals(PathCheck.Ok, checkDirectOutputPath(nested.path))
        assertFalse(File(temporaryFolder.root, "one").exists())
    }

    @Test
    fun latestRequestWinsEvenIfOldIoFinishesAfterTheNewRequest() {
        val validator = LatestPathValidation()
        val old = validator.begin("old")
        val latest = validator.begin("latest")
        assertTrue(validator.isCurrent(latest))
        assertFalse(validator.isCurrent(old))
    }

    @Test
    fun returningToSameTextDoesNotReuseAnOlderResult() {
        val validator = LatestPathValidation()
        val first = validator.begin("A")
        validator.begin("B")
        val current = validator.begin("A")
        assertFalse(validator.isCurrent(first))
        assertTrue(validator.isCurrent(current))
    }

    @Test
    fun confirmationRequiresAFreshTicketAndCanBeInvalidatedByDismissOrRefresh() {
        val validator = LatestPathValidation()
        val displayed = validator.begin("path")
        val confirmation = validator.begin("path")
        assertFalse(validator.isCurrent(displayed))
        assertTrue(validator.isCurrent(confirmation))
        validator.invalidate()
        assertFalse(validator.isCurrent(confirmation))
    }

    @Test
    fun confirmationRecheckDetectsDirectoryReplacedByFile() {
        val directory = temporaryFolder.newFolder("output")
        assertEquals(PathCheck.Ok, checkDirectOutputPath(directory.path))
        assertTrue(directory.delete())
        assertTrue(directory.createNewFile())
        assertEquals(PathCheck.NotWritable, checkDirectOutputPath(directory.path))
    }
}
