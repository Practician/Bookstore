package com.bookparser.app

/**
 * Pure filename/MIME rules for files saved to the public Downloads folder.
 *
 * Cover images intentionally use short numeric names (`1.jpg`, `2.jpg`, ...),
 * so saving another series (or the same cover again) routinely collides with
 * a file that is already in Downloads. Android/MediaStore does not reliably
 * resolve that collision for us: on some devices the second insert stays in
 * the pending state, which file managers show as an inactive item without an
 * image thumbnail. Callers therefore pick a free name up front and verify
 * that MediaStore actually published the row.
 */
object DownloadFileNames {

    private val doubleExtensions = listOf(".fb2.zip", ".epub.zip", ".pdf.zip")

    /** `1.jpg` -> `1.jpg`, `1 (1).jpg`, `1 (2).jpg`, ... for attempt 0, 1, 2. */
    fun candidateName(requestedName: String, attempt: Int): String {
        require(attempt >= 0) { "attempt must not be negative" }
        if (attempt == 0) return requestedName
        val (base, extension) = splitExtension(requestedName)
        return "$base ($attempt)$extension"
    }

    /** First candidate that is not already present (case-insensitively). */
    fun uniqueName(requestedName: String, existingNames: Collection<String>): String {
        val taken = existingNames.mapTo(HashSet()) { it.lowercase() }
        var attempt = 0
        while (true) {
            val candidate = candidateName(requestedName, attempt)
            if (candidate.lowercase() !in taken) return candidate
            attempt++
        }
    }

    private fun splitExtension(fileName: String): Pair<String, String> {
        val lower = fileName.lowercase()
        for (doubleExtension in doubleExtensions) {
            if (lower.endsWith(doubleExtension) && fileName.length > doubleExtension.length) {
                return fileName.dropLast(doubleExtension.length) to
                    fileName.takeLast(doubleExtension.length)
            }
        }
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) {
            fileName.substring(0, dot) to fileName.substring(dot)
        } else {
            fileName to ""
        }
    }

    /**
     * Canonical MIME type for the formats the app saves. The extension wins
     * over a caller-supplied type such as `image/jpg` or a content type with
     * parameters, both of which can leave a Downloads row that pickers do not
     * recognise as an image.
     */
    fun canonicalMimeType(fileName: String, suppliedMimeType: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".zip") -> "application/zip"
            lower.endsWith(".epub") -> "application/epub+zip"
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".fb2") -> "application/x-fictionbook+xml"
            lower.endsWith(".txt") -> "text/plain"
            else -> suppliedMimeType.substringBefore(';').trim().lowercase()
                .takeIf { it.contains('/') && it.none { ch -> ch.isWhitespace() } }
                ?: "application/octet-stream"
        }
    }

    /**
     * If [bytes] are a recognisable image, return the name/MIME pair that
     * matches the actual bytes (canvas re-encoding can, for example, produce
     * PNG data for a cover still labelled GIF). Non-images are returned with
     * a canonical MIME type and their original name.
     */
    fun correctedNameAndMime(
        fileName: String,
        suppliedMimeType: String,
        bytes: ByteArray
    ): Pair<String, String> {
        val image = sniffImage(bytes)
            ?: return fileName to canonicalMimeType(fileName, suppliedMimeType)
        val (extension, mimeType) = image
        val (base, _) = splitExtension(fileName)
        return "$base.$extension" to mimeType
    }

    private fun sniffImage(bytes: ByteArray): Pair<String, String>? {
        fun startsWith(vararg values: Int): Boolean =
            bytes.size >= values.size && values.indices.all { (bytes[it].toInt() and 0xFF) == values[it] }

        return when {
            startsWith(0xFF, 0xD8, 0xFF) -> "jpg" to "image/jpeg"
            startsWith(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "png" to "image/png"
            startsWith(0x47, 0x49, 0x46, 0x38) -> "gif" to "image/gif"
            bytes.size >= 12 &&
                bytes.copyOfRange(0, 4).decodeToString() == "RIFF" &&
                bytes.copyOfRange(8, 12).decodeToString() == "WEBP" -> "webp" to "image/webp"
            else -> null
        }
    }
}
