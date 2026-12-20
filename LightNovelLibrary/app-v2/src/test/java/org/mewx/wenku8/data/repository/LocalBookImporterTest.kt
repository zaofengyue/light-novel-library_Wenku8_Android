package org.mewx.wenku8.data.repository

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalBookImporterTest {

    private val zipMagic = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    @Test
    fun resolveFormat_acceptsEpubTxtAndExtensionlessZipOnly() {
        assertEquals(LocalBookFormat.EPUB, LocalBookImporter.resolveFormat("book.epub", zipMagic))
        assertEquals(LocalBookFormat.EPUB, LocalBookImporter.resolveFormat("BOOK.EPUB", ByteArray(0)))
        assertEquals(LocalBookFormat.TXT, LocalBookImporter.resolveFormat("novel.txt", "hello".toByteArray()))
        assertEquals(LocalBookFormat.EPUB, LocalBookImporter.resolveFormat("local_book", zipMagic))
        assertEquals(LocalBookFormat.EPUB, LocalBookImporter.resolveFormat("Re.Zero", zipMagic))
        assertEquals(LocalBookFormat.TXT, LocalBookImporter.resolveFormat("Re.Zero", ByteArray(0), mimeType = "text/plain"))

        assertNull(LocalBookImporter.resolveFormat("archive.zip", zipMagic))
        assertNull(LocalBookImporter.resolveFormat("document.docx", zipMagic))
        assertNull(LocalBookImporter.resolveFormat("backup.wk8backup.zip", zipMagic))
        assertNull(LocalBookImporter.resolveFormat("notes.pdf", "%PDF".toByteArray()))
    }

    @Test
    fun extractTitleAndAuthorFromFileName_parsesCommonFormats() {
        assertEquals("刀剑神域" to "川原砾", LocalBookImporter.extractTitleAndAuthorFromFileName("刀剑神域 - 川原砾.txt"))
        assertEquals("狼与香辛料" to "", LocalBookImporter.extractTitleAndAuthorFromFileName("《狼与香辛料》.epub"))
        assertEquals("Re:Zero" to "长月达平", LocalBookImporter.extractTitleAndAuthorFromFileName("Re:Zero 作者：长月达平.txt"))
    }

    @Test
    fun decodeTextBytes_supportsUtf8BomAndGb18030() {
        val sample = "第一章 旅途开始\n你好，轻小说！"
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            sample.toByteArray(StandardCharsets.UTF_8)
        assertEquals(sample, LocalBookImporter.decodeTextBytes(utf8Bom))

        val gbBytes = sample.toByteArray(Charset.forName("GB18030"))
        assertEquals(sample, LocalBookImporter.decodeTextBytes(gbBytes))
    }

    @Test
    fun parseTxtBook_splitsVolumesAndChaptersAndFallsBackWithoutHeadings() {
        val txt = """
            第一卷 邂逅
            序章 雪夜
            这是一个雪夜。
            第一章 城镇
            他们来到了城镇。
            第二卷 离别
            终章 黎明
            黎明到来了。
        """.trimIndent()
        val parsed = LocalBookImporter.parseTxtBook(txt.toByteArray(StandardCharsets.UTF_8), "雪夜 - 作者A.txt")
        assertEquals("雪夜", parsed.title)
        assertEquals("作者A", parsed.author)
        assertEquals(2, parsed.volumes.size)
        assertEquals("第一卷 邂逅", parsed.volumes[0].title)
        assertEquals(2, parsed.volumes[0].chapters.size)
        assertEquals("序章 雪夜", parsed.volumes[0].chapters[0].title)
        assertEquals("第二卷 离别", parsed.volumes[1].title)
        assertEquals(1, parsed.volumes[1].chapters.size)

        val plainTxt = "这是一段没有章节标题的纯文本。\n第二段内容。".toByteArray(StandardCharsets.UTF_8)
        val fallback = LocalBookImporter.parseTxtBook(plainTxt, "随笔.txt")
        assertEquals(1, fallback.volumes.size)
        assertEquals(1, fallback.volumes[0].chapters.size)
        assertTrue(fallback.volumes[0].chapters[0].content.contains("没有章节标题"))
    }

    @Test
    fun extractXhtmlBlocks_extractsTextImagesAndAllBlockBoundaries() {
        val xhtml = """
            <html>
              <head><title>测试</title><style>.a{color:red}</style></head>
              <body>
                <script>alert("x")</script>
                <header>页眉</header>
                <section><h1>第一章</h1><blockquote>引用段落</blockquote></section>
                <article><p>你好&nbsp;&amp;&nbsp;世界！</p><table><tr><td>单元格</td></tr></table></article>
                <p><img src="../Images/illus1.png" alt="illus"/></p>
                <footer>页脚</footer>
              </body>
            </html>
        """.trimIndent()
        val blocks = LocalBookImporter.extractXhtmlBlocks(xhtml)
        assertEquals(
            listOf(
                LocalBookImporter.XhtmlBlock.Text("页眉"),
                LocalBookImporter.XhtmlBlock.Text("第一章"),
                LocalBookImporter.XhtmlBlock.Text("引用段落"),
                LocalBookImporter.XhtmlBlock.Text("你好 & 世界！"),
                LocalBookImporter.XhtmlBlock.Text("单元格"),
                LocalBookImporter.XhtmlBlock.Image("../Images/illus1.png"),
                LocalBookImporter.XhtmlBlock.Text("页脚"),
            ),
            blocks,
        )
    }

    @Test
    fun parseEpubFile_supportsCaseInsensitiveContainerNestedVolumesCoverAndEmbeddedImages() = runTest {
        val tinyPng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x02, 0x00, 0x00, 0x00, 0x90.toByte(), 0x77, 0x53, 0xDE.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
            0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
        val tempEpub = File.createTempFile("wk8_test_", ".epub")
        try {
            writeZipFile(
                tempEpub,
                mapOf(
                    "mimetype" to "application/epub+zip".toByteArray(StandardCharsets.US_ASCII),
                    // Deliberately mixed-case container path to verify case-insensitive lookup.
                    "meta-inf/CONTAINER.XML" to """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                          <rootfiles>
                            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                          </rootfiles>
                        </container>
                    """.trimIndent().toByteArray(StandardCharsets.UTF_8),
                    "OEBPS/content.opf" to """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                            <dc:title>测试轻小说</dc:title>
                            <dc:creator>测试作者</dc:creator>
                            <dc:description>一段简介</dc:description>
                            <meta name="cover" content="cover-img"/>
                          </metadata>
                          <manifest>
                            <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                            <item id="cover-img" href="Images/cover.png" media-type="image/png" properties="cover-image"/>
                            <item id="illus1" href="Images/illus1.png" media-type="image/png"/>
                            <item id="ch1" href="Text/ch1.xhtml" media-type="application/xhtml+xml"/>
                            <item id="ch2" href="Text/ch2.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine toc="ncx">
                            <itemref idref="ch1"/>
                            <itemref idref="ch2"/>
                          </spine>
                        </package>
                    """.trimIndent().toByteArray(StandardCharsets.UTF_8),
                    "OEBPS/toc.ncx" to """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                          <navMap>
                            <navPoint id="v1" playOrder="1">
                              <navLabel><text>第一卷</text></navLabel>
                              <navPoint id="c1" playOrder="2">
                                <navLabel><text>序章</text></navLabel>
                                <content src="Text/ch1.xhtml"/>
                              </navPoint>
                              <navPoint id="c2" playOrder="3">
                                <navLabel><text>第一章</text></navLabel>
                                <content src="Text/ch2.xhtml"/>
                              </navPoint>
                            </navPoint>
                          </navMap>
                        </ncx>
                    """.trimIndent().toByteArray(StandardCharsets.UTF_8),
                    "OEBPS/Images/cover.png" to tinyPng,
                    "OEBPS/Images/illus1.png" to tinyPng,
                    "OEBPS/Text/ch1.xhtml" to """
                        <html><body><h1>序章</h1><p>正文内容第一段。</p></body></html>
                    """.trimIndent().toByteArray(StandardCharsets.UTF_8),
                    "OEBPS/Text/ch2.xhtml" to """
                        <html><body><p>插图页：</p><img src="../Images/illus1.png"/></body></html>
                    """.trimIndent().toByteArray(StandardCharsets.UTF_8),
                ),
            )

            var sawCover = false
            val extractedImages = mutableListOf<String>()
            val book = LocalBookImporter.parseEpubFile(
                epubFile = tempEpub,
                fileName = "fallback.epub",
                imageSink = { refPath, _, isCover ->
                    if (isCover) {
                        sawCover = true
                    } else {
                        extractedImages.add(refPath)
                    }
                },
            )
            assertEquals("测试轻小说", book.title)
            assertEquals("测试作者", book.author)
            assertEquals("一段简介", book.description)
            assertNotNull(book.coverRef)
            assertTrue(sawCover)
            assertEquals(listOf("OEBPS/Images/illus1.png"), extractedImages)
            assertEquals(1, book.volumes.size)
            assertEquals("第一卷", book.volumes[0].title)
            assertEquals(2, book.volumes[0].chapters.size)
            assertEquals("序章", book.volumes[0].chapters[0].title)
            assertEquals("第一章", book.volumes[0].chapters[1].title)
            assertTrue(book.volumes[0].chapters[1].content.contains("<!--image-->OEBPS/Images/illus1.png<!--image-->"))
            assertEquals(listOf("OEBPS/Images/illus1.png"), book.referencedImageRefs)
        } finally {
            tempEpub.delete()
        }
    }

    private fun writeZipFile(target: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(FileOutputStream(target)).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }
}
