package org.mewx.wenku8.data.repository

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.mewx.wenku8.data.local.db.Wenku8Database
import org.mewx.wenku8.data.local.db.entity.ChapterContentEntity
import org.mewx.wenku8.data.local.db.entity.ChapterEntity
import org.mewx.wenku8.data.local.db.entity.NovelEntity
import org.mewx.wenku8.data.local.db.entity.VolumeEntity
import org.mewx.wenku8.data.media.WenkuImageValidator
import org.mewx.wenku8.data.remote.parser.WenkuXmlParsers
import org.mewx.wenku8.util.DigestUtils
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.StringReader
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Result returned by [LocalBookImporter] after parsing and persisting a local `.epub` or `.txt`.
 */
sealed interface LocalBookImportResult {
    data class Success(
        val aid: Int,
        val title: String,
        val author: String,
        val volumeCount: Int,
        val chapterCount: Int,
        val imageCount: Int,
        val format: LocalBookFormat,
    ) : LocalBookImportResult

    data class Failure(
        val reason: Reason,
        val detail: String = "",
    ) : LocalBookImportResult {
        enum class Reason {
            UNSUPPORTED_FORMAT,
            FILE_TOO_LARGE,
            EMPTY_CONTENT,
            CORRUPT_ARCHIVE,
            IO_ERROR,
        }
    }
}

enum class LocalBookFormat {
    EPUB,
    TXT,
}

/**
 * Pure Kotlin/Android local `.epub` and `.txt` importer that writes directly into existing
 * Room tables (`novels`, `volumes`, `chapters`, `chapter_contents`) and `filesDir/saves/imgs/` +
 * `filesDir/imgs/` so imported books immediately work with:
 * - Grid / List / 3D Spine Bookshelf
 * - 6-mode Reader engine, Typography Studio, TTS, Search, Bookmarks
 * - Artbook Illustration Lightbox (for EPUB embedded illustrations)
 * - `.wk8backup.zip` backups and Deep Cache Clean
 *
 * Streams `.epub` archives through a temporary file + [ZipFile] on demand and writes cover /
 * illustration files outside SQLite write transactions to keep heap usage low and avoid blocking
 * concurrent Room writes.
 */
