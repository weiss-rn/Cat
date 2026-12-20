package com.junkfood.seal.util.storage

import org.junit.Assert.*
import org.junit.Test

class TransferPathsTest {
    private fun parse(
        id: String,
        authority: String = "com.android.externalstorage.documents",
        scheme: String = "content",
        tree: Boolean = true,
    ) = parseExternalStorageTree(scheme, authority, tree, id)

    @Test
    fun validExternalStorageTreesMapOnlyKnownVolumes() {
        assertEquals(ExternalStorageTree("primary", "Download/Cat"), parse("primary:Download/Cat"))
        assertEquals(ExternalStorageTree("3916-1838", "Music"), parse("3916-1838:Music"))
        assertEquals(ExternalStorageTree("primary", ""), parse("primary:"))
    }

    @Test
    fun foreignProvidersAndMalformedVolumesAreNeverMapped() {
        assertNull(parse("primary:Download", authority = "example.provider"))
        assertNull(parse("primary:Download", scheme = "file"))
        assertNull(parse("primary:Download", tree = false))
        listOf(
                "../volume:Music",
                "raw:/storage/1234-5678/Music",
                "home:Music",
                "3916:Music",
                "primary",
                "primary:/Music",
            )
            .forEach { assertNull(it, parse(it)) }
    }

    @Test
    fun traversalAbsoluteEmptyAndControlComponentsAreRejected() {
        listOf(
                "../Music",
                "Download/../Music",
                "Download/./Music",
                "/Music",
                "Download//Music",
                "Music/",
                "Music\\other",
                "Music\u0000other",
                "Music\nother",
            )
            .forEach { assertNull(it, parse("primary:" + it)) }
    }

    @Test
    fun collisionSuffixPreservesExtensionAndHiddenNames() {
        assertEquals("video.mp4", collisionName("video.mp4", 0))
        assertEquals("video (2).mp4", collisionName("video.mp4", 2))
        assertEquals(".hidden (1)", collisionName(".hidden", 1))
        assertEquals("name (1)", collisionName("name", 1))
    }
}
