package dev.narayan.rose

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileNameUtilsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sanitizeSharedFileName_blocksTraversalAndSeparators() {
        assertEquals("x.apk", sanitizeSharedFileName("../../Download/x.apk", nowMillis = 123L))
        assertEquals("x.apk", sanitizeSharedFileName("..\\..\\Download\\x.apk", nowMillis = 123L))
        assertEquals("shared_file_123", sanitizeSharedFileName("..", nowMillis = 123L))
        assertEquals("shared_file_123", sanitizeSharedFileName(".", nowMillis = 123L))
        assertEquals("shared_file_123", sanitizeSharedFileName("   ", nowMillis = 123L))
        assertEquals("shared_file_123", sanitizeSharedFileName(null, nowMillis = 123L))
    }

    @Test
    fun sanitizeSharedFileName_replacesInvalidFatCharsAndKeepsValidNames() {
        assertEquals("report_final_.txt", sanitizeSharedFileName("report:final?.txt"))
        assertEquals("photo.jpg", sanitizeSharedFileName("photo.jpg"))
        assertEquals(".gitignore", sanitizeSharedFileName(".gitignore"))
    }

    @Test
    fun getNonConflictingFile_appendsCounterWithoutOverwriting() {
        val dir = tempFolder.newFolder("dest")
        File(dir, "photo.jpg").writeText("original")

        val firstCopy = getNonConflictingFile(dir, "photo.jpg")
        assertEquals("photo (1).jpg", firstCopy.name)
        firstCopy.writeText("copy1")

        val secondCopy = getNonConflictingFile(dir, "photo.jpg")
        assertEquals("photo (2).jpg", secondCopy.name)

        // Traversal attempt is sanitized inside dest
        val traversal = getNonConflictingFile(dir, "../../evil.txt")
        assertEquals(dir.canonicalPath, traversal.parentFile?.canonicalPath)
        assertEquals("evil.txt", traversal.name)
    }

    @Test
    fun getNonConflictingFolder_appendsCounterWithoutSplittingDots() {
        val dir = tempFolder.newFolder("dest_folders")
        File(dir, "backup.v1").mkdirs()

        val firstCopy = getNonConflictingFolder(dir, "backup.v1")
        assertEquals("backup.v1 (1)", firstCopy.name)
        firstCopy.mkdirs()

        val secondCopy = getNonConflictingFolder(dir, "backup.v1")
        assertEquals("backup.v1 (2)", secondCopy.name)
    }
}
