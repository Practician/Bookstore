package com.bookparser.app

import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadFileNamesTest {

    @Test
    fun secondCoverWithSameNumericNameGetsFreeName() {
        // Reported bug: saving another `1.jpg` while the first one is still
        // in Downloads left the second picture pending/inactive.
        assertEquals("1.jpg", DownloadFileNames.uniqueName("1.jpg", emptySet()))
        assertEquals("1 (1).jpg", DownloadFileNames.uniqueName("1.jpg", setOf("1.jpg")))
        assertEquals(
            "1 (2).jpg",
            DownloadFileNames.uniqueName("1.jpg", setOf("1.jpg", "1 (1).jpg"))
        )
    }

    @Test
    fun uniqueNameIsCaseInsensitiveAndKeepsDoubleExtensions() {
        assertEquals(
            "Book (1).fb2.zip",
            DownloadFileNames.uniqueName("Book.fb2.zip", setOf("book.fb2.zip"))
        )
        assertEquals("cover (1)", DownloadFileNames.uniqueName("cover", setOf("cover")))
    }

    @Test
    fun canonicalMimeTypeFixesNonStandardImageTypes() {
        assertEquals("image/jpeg", DownloadFileNames.canonicalMimeType("1.jpg", "image/jpg"))
        assertEquals(
            "image/png",
            DownloadFileNames.canonicalMimeType("2.png", "image/png; charset=binary")
        )
        assertEquals(
            "application/zip",
            DownloadFileNames.canonicalMimeType("book.fb2.zip", "")
        )
    }

    @Test
    fun imageNameAndMimeFollowActualBytes() {
        val pngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00
        )
        assertEquals(
            "1.png" to "image/png",
            DownloadFileNames.correctedNameAndMime("1.gif", "image/gif", pngBytes)
        )

        val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertEquals(
            "3.jpg" to "image/jpeg",
            DownloadFileNames.correctedNameAndMime("3.jpg", "image/jpg", jpegBytes)
        )

        assertEquals(
            "book.fb2.zip" to "application/zip",
            DownloadFileNames.correctedNameAndMime("book.fb2.zip", "", byteArrayOf(0x50, 0x4B))
        )
    }
}
