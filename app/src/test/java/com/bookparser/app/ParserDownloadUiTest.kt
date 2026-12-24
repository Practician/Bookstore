package com.bookparser.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ParserDownloadUiTest {
    private fun parserSource(): String {
        val candidates = listOf(
            File("src/main/html_sources/parser.html"),
            File("app/src/main/html_sources/parser.html")
        )
        return candidates.firstOrNull { it.isFile }?.readText(Charsets.UTF_8)
            ?: error("parser.html not found from ${File(".").absolutePath}")
    }

    @Test
    fun downloadMenuOffersAllThreeModesAndOldPublicationSelectorIsGone() {
        val html = parserSource()

        assertTrue(html.contains("downloadAllBooks('fb2')"))
        assertTrue(html.contains("downloadAllBooks('epub')"))
        assertTrue(html.contains("downloadAllBooks('both')"))
        assertFalse(html.contains("name=\"publishFormat\""))
        assertFalse(html.contains("downloadZip()"))
    }

    @Test
    fun generatedEpubHasRequiredPackageFilesAndStoredMimetype() {
        val html = parserSource()

        assertTrue(html.contains("epub.file('mimetype', 'application/epub+zip', { compression: 'STORE' })"))
        assertTrue(html.contains("META-INF/container.xml"))
        assertTrue(html.contains("OEBPS/content.opf"))
        assertTrue(html.contains("OEBPS/nav.xhtml"))
        assertTrue(html.contains("properties=\"cover-image\""))
    }

    @Test
    fun preparedDownloadsUseExpectedArchiveNamesAndPreserveOriginalEpub() {
        val html = parserSource()

        assertTrue(html.contains("baseName + '.fb2.zip'"))
        assertTrue(html.contains("baseName + '.epub.zip'"))
        assertTrue(html.contains("baseName + '.pdf.zip'"))
        assertTrue(html.contains("ext === 'epub' && book.originalBuffer"))
        assertTrue(html.contains("new Uint8Array(book.originalBuffer)"))
    }

    @Test
    fun coversUseNumericFilenamesAndSaveDirectly() {
        val html = parserSource()

        assertTrue(html.contains("function makeNumericCoverFilename("))
        assertTrue(html.contains("return `\${num}.\${ext}`;"))
        // Filename is the series number; no number means 1, never the
        // position in the list. "1.0" from calibre is book 1, not 10.
        assertTrue(html.contains("let num = match ? parseFloat(match[0]) : 1;"))
        assertFalse(html.contains("fallbackIndex"))
        assertFalse(html.contains("_covers.zip"))
        assertFalse(html.contains("transliterate(`\${b.author} - \${b.title}`)"))
    }

    @Test
    fun coverLongSideIsScaledToExactly500BothWays() {
        val html = parserSource()

        // Larger covers shrink and smaller covers upscale: the long side
        // always ends at exactly 500 px, aspect ratio preserved. The old
        // "only shrink above 500" early return must be gone.
        assertTrue(html.contains("const TARGET = 500;"))
        assertTrue(html.contains("const sc = TARGET / longSide;"))
        assertTrue(html.contains("if (img.width >= img.height) cv.width = TARGET; else cv.height = TARGET;"))
        assertFalse(html.contains("longSide <= MAX"))

        // Translator covers follow the same rule.
        val translator = listOf(
            File("src/main/html_sources/translator.html"),
            File("app/src/main/html_sources/translator.html")
        ).first { it.isFile }.readText(Charsets.UTF_8)
        assertTrue(translator.contains("function scaleCoverTo500("))
        assertTrue(translator.contains("const sc = TARGET / longSide;"))
    }

    @Test
    fun duplicateNumericCoverNameIsRenamedAndPublishIsVerified() {
        val mainActivity = listOf(
            File("src/main/java/com/bookparser/app/MainActivity.kt"),
            File("app/src/main/java/com/bookparser/app/MainActivity.kt")
        ).first { it.isFile }.readText(Charsets.UTF_8)

        // A second 1.jpg must not be inserted under the taken name, writes
        // must not race, and clearing IS_PENDING must be verified instead
        // of reporting success for a pending/inactive Downloads row.
        assertTrue(mainActivity.contains("DownloadFileNames.uniqueName(fileName, takenNames)"))
        assertTrue(mainActivity.contains("synchronized(downloadsWriteLock)"))
        assertTrue(mainActivity.contains("MediaColumns.IS_PENDING"))
        assertTrue(mainActivity.contains("isPending == 0 && size > 0L"))

        // The UI reports the actual saved name (1.jpg -> 1 (1).jpg).
        val html = parserSource()
        assertTrue(html.contains("✅ Сохранено в Загрузки: \${fileName}"))
    }

    @Test
    fun autoSearchDoesNotHijackPublicationForm() {
        val html = parserSource()

        // Auto-search only on a real login transition, cancellable by publish.
        assertTrue(html.contains("const wasLoggedIn = authState.loggedIn;"))
        assertTrue(html.contains("if (!wasLoggedIn && currentBook && currentBook.title) scheduleAutoSearch(400);"))
        assertTrue(html.contains("function cancelAutoSearch()"))
        assertTrue(html.contains("cancelAutoSearch();\n            const bb = document.getElementById('bbArea').value;"))
        assertFalse(html.contains("setTimeout(() => searchOnForum(), 400)"))

        // Native side must also refuse forum search while publishing/logging in.
        val mainActivity = listOf(
            File("src/main/java/com/bookparser/app/MainActivity.kt"),
            File("app/src/main/java/com/bookparser/app/MainActivity.kt")
        ).first { it.isFile }.readText(Charsets.UTF_8)
        assertTrue(mainActivity.contains("if (isForumVisible && (pendingBookJson != null || isPublishing || isWaitingForLogin))"))
        assertTrue(mainActivity.contains("lastNotifiedLoggedIn"))
    }

    @Test
    fun translatorAndSearchHtmlIncludeCriticalFixes() {
        val trFile = listOf(
            File("src/main/html_sources/translator.html"),
            File("app/src/main/html_sources/translator.html")
        ).first { it.isFile }.readText(Charsets.UTF_8)

        assertTrue(trFile.contains("pdfjsLib.GlobalWorkerOptions.workerSrc = 'pdf.worker.min.js'"))
        assertTrue(trFile.contains("window.onFileLoaded = function("))
        assertTrue(trFile.contains("applyGlossary("))
        assertTrue(trFile.contains("restoreGlossary("))
        assertTrue(trFile.contains("compression: 'STORE'"))

        val srFile = listOf(
            File("src/main/html_sources/search.html"),
            File("app/src/main/html_sources/search.html")
        ).first { it.isFile }.readText(Charsets.UTF_8)

        assertTrue(srFile.contains("function isDirectDownloadFormat("))
        assertTrue(srFile.contains("renderFilterChips()"))
    }
}