class LocalBookImporter(
    private val database: Wenku8Database,
    private val storageRootProvider: () -> File?,
    private val cacheRootProvider: () -> File? = { null },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    companion object {
        const val LOCAL_AID_BASE: Int = 900_000_000
        const val LOCAL_VID_BASE: Int = 900_000_000
        const val LOCAL_CID_BASE: Int = 900_000_000
        const val LOCAL_BOOK_CATEGORY: String = "本地导入"
        const val LOCAL_BOOK_TAG: String = "本地导入"
        const val IMAGE_MARKER: String = "<!--image-->"

        private const val MAX_EPUB_ENTRIES: Int = 20_000
        private const val MAX_EPUB_FILE_BYTES: Long = 256L * 1024L * 1024L
        private const val MAX_EPUB_TOTAL_EXTRACTED_BYTES: Long = 512L * 1024L * 1024L
        private const val MAX_SINGLE_ENTRY_BYTES: Int = 32 * 1024 * 1024
        private const val MAX_TXT_FILE_BYTES: Int = 64 * 1024 * 1024
        private const val TXT_FALLBACK_CHUNK_CHARS: Int = 20_000
        private const val MAX_HEADING_LENGTH: Int = 64
        private const val READ_BUFFER_BYTES: Int = 16 * 1024

        // Serializes local ID allocation + image writes so concurrent imports never collide on
        // aid/vid/cid while keeping all disk I/O outside SQLite write transactions.
        private val importMutex = Mutex()

        fun isLocalAid(aid: Int): Boolean = aid >= LOCAL_AID_BASE

        fun localCoverUrl(aid: Int): String =
            "https://local.wenku8.app/image/900000/$aid/${aid}s.jpg"

        fun localIllustrationUrl(aid: Int, index: Int, ext: String): String =
            "https://local.wenku8.app/local/$aid/$index.$ext"

        private val VOLUME_HEADING_REGEX = Regex(
            pattern = """^(?:第[零〇一二三四五六七八九十百千万0-9]+[卷部集篇册冊]|Volume\s+[0-9]+|Vol\.?\s*[0-9]+)(?:\s+.*|[：:·・—\-].*)?$""",
            option = RegexOption.IGNORE_CASE,
        )

        private val CHAPTER_HEADING_REGEX = Regex(
            pattern = """^(?:第[零〇一二三四五六七八九十百千万0-9]+[章节回话幕节話](?:\s+.*|[：:·・—\-].*)?|(?:序章|楔子|引子|前言|终章|終章|尾声|尾聲|后记|後記|番外|附录|附錄|Prologue|Epilogue|Afterword|Interlude)(?:\s+.*|[：:·・—\-].*)?)$""",
            option = RegexOption.IGNORE_CASE,
        )

        private val HEADING_SENTENCE_ENDINGS = setOf('。', '！', '？', '!', '?', '”', '」', '』', ';', '；')

        private val STRIP_CONTAINER_TAGS_REGEX = Regex(
            pattern = """<(head|script|style|noscript)[^>]*>[\s\S]*?</\1>""",
            option = RegexOption.IGNORE_CASE,
        )

        private val XHTML_TOKEN_REGEX = Regex(
            pattern = """<img\b[^>]*>|<image\b[^>]*>|</?(?:p|div|h[1-6]|li|tr|blockquote|section|article|header|footer|br|hr)\b[^>]*>|<[^>]+>""",
            option = RegexOption.IGNORE_CASE,
        )

        private val SRC_ATTR_REGEX = Regex(
            pattern = """\b(?:src|xlink:href|href)\s*=\s*(?:"([^"]+)"|'([^']+)'|([^\s>]+))""",
            option = RegexOption.IGNORE_CASE,
        )

        private val NUMERIC_ENTITY_REGEX = Regex("""&#(x[0-9a-fA-F]+|\d+);""")

        private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

        private val SUPPORTED_IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "webp", "gif", "avif", "bmp", "heic",
        )

        fun queryDisplayName(contentResolver: ContentResolver, uri: Uri): String? {
            return runCatching {
                contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else {
                        null
                    }
                }
            }.getOrNull() ?: uri.lastPathSegment
        }

        internal fun stripExtension(fileName: String): String {
            val base = fileName.substringAfterLast('/').substringAfterLast('\\').trim()
            val dot = base.lastIndexOf('.')
            return if (dot > 0) base.substring(0, dot).trim() else base
        }

        private val KNOWN_NON_BOOK_EXTENSIONS = setOf(
            "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "iso",
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "rtf", "csv",
            "mobi", "azw", "azw3", "fb2", "djvu", "chm",
            "json", "xml", "html", "htm", "md", "yaml", "yml",
            "mp3", "mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "wav", "flac", "ogg", "m4a",
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "avif", "svg",
            "apk", "aab", "exe", "dll", "so", "bin", "dmg", "msi",
        )

        internal fun resolveFormat(
            fileName: String,
            leadingBytes: ByteArray,
            mimeType: String? = null,
        ): LocalBookFormat? {
            val base = fileName.substringAfterLast('/').substringAfterLast('\\').trim().lowercase(Locale.ROOT)
            val ext = base.substringAfterLast('.', missingDelimiterValue = "")
            val normalizedMime = mimeType?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val hasZipMagic = leadingBytes.size >= 4 &&
                leadingBytes[0] == ZIP_MAGIC[0] &&
                leadingBytes[1] == ZIP_MAGIC[1] &&
                leadingBytes[2] == ZIP_MAGIC[2] &&
                leadingBytes[3] == ZIP_MAGIC[3]

            return when {
                ext == "epub" -> LocalBookFormat.EPUB
                ext == "txt" -> LocalBookFormat.TXT
                ext in KNOWN_NON_BOOK_EXTENSIONS -> null
                normalizedMime == "application/epub+zip" -> LocalBookFormat.EPUB
                normalizedMime == "text/plain" -> LocalBookFormat.TXT
                // Fall back to ZIP magic sniffing when the name has no explicit non-book extension
                // (so extensionless names containing dots like `Re.Zero` still work, while `.zip`
                // / `.docx` / `.wk8backup.zip` report UNSUPPORTED_FORMAT cleanly).
                hasZipMagic -> LocalBookFormat.EPUB
                else -> null
            }
        }

        internal fun extractTitleAndAuthorFromFileName(rawName: String): Pair<String, String> {
            val cleaned = stripExtension(rawName)
                .replace(Regex("""^[《「【\[]\s*([^》」】\]]+)\s*[》」】\]]$"""), "$1")
                .trim()
            if (cleaned.isEmpty()) return "未命名书籍" to ""

            val byMatch = Regex("""^(.+?)\s*(?:[-—–]|作者[:：]?|by\s+)\s*(.+?)$""", RegexOption.IGNORE_CASE)
                .matchEntire(cleaned)
            if (byMatch != null) {
                val title = byMatch.groupValues[1].trim()
                val author = byMatch.groupValues[2].trim()
                if (title.isNotEmpty() && author.isNotEmpty() && author.length <= 32) {
                    return title to author
                }
            }
            return cleaned to ""
        }

        internal fun decodeTextBytes(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            if (bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
            ) {
                return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
            }
            if (bytes.size >= 2 &&
                bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xFE.toByte()
            ) {
                return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
            }
            if (bytes.size >= 2 &&
                bytes[0] == 0xFE.toByte() &&
                bytes[1] == 0xFF.toByte()
            ) {
                return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
            }

            val utf8Decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val utf8Attempt = runCatching {
                utf8Decoder.decode(ByteBuffer.wrap(bytes)).toString()
            }.getOrNull()
            if (utf8Attempt != null) {
                return utf8Attempt
            }

            val gbCharset = runCatching { Charset.forName("GB18030") }
                .getOrElse { StandardCharsets.UTF_8 }
            return String(bytes, gbCharset)
        }

        internal fun parseTxtBook(bytes: ByteArray, fileName: String): ParsedLocalBook {
            val (titleFromName, authorFromName) = extractTitleAndAuthorFromFileName(fileName)
            val normalized = decodeTextBytes(bytes)
                .replace("\r\n", "\n")
                .replace('\r', '\n')
            val rawLines = normalized.split('\n')

            val volumes = mutableListOf<ParsedLocalVolume>()
            var currentVolumeTitle = "正文"
            var currentChapters = mutableListOf<ParsedLocalChapter>()
            var currentChapterTitle: String? = null
            var currentParagraphs = StringBuilder()

            fun flushChapter() {
                val body = currentParagraphs.toString().trim()
                val title = currentChapterTitle?.trim().orEmpty()
                if (body.isNotEmpty() || title.isNotEmpty()) {
                    val effectiveBody = if (body.isEmpty()) title else body
                    val effectiveTitle = if (title.isEmpty()) "第 ${currentChapters.size + 1} 章" else title
                    currentChapters.add(
                        ParsedLocalChapter(
                            title = effectiveTitle,
                            content = "$effectiveTitle\n\n$effectiveBody",
                            imageRefs = emptyList(),
                            isIllustration = false,
                        ),
                    )
                }
                currentParagraphs = StringBuilder()
                currentChapterTitle = null
            }

            fun flushVolume() {
                flushChapter()
                if (currentChapters.isNotEmpty()) {
                    volumes.add(
                        ParsedLocalVolume(
                            title = currentVolumeTitle,
                            chapters = currentChapters,
                        ),
                    )
                    currentChapters = mutableListOf()
                }
            }

            var sawAnyHeading = false
            for (rawLine in rawLines) {
                val line = rawLine.trim().trim('\u3000')
                if (line.isEmpty()) continue

                val isLikelyHeading = line.length <= MAX_HEADING_LENGTH &&
                    line.last() !in HEADING_SENTENCE_ENDINGS

                when {
                    isLikelyHeading && VOLUME_HEADING_REGEX.matches(line) -> {
                        sawAnyHeading = true
                        flushVolume()
                        currentVolumeTitle = line
                    }

                    isLikelyHeading && CHAPTER_HEADING_REGEX.matches(line) -> {
                        sawAnyHeading = true
                        flushChapter()
                        currentChapterTitle = line
                    }

                    else -> {
                        if (currentParagraphs.isNotEmpty()) {
                            currentParagraphs.append("\n\n")
                        }
                        currentParagraphs.append(line)
                    }
                }
            }
            flushVolume()

            val finalVolumes = if (!sawAnyHeading) {
                val joined = rawLines.map { it.trim().trim('\u3000') }
                    .filter { it.isNotEmpty() }
                if (joined.isEmpty()) {
                    emptyList()
                } else {
                    val chunks = mutableListOf<ParsedLocalChapter>()
                    val acc = StringBuilder()
                    for (para in joined) {
                        if (acc.isNotEmpty() && acc.length + para.length > TXT_FALLBACK_CHUNK_CHARS) {
                            val idx = chunks.size + 1
                            val chTitle = "第 $idx 节"
                            chunks.add(
                                ParsedLocalChapter(
                                    title = chTitle,
                                    content = "$chTitle\n\n${acc.toString().trim()}",
                                    imageRefs = emptyList(),
                                    isIllustration = false,
                                ),
                            )
                            acc.setLength(0)
                        }
                        if (acc.isNotEmpty()) acc.append("\n\n")
                        acc.append(para)
                    }
                    if (acc.isNotEmpty()) {
                        val idx = chunks.size + 1
                        val chTitle = if (chunks.isEmpty()) "正文" else "第 $idx 节"
                        chunks.add(
                            ParsedLocalChapter(
                                title = chTitle,
                                content = "$chTitle\n\n${acc.toString().trim()}",
                                imageRefs = emptyList(),
                                isIllustration = false,
                            ),
                        )
                    }
                    listOf(ParsedLocalVolume(title = "正文", chapters = chunks))
                }
            } else {
                volumes
            }

            val firstPreview = finalVolumes.firstOrNull()?.chapters?.firstOrNull()?.content
                ?.substringAfter("\n\n", "")
                ?.take(200)
                ?.replace('\n', ' ')
                ?.trim()
                .orEmpty()

            return ParsedLocalBook(
                title = titleFromName,
                author = authorFromName,
                description = firstPreview,
                coverRef = null,
                volumes = finalVolumes,
                referencedImageRefs = emptyList(),
                format = LocalBookFormat.TXT,
            )
        }

        /**
         * Parses an `.epub` directly from a [File] using [ZipFile] on-demand entry reads so only
         * one chapter or image entry is held in memory at a time.
         */
        internal suspend fun parseEpubFile(
            epubFile: File,
            fileName: String,
            imageSink: (suspend (refPath: String, bytes: ByteArray, isCover: Boolean) -> Unit)? = null,
        ): ParsedLocalBook {
            val fallbackTitle = extractTitleAndAuthorFromFileName(fileName).first
            ZipFile(epubFile).use { zip ->
                val index = indexZipEntriesSafely(zip)
                var totalReadBytes = 0L

                suspend fun readEntryBounded(path: String): ByteArray? {
                    val entry = findZipEntry(index, path) ?: return null
                    zip.getInputStream(entry).use { stream ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(READ_BUFFER_BYTES)
                        var entryRead = 0
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = stream.read(buffer)
                            if (read == -1) break
                            entryRead += read
                            totalReadBytes += read
                            if (entryRead > MAX_SINGLE_ENTRY_BYTES) {
                                throw SecurityException("EPUB entry exceeded $MAX_SINGLE_ENTRY_BYTES bytes: $path")
                            }
                            if (totalReadBytes > MAX_EPUB_TOTAL_EXTRACTED_BYTES) {
                                throw SecurityException("EPUB extracted size exceeded $MAX_EPUB_TOTAL_EXTRACTED_BYTES bytes")
                            }
                            out.write(buffer, 0, read)
                        }
                        return out.toByteArray()
                    }
                }

                val containerXml = readEntryBounded("META-INF/container.xml")
                    ?.let(::decodeTextBytes)
                    ?: throw IllegalArgumentException("Missing META-INF/container.xml")
                val opfPath = parseOpfPath(containerXml)
                    ?: throw IllegalArgumentException("Missing rootfile full-path in container.xml")
                val opfDir = parentDirOf(opfPath)
                val opfBytes = readEntryBounded(opfPath)
                    ?: throw IllegalArgumentException("Missing OPF package at $opfPath")
                val opfDoc = parseXmlSafely(decodeTextBytes(opfBytes))

                val metadata = extractOpfMetadata(opfDoc)
                val manifest = extractOpfManifest(opfDoc, opfDir)
                val spineIds = extractOpfSpine(opfDoc)

                val ncxItem = manifest.values.firstOrNull {
                    it.mediaType.equals("application/x-dtbncx+xml", ignoreCase = true) ||
                        it.path.endsWith(".ncx", ignoreCase = true)
                }
                val navItem = manifest.values.firstOrNull {
                    it.properties.split(' ').any { prop -> prop.equals("nav", ignoreCase = true) }
                }
                val titleByPath = mutableMapOf<String, String>()
                val volumeGroupsFromNcx = mutableListOf<Pair<String, List<String>>>()

                if (ncxItem != null) {
                    val ncxBytes = readEntryBounded(ncxItem.path)
                    if (ncxBytes != null) {
                        parseNcxToc(decodeTextBytes(ncxBytes), parentDirOf(ncxItem.path), titleByPath, volumeGroupsFromNcx)
                    }
                }
                if (titleByPath.isEmpty() && navItem != null) {
                    val navBytes = readEntryBounded(navItem.path)
                    if (navBytes != null) {
                        parseNavToc(decodeTextBytes(navBytes), parentDirOf(navItem.path), titleByPath)
                    }
                }

                val coverManifestItem = manifest.values.firstOrNull {
                    it.properties.split(' ').any { prop -> prop.equals("cover-image", ignoreCase = true) }
                } ?: metadata.coverId?.let { manifest[it] }
                    ?: manifest.values.firstOrNull {
                        it.mediaType.startsWith("image/", ignoreCase = true) &&
                            it.id.contains("cover", ignoreCase = true)
                    }

                var resolvedCoverRef: String? = null
                if (coverManifestItem != null) {
                    val coverBytes = readEntryBounded(coverManifestItem.path)
                    if (coverBytes != null && WenkuImageValidator.hasValidImageStructure(coverBytes)) {
                        resolvedCoverRef = coverManifestItem.path
                        imageSink?.invoke(coverManifestItem.path, coverBytes, true)
                    }
                }

                val extractedImageRefs = LinkedHashSet<String>()
                val spineChaptersByPath = LinkedHashMap<String, ParsedLocalChapter>()
                val orderedSpinePaths = mutableListOf<String>()

                for (idref in spineIds) {
                    currentCoroutineContext().ensureActive()
                    val item = manifest[idref] ?: continue
                    if (!item.mediaType.contains("html", ignoreCase = true) &&
                        !item.mediaType.contains("xml", ignoreCase = true)
                    ) {
                        continue
                    }
                    val xhtmlBytes = readEntryBounded(item.path) ?: continue
                    val xhtml = decodeTextBytes(xhtmlBytes)
                    val chapterDir = parentDirOf(item.path)
                    val blocks = extractXhtmlBlocks(xhtml)

                    val bodyBuilder = StringBuilder()
                    val imageRefs = mutableListOf<String>()
                    var textCharCount = 0

                    for (block in blocks) {
                        when (block) {
                            is XhtmlBlock.Text -> {
                                val line = block.value.trim()
                                if (line.isNotEmpty()) {
                                    if (bodyBuilder.isNotEmpty()) bodyBuilder.append('\n')
                                    bodyBuilder.append(line)
                                    textCharCount += line.length
                                }
                            }

                            is XhtmlBlock.Image -> {
                                val resolvedPath = resolveRelativePath(chapterDir, block.rawSrc)
                                val entry = findZipEntry(index, resolvedPath) ?: continue
                                val ext = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                                if (ext.isNotEmpty() && ext !in SUPPORTED_IMAGE_EXTENSIONS &&
                                    !manifest.values.any { it.path.equals(resolvedPath, ignoreCase = true) && it.mediaType.startsWith("image/", ignoreCase = true) }
                                ) {
                                    continue
                                }
                                if (resolvedPath !in extractedImageRefs) {
                                    val imgBytes = readEntryBounded(resolvedPath) ?: continue
                                    if (!WenkuImageValidator.hasValidImageStructure(imgBytes)) continue
                                    extractedImageRefs.add(resolvedPath)
                                    imageSink?.invoke(resolvedPath, imgBytes, false)
                                    if (resolvedCoverRef == null) {
                                        resolvedCoverRef = resolvedPath
                                        imageSink?.invoke(resolvedPath, imgBytes, true)
                                    }
                                }
                                imageRefs.add(resolvedPath)
                                if (bodyBuilder.isNotEmpty()) bodyBuilder.append('\n')
                                bodyBuilder.append(IMAGE_MARKER).append(resolvedPath).append(IMAGE_MARKER)
                            }
                        }
                    }

                    if (textCharCount == 0 && imageRefs.isEmpty()) continue

                    val resolvedTitle = titleByPath[item.path]
                        ?: extractHtmlTitle(xhtml)
                        ?: "第 ${orderedSpinePaths.size + 1} 章"
                    val isIllusChapter = (imageRefs.isNotEmpty() && textCharCount <= 40) ||
                        ChapterEntity.isIllustrationChapterTitle(resolvedTitle)
                    val content = if (bodyBuilder.isNotEmpty()) {
                        bodyBuilder.toString()
                    } else {
                        resolvedTitle
                    }

                    orderedSpinePaths.add(item.path)
                    spineChaptersByPath[item.path] = ParsedLocalChapter(
                        title = resolvedTitle.trim().ifEmpty { "第 ${orderedSpinePaths.size} 章" },
                        content = content,
                        imageRefs = imageRefs,
                        isIllustration = isIllusChapter,
                    )
                }

                val volumes = if (volumeGroupsFromNcx.any { it.second.size > 1 }) {
                    val consumed = mutableSetOf<String>()
                    val built = mutableListOf<ParsedLocalVolume>()
                    for ((volTitle, paths) in volumeGroupsFromNcx) {
                        val chList = paths.distinct().mapNotNull { path ->
                            if (consumed.add(path)) spineChaptersByPath[path] else null
                        }
                        if (chList.isNotEmpty()) {
                            built.add(ParsedLocalVolume(title = volTitle.ifBlank { "正文" }, chapters = chList))
                        }
                    }
                    val leftover = orderedSpinePaths.filter { it !in consumed }.mapNotNull { spineChaptersByPath[it] }
                    if (leftover.isNotEmpty()) {
                        built.add(ParsedLocalVolume(title = if (built.isEmpty()) "正文" else "其他章节", chapters = leftover))
                    }
                    built
                } else if (orderedSpinePaths.isNotEmpty()) {
                    listOf(
                        ParsedLocalVolume(
                            title = "正文",
                            chapters = orderedSpinePaths.mapNotNull { spineChaptersByPath[it] },
                        ),
                    )
                } else {
                    emptyList()
                }

                return ParsedLocalBook(
                    title = metadata.title?.ifBlank { null } ?: fallbackTitle,
                    author = metadata.author.orEmpty(),
                    description = metadata.description?.let { stripTagsSimple(it).trim() }.orEmpty(),
                    coverRef = resolvedCoverRef,
                    volumes = volumes,
                    referencedImageRefs = extractedImageRefs.toList(),
                    format = LocalBookFormat.EPUB,
                )
            }
        }

        private fun indexZipEntriesSafely(zip: ZipFile): ZipEntryIndex {
            val exact = LinkedHashMap<String, ZipEntry>()
            val lower = LinkedHashMap<String, ZipEntry>()
            var count = 0
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                count += 1
                if (count > MAX_EPUB_ENTRIES) {
                    throw SecurityException("EPUB contains too many entries (>$MAX_EPUB_ENTRIES)")
                }
                if (entry.isDirectory) continue
                val normalized = normalizeArchivePath(entry.name)
                if (normalized.isEmpty()) continue
                exact[normalized] = entry
                lower.putIfAbsent(normalized.lowercase(Locale.ROOT), entry)
            }
            return ZipEntryIndex(exact, lower)
        }

        private fun findZipEntry(index: ZipEntryIndex, path: String): ZipEntry? {
            val normalized = normalizeArchivePath(path)
            return index.exact[normalized] ?: index.lower[normalized.lowercase(Locale.ROOT)]
        }

        private fun normalizeArchivePath(rawPath: String): String {
            val cleaned = rawPath.substringBefore('#').substringBefore('?')
                .replace('\\', '/')
                .trimStart('/')
            if (cleaned.isEmpty()) return ""
            val parts = mutableListOf<String>()
            for (seg in cleaned.split('/')) {
                when (seg) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                    else -> parts.add(seg)
                }
            }
            return parts.joinToString("/")
        }

        private fun parentDirOf(path: String): String {
            val idx = path.lastIndexOf('/')
            return if (idx >= 0) path.substring(0, idx) else ""
        }

        private fun resolveRelativePath(baseDir: String, rawHref: String): String {
            val stripped = rawHref.substringBefore('#').substringBefore('?').trim()
            val decoded = runCatching { URLDecoder.decode(stripped, "UTF-8") }.getOrDefault(stripped)
            val combined = if (decoded.startsWith('/') || baseDir.isEmpty()) {
                decoded
            } else {
                "$baseDir/$decoded"
            }
            return normalizeArchivePath(combined)
        }

        private fun parseXmlSafely(xml: String): Document {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
                runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            }
            val builder = factory.newDocumentBuilder()
            builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
            return builder.parse(InputSource(StringReader(xml.removePrefix("\uFEFF"))))
        }

        private fun parseOpfPath(containerXml: String): String? {
            val doc = runCatching { parseXmlSafely(containerXml) }.getOrNull()
            if (doc != null) {
                val rootFiles = doc.getElementsByTagNameNS("*", "rootfile")
                for (i in 0 until rootFiles.length) {
                    val el = rootFiles.item(i) as? Element ?: continue
                    val fullPath = el.getAttribute("full-path").trim()
                    if (fullPath.isNotEmpty()) return normalizeArchivePath(fullPath)
                }
            }
            return Regex("""full-path\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(containerXml)
                ?.groupValues?.getOrNull(1)
                ?.let(::normalizeArchivePath)
        }

        private fun extractOpfMetadata(doc: Document): OpfMetadata {
            fun firstText(localName: String): String? {
                val nodes = doc.getElementsByTagNameNS("*", localName)
                for (i in 0 until nodes.length) {
                    val text = nodes.item(i).textContent?.trim()
                    if (!text.isNullOrEmpty()) return text
                }
                return null
            }

            var coverId: String? = null
            val metas = doc.getElementsByTagNameNS("*", "meta")
            for (i in 0 until metas.length) {
                val el = metas.item(i) as? Element ?: continue
                if (el.getAttribute("name").equals("cover", ignoreCase = true)) {
                    coverId = el.getAttribute("content").trim().takeIf { it.isNotEmpty() }
                    if (coverId != null) break
                }
            }

            return OpfMetadata(
                title = firstText("title"),
                author = firstText("creator"),
                description = firstText("description"),
                coverId = coverId,
            )
        }

        private fun extractOpfManifest(doc: Document, opfDir: String): Map<String, ManifestItem> {
            val map = LinkedHashMap<String, ManifestItem>()
            val items = doc.getElementsByTagNameNS("*", "item")
            for (i in 0 until items.length) {
                val el = items.item(i) as? Element ?: continue
                val id = el.getAttribute("id").trim()
                val href = el.getAttribute("href").trim()
                if (id.isEmpty() || href.isEmpty()) continue
                map[id] = ManifestItem(
                    id = id,
                    path = resolveRelativePath(opfDir, href),
                    mediaType = el.getAttribute("media-type").trim(),
                    properties = el.getAttribute("properties").trim(),
                )
            }
            return map
        }

        private fun extractOpfSpine(doc: Document): List<String> {
            val ids = mutableListOf<String>()
            val refs = doc.getElementsByTagNameNS("*", "itemref")
            for (i in 0 until refs.length) {
                val el = refs.item(i) as? Element ?: continue
                val idref = el.getAttribute("idref").trim()
                if (idref.isNotEmpty()) ids.add(idref)
            }
            return ids
        }

        private fun parseNcxToc(
            ncxXml: String,
            ncxDir: String,
            titleByPath: MutableMap<String, String>,
            volumeGroups: MutableList<Pair<String, List<String>>>,
        ) {
            val doc = runCatching { parseXmlSafely(ncxXml) }.getOrNull() ?: return
            val navMaps = doc.getElementsByTagNameNS("*", "navMap")
            if (navMaps.length == 0) return
            val navMap = navMaps.item(0)

            fun childElements(parent: Node, localName: String): List<Element> {
                val out = mutableListOf<Element>()
                val children = parent.childNodes
                for (i in 0 until children.length) {
                    val node = children.item(i)
                    if (node is Element && (node.localName ?: node.tagName.substringAfter(':')) == localName) {
                        out.add(node)
                    }
                }
                return out
            }

            fun navPointTitle(np: Element): String {
                val label = childElements(np, "navLabel").firstOrNull() ?: return ""
                return childElements(label, "text").firstOrNull()?.textContent?.trim().orEmpty()
            }

            fun navPointSrc(np: Element): String? {
                val content = childElements(np, "content").firstOrNull() ?: return null
                val rawSrc = content.getAttribute("src").trim()
                if (rawSrc.isEmpty()) return null
                return resolveRelativePath(ncxDir, rawSrc)
            }

            fun collectAllSrcs(np: Element, out: MutableList<String>) {
                navPointSrc(np)?.let { src ->
                    out.add(src)
                    val title = navPointTitle(np)
                    if (title.isNotEmpty() && !titleByPath.containsKey(src)) {
                        titleByPath[src] = title
                    }
                }
                for (child in childElements(np, "navPoint")) {
                    collectAllSrcs(child, out)
                }
            }

            for (topPoint in childElements(navMap, "navPoint")) {
                val topTitle = navPointTitle(topPoint)
                val nested = childElements(topPoint, "navPoint")
                if (nested.isNotEmpty()) {
                    val srcs = mutableListOf<String>()
                    collectAllSrcs(topPoint, srcs)
                    if (srcs.isNotEmpty()) {
                        volumeGroups.add(topTitle to srcs)
                    }
                } else {
                    val src = navPointSrc(topPoint)
                    if (src != null) {
                        if (topTitle.isNotEmpty() && !titleByPath.containsKey(src)) {
                            titleByPath[src] = topTitle
                        }
                        volumeGroups.add("正文" to listOf(src))
                    }
                }
            }
        }

        private fun parseNavToc(
            navXhtml: String,
            navDir: String,
            titleByPath: MutableMap<String, String>,
        ) {
            val anchorRegex = Regex("""<a\b[^>]*href\s*=\s*["']([^"']+)["'][^>]*>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
            for (m in anchorRegex.findAll(navXhtml)) {
                val rawHref = m.groupValues[1].trim()
                if (rawHref.isEmpty() || rawHref.startsWith('#')) continue
                val title = stripTagsSimple(m.groupValues[2]).trim()
                if (title.isEmpty()) continue
                val path = resolveRelativePath(navDir, rawHref)
                titleByPath.putIfAbsent(path, title)
            }
        }

        private fun extractHtmlTitle(xhtml: String): String? {
            val hMatch = Regex("""<h[12]\b[^>]*>([\s\S]*?)</h[12]>""", RegexOption.IGNORE_CASE).find(xhtml)
            val fromHeading = hMatch?.groupValues?.getOrNull(1)?.let(::stripTagsSimple)?.trim()
            if (!fromHeading.isNullOrEmpty()) return fromHeading
            val tMatch = Regex("""<title\b[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE).find(xhtml)
            return tMatch?.groupValues?.getOrNull(1)?.let(::stripTagsSimple)?.trim()?.takeIf { it.isNotEmpty() }
        }

        internal fun extractXhtmlBlocks(rawXhtml: String): List<XhtmlBlock> {
            val bodyStart = Regex("""<body\b[^>]*>""", RegexOption.IGNORE_CASE).find(rawXhtml)
            val bodyEnd = Regex("""</body>""", RegexOption.IGNORE_CASE).find(rawXhtml)
            val slice = when {
                bodyStart != null && bodyEnd != null && bodyEnd.range.first > bodyStart.range.last ->
                    rawXhtml.substring(bodyStart.range.last + 1, bodyEnd.range.first)
                bodyStart != null ->
                    rawXhtml.substring(bodyStart.range.last + 1)
                else ->
                    rawXhtml
            }
            val cleaned = STRIP_CONTAINER_TAGS_REGEX.replace(slice, "")
            val blocks = mutableListOf<XhtmlBlock>()
            val currentText = StringBuilder()

            fun flushText() {
                val decoded = decodeHtmlEntities(currentText.toString())
                    .replace('\u00A0', ' ')
                    .replace(Regex("""[ \t]+"""), " ")
                    .trim()
                if (decoded.isNotEmpty()) {
                    blocks.add(XhtmlBlock.Text(decoded))
                }
                currentText.setLength(0)
            }

            var cursor = 0
            for (match in XHTML_TOKEN_REGEX.findAll(cleaned)) {
                if (match.range.first > cursor) {
                    currentText.append(cleaned.substring(cursor, match.range.first))
                }
                val token = match.value
                val lower = token.lowercase(Locale.ROOT)
                when {
                    lower.startsWith("<img") || lower.startsWith("<image") -> {
                        val srcMatch = SRC_ATTR_REGEX.find(token)
                        val src = srcMatch?.let {
                            it.groupValues[1].ifEmpty { it.groupValues[2].ifEmpty { it.groupValues[3] } }
                        }?.trim().orEmpty()
                        if (src.isNotEmpty() && !src.startsWith("data:", ignoreCase = true)) {
                            flushText()
                            blocks.add(XhtmlBlock.Image(decodeHtmlEntities(src)))
                        }
                    }

                    lower.startsWith("<br") ||
                        lower.startsWith("<hr") ||
                        lower.startsWith("</p") ||
                        lower.startsWith("<p ") ||
                        lower.startsWith("<p>") ||
                        lower.startsWith("</div") ||
                        lower.startsWith("<div") ||
                        lower.startsWith("</h") ||
                        lower.startsWith("<h") ||
                        lower.startsWith("</li") ||
                        lower.startsWith("<li") ||
                        lower.startsWith("</tr") ||
                        lower.startsWith("<tr") ||
                        lower.startsWith("</blockquote") ||
                        lower.startsWith("<blockquote") ||
                        lower.startsWith("</section") ||
                        lower.startsWith("<section") ||
                        lower.startsWith("</article") ||
                        lower.startsWith("<article") ||
                        lower.startsWith("</header") ||
                        lower.startsWith("<header") ||
                        lower.startsWith("</footer") ||
                        lower.startsWith("<footer") -> {
                        flushText()
                    }
                }
                cursor = match.range.last + 1
            }
            if (cursor < cleaned.length) {
                currentText.append(cleaned.substring(cursor))
            }
            flushText()
            return blocks
        }

        private fun stripTagsSimple(html: String): String {
            return decodeHtmlEntities(html.replace(Regex("""<[^>]+>"""), ""))
                .replace('\u00A0', ' ')
                .replace(Regex("""\s+"""), " ")
        }

        private fun decodeHtmlEntities(input: String): String {
            if (!input.contains('&')) return input
            var s = input
                .replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&ldquo;", "“")
                .replace("&rdquo;", "”")
                .replace("&lsquo;", "‘")
                .replace("&rsquo;", "’")
                .replace("&hellip;", "…")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–")
                .replace("&copy;", "©")
            s = NUMERIC_ENTITY_REGEX.replace(s) { m ->
                val raw = m.groupValues[1]
                val codePoint = if (raw.startsWith("x", ignoreCase = true)) {
                    raw.substring(1).toIntOrNull(16)
                } else {
                    raw.toIntOrNull(10)
                }
                if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                    String(Character.toChars(codePoint))
                } else {
                    m.value
                }
            }
            return s.replace("&amp;", "&")
        }

        private fun imageExtensionFor(path: String, bytes: ByteArray): String {
            val ext = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return when {
                ext == "png" -> "png"
                ext == "webp" -> "webp"
                ext == "gif" -> "gif"
                ext == "avif" -> "avif"
                ext == "bmp" -> "bmp"
                ext == "heic" -> "heic"
                ext == "jpg" || ext == "jpeg" -> "jpg"
                bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> "png"
                bytes.size >= 4 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() -> "gif"
                bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[8] == 'W'.code.toByte() -> "webp"
                else -> "jpg"
            }
        }
    }

    private data class ZipEntryIndex(
        val exact: Map<String, ZipEntry>,
        val lower: Map<String, ZipEntry>,
    )

    internal sealed interface XhtmlBlock {
        data class Text(val value: String) : XhtmlBlock
        data class Image(val rawSrc: String) : XhtmlBlock
    }

    private data class OpfMetadata(
        val title: String?,
        val author: String?,
        val description: String?,
        val coverId: String?,
    )

    private data class ManifestItem(
        val id: String,
        val path: String,
        val mediaType: String,
        val properties: String,
    )

    internal data class ParsedLocalChapter(
        val title: String,
        val content: String,
        val imageRefs: List<String>,
        val isIllustration: Boolean,
    )

    internal data class ParsedLocalVolume(
        val title: String,
        val chapters: List<ParsedLocalChapter>,
    )

    internal data class ParsedLocalBook(
        val title: String,
        val author: String,
        val description: String,
        val coverRef: String?,
        val volumes: List<ParsedLocalVolume>,
        val referencedImageRefs: List<String>,
        val format: LocalBookFormat,
    )

    suspend fun importFromUri(
        contentResolver: ContentResolver,
        uri: Uri,
    ): LocalBookImportResult = withContext(ioDispatcher) {
        val displayName = queryDisplayName(contentResolver, uri).orEmpty().ifBlank { "local_book" }
        val mimeType = runCatching { contentResolver.getType(uri) }.getOrNull()?.trim()?.lowercase(Locale.ROOT)
        val baseLower = displayName.substringAfterLast('/').substringAfterLast('\\').trim().lowercase(Locale.ROOT)
        val ext = baseLower.substringAfterLast('.', missingDelimiterValue = "")
        if (ext in KNOWN_NON_BOOK_EXTENSIONS) {
            return@withContext LocalBookImportResult.Failure(
                LocalBookImportResult.Failure.Reason.UNSUPPORTED_FORMAT,
                displayName,
            )
        }
        var tempFile: File? = null
        try {
            val stream = contentResolver.openInputStream(uri)
                ?: return@withContext LocalBookImportResult.Failure(
                    LocalBookImportResult.Failure.Reason.IO_ERROR,
                    "Unable to open selected document",
                )
            val copied = stream.use { copyStreamToTempFileBounded(it, MAX_EPUB_FILE_BYTES) }
            tempFile = copied.first
            val fileSize = copied.second
            if (fileSize <= 0L) {
                return@withContext LocalBookImportResult.Failure(
                    LocalBookImportResult.Failure.Reason.EMPTY_CONTENT,
                    "File is empty",
                )
            }
            val leading = readLeadingBytes(tempFile, 4)
            val format = resolveFormat(displayName, leading, mimeType)
                ?: return@withContext LocalBookImportResult.Failure(
                    LocalBookImportResult.Failure.Reason.UNSUPPORTED_FORMAT,
                    displayName,
                )

            when (format) {
                LocalBookFormat.TXT -> {
                    if (fileSize > MAX_TXT_FILE_BYTES) {
                        return@withContext LocalBookImportResult.Failure(
                            LocalBookImportResult.Failure.Reason.FILE_TOO_LARGE,
                            "TXT exceeded $MAX_TXT_FILE_BYTES bytes",
                        )
                    }
                    importTxtFile(tempFile, displayName)
                }

                LocalBookFormat.EPUB -> importEpubFile(tempFile, displayName)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (tooLarge: FileTooLargeException) {
            LocalBookImportResult.Failure(
                LocalBookImportResult.Failure.Reason.FILE_TOO_LARGE,
                tooLarge.message.orEmpty(),
            )
        } catch (t: Throwable) {
            LocalBookImportResult.Failure(
                LocalBookImportResult.Failure.Reason.IO_ERROR,
                t.message.orEmpty(),
            )
        } finally {
            tempFile?.let { runCatching { it.delete() } }
        }
    }

    suspend fun importFromBytes(
        bytes: ByteArray,
        fileName: String,
    ): LocalBookImportResult = withContext(ioDispatcher) {
        if (bytes.isEmpty()) {
            return@withContext LocalBookImportResult.Failure(
                LocalBookImportResult.Failure.Reason.EMPTY_CONTENT,
                "File is empty",
            )
        }
        val format = resolveFormat(fileName, bytes)
            ?: return@withContext LocalBookImportResult.Failure(
                LocalBookImportResult.Failure.Reason.UNSUPPORTED_FORMAT,
                fileName,
            )

        when (format) {
            LocalBookFormat.TXT -> {
                if (bytes.size > MAX_TXT_FILE_BYTES) {
                    return@withContext LocalBookImportResult.Failure(
                        LocalBookImportResult.Failure.Reason.FILE_TOO_LARGE,
                        "TXT exceeded $MAX_TXT_FILE_BYTES bytes",
                    )
                }
                val parsed = try {
                    parseTxtBook(bytes, fileName)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (t: Throwable) {
                    return@withContext LocalBookImportResult.Failure(
                        LocalBookImportResult.Failure.Reason.CORRUPT_ARCHIVE,
                        t.message.orEmpty(),
                    )
                }
                importMutex.withLock {
                    persistParsedBookOutsideLock(parsed, emptyMap(), emptyList())
                }
            }

            LocalBookFormat.EPUB -> {
                var tempFile: File? = null
                try {
                    val file = createTempImportFile()
                    tempFile = file
                    file.writeBytes(bytes)
                    importEpubFile(file, fileName)
                } finally {
                    tempFile?.let { runCatching { it.delete() } }
                }
            }
        }
    }

    private suspend fun importTxtFile(file: File, fileName: String): LocalBookImportResult {
        val parsed = try {
            parseTxtBook(file.readBytes(), fileName)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            return LocalBookImportResult.Failure(
                LocalBookImportResult.Failure.Reason.CORRUPT_ARCHIVE,
                t.message.orEmpty(),
            )
        }
        if (parsed.volumes.isEmpty() || parsed.volumes.all { it.chapters.isEmpty() }) {
            return LocalBookImportResult.Failure(
                LocalBookImportResult.Failure.Reason.EMPTY_CONTENT,
                "No readable chapters found",
            )
        }
        return importMutex.withLock {
            persistParsedBookOutsideLock(parsed, emptyMap(), emptyList())
        }
    }

    private suspend fun importEpubFile(epubFile: File, fileName: String): LocalBookImportResult {
        return importMutex.withLock {
            val filesDir = storageRootProvider()
            val aid = database.novelDao().getMaxAidAtLeast(LOCAL_AID_BASE) + 1
            val writtenFiles = mutableListOf<File>()
            val imageUrlByRef = LinkedHashMap<String, String>()
            var nextImgIndex = 1

            val parsed = try {
                parseEpubFile(
                    epubFile = epubFile,
                    fileName = fileName,
                    imageSink = { refPath, imgBytes, isCover ->
                        if (filesDir != null) {
                            if (isCover) {
                                val coverFile = File(File(filesDir, "imgs").apply { mkdirs() }, "$aid.jpg")
                                coverFile.writeBytes(imgBytes)
                                writtenFiles.add(coverFile)
                            } else {
                                val savesImgsDir = File(filesDir, "saves/imgs").apply { mkdirs() }
                                val ext = imageExtensionFor(refPath, imgBytes)
                                val syntheticUrl = localIllustrationUrl(aid, nextImgIndex++, ext)
                                val legacyName = WenkuXmlParsers.generateLegacyImageFileName(syntheticUrl)
                                val imgFile = File(savesImgsDir, legacyName)
                                imgFile.writeBytes(imgBytes)
                                writtenFiles.add(imgFile)
                                imageUrlByRef[refPath] = syntheticUrl
                            }
                        }
                    },
                )
            } catch (cancelled: CancellationException) {
                writtenFiles.forEach { runCatching { it.delete() } }
                throw cancelled
            } catch (t: Throwable) {
                writtenFiles.forEach { runCatching { it.delete() } }
                return@withLock LocalBookImportResult.Failure(
                    LocalBookImportResult.Failure.Reason.CORRUPT_ARCHIVE,
                    t.message.orEmpty(),
                )
            }

            if (parsed.volumes.isEmpty() || parsed.volumes.all { it.chapters.isEmpty() }) {
                writtenFiles.forEach { runCatching { it.delete() } }
                return@withLock LocalBookImportResult.Failure(
                    LocalBookImportResult.Failure.Reason.EMPTY_CONTENT,
                    "No readable chapters found",
                )
            }

            persistParsedBookOutsideLock(
                parsed = parsed,
                imageUrlByRef = imageUrlByRef,
                writtenFiles = writtenFiles,
                preallocatedAid = aid,
            )
        }
    }

    private suspend fun persistParsedBookOutsideLock(
        parsed: ParsedLocalBook,
        imageUrlByRef: Map<String, String>,
        writtenFiles: List<File>,
        preallocatedAid: Int? = null,
    ): LocalBookImportResult {
        val nowMs = wallClockMs()
        return try {
            // Only lightweight Room inserts execute inside the WAL write transaction; all image
            // file writes have already completed above.
            database.withTransaction {
                val aid = preallocatedAid ?: (database.novelDao().getMaxAidAtLeast(LOCAL_AID_BASE) + 1)
                var nextVid = database.tocDao().getMaxVidAtLeast(LOCAL_VID_BASE) + 1
                var nextCid = database.tocDao().getMaxCidAtLeast(LOCAL_CID_BASE) + 1
                val minSortOrder = database.novelDao().getMinBookshelfSortOrder()

                val volumeEntities = mutableListOf<VolumeEntity>()
                val chapterEntities = mutableListOf<ChapterEntity>()
                val contentEntities = mutableListOf<ChapterContentEntity>()
                var totalChars = 0

                parsed.volumes.forEachIndexed { volIndex, volume ->
                    val vid = nextVid++
                    volumeEntities.add(
                        VolumeEntity(
                            vid = vid,
                            aid = aid,
                            volumeOrder = volIndex,
                            volumeTitle = volume.title,
                        ),
                    )
                    volume.chapters.forEachIndexed { chIndex, chapter ->
                        val cid = nextCid++
                        var rewrittenContent = chapter.content
                        val resolvedImageUrls = mutableListOf<String>()
                        for (refPath in chapter.imageRefs) {
                            val syntheticUrl = imageUrlByRef[refPath]
                            if (syntheticUrl != null) {
                                rewrittenContent = rewrittenContent.replace(
                                    "$IMAGE_MARKER$refPath$IMAGE_MARKER",
                                    "$IMAGE_MARKER$syntheticUrl$IMAGE_MARKER",
                                )
                                resolvedImageUrls.add(syntheticUrl)
                            } else {
                                rewrittenContent = rewrittenContent.replace(
                                    "$IMAGE_MARKER$refPath$IMAGE_MARKER",
                                    "",
                                )
                            }
                        }
                        val finalContent = rewrittenContent.trim().ifEmpty { chapter.title }
                        val contentBytes = finalContent.toByteArray(StandardCharsets.UTF_8)
                        val distinctUrls = resolvedImageUrls.distinct()
                        val imageUrlsJson = if (distinctUrls.isEmpty()) {
                            "[]"
                        } else {
                            JSONArray(distinctUrls).toString()
                        }
                        totalChars += finalContent.length

                        chapterEntities.add(
                            ChapterEntity(
                                cid = cid,
                                vid = vid,
                                aid = aid,
                                chapterOrder = chIndex,
                                chapterTitle = chapter.title,
                                isIllustrationChapter = chapter.isIllustration,
                            ),
                        )
                        contentEntities.add(
                            ChapterContentEntity(
                                cid = cid,
                                aid = aid,
                                contentLang = "SC",
                                contentText = finalContent,
                                byteLength = contentBytes.size,
                                imageUrlsJson = imageUrlsJson,
                                imageCount = distinctUrls.size,
                                sha256Checksum = DigestUtils.sha256Hex(finalContent),
                                downloadedAtMs = nowMs,
                            ),
                        )
                    }
                }

                val lastChapter = chapterEntities.last()
                val novelEntity = NovelEntity(
                    aid = aid,
                    contentLang = "SC",
                    tocVersion = 1L,
                    tocSha256 = DigestUtils.sha256Hex(
                        chapterEntities.joinToString(",") { "${it.cid}:${it.chapterTitle}" },
                    ),
                    metaSyncedAtMs = nowMs,
                    title = parsed.title,
                    author = parsed.author,
                    bookStatus = "已完结",
                    pressId = LOCAL_BOOK_CATEGORY,
                    bookLength = totalChars,
                    lastUpdate = "",
                    latestSectionCid = lastChapter.cid,
                    latestSectionName = lastChapter.chapterTitle,
                    tagsCsv = LOCAL_BOOK_TAG,
                    introShort = parsed.description.take(120),
                    fullIntro = parsed.description,
                    inBookshelf = true,
                    shelfCategory = LOCAL_BOOK_CATEGORY,
                    cloudSynced = false,
                    hasUnreadUpdate = false,
                    shelfSortOrder = minSortOrder - 1,
                    lastAccessedMs = nowMs,
                )

                database.novelDao().upsertNovel(novelEntity)
                database.tocDao().upsertVolumes(volumeEntities)
                database.tocDao().upsertChapters(chapterEntities)
                database.chapterContentDao().upsertChapterContents(contentEntities)

                LocalBookImportResult.Success(
                    aid = aid,
                    title = parsed.title,
                    author = parsed.author,
                    volumeCount = volumeEntities.size,
                    chapterCount = chapterEntities.size,
                    imageCount = imageUrlByRef.size,
                    format = parsed.format,
                )
            }
        } catch (cancelled: CancellationException) {
            writtenFiles.forEach { runCatching { it.delete() } }
            throw cancelled
        } catch (t: Throwable) {
            writtenFiles.forEach { runCatching { it.delete() } }
            LocalBookImportResult.Failure(
                LocalBookImportResult.Failure.Reason.IO_ERROR,
                t.message.orEmpty(),
            )
        }
    }

    private fun createTempImportFile(): File {
        val dir = cacheRootProvider()?.takeIf { it.isDirectory || it.mkdirs() }
        return if (dir != null) {
            File.createTempFile("wk8_local_import_", ".tmp", dir)
        } else {
            File.createTempFile("wk8_local_import_", ".tmp")
        }
    }

    private suspend fun copyStreamToTempFileBounded(
        stream: InputStream,
        maxBytes: Long,
    ): Pair<File, Long> {
        val tempFile = createTempImportFile()
        var total = 0L
        try {
            tempFile.outputStream().use { out ->
                val buffer = ByteArray(READ_BUFFER_BYTES)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = stream.read(buffer)
                    if (read == -1) break
                    total += read
                    if (total > maxBytes) {
                        throw FileTooLargeException("File exceeded maximum size ($maxBytes bytes)")
                    }
                    out.write(buffer, 0, read)
                }
            }
            return tempFile to total
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            throw t
        }
    }

    private fun readLeadingBytes(file: File, count: Int): ByteArray {
        return file.inputStream().use { input ->
            val buf = ByteArray(count)
            val read = input.read(buf)
            if (read <= 0) ByteArray(0) else buf.copyOf(read)
        }
    }

    private class FileTooLargeException(message: String) : RuntimeException(message)
}
