package dev.narayan.rose

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class FileSafetyUtilsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun deleteRecursivelySafe_doesNotFollowSymlinkToDirectory() {
        val targetDir = tempFolder.newFolder("target_dir")
        val importantFile = File(targetDir, "keep_me.txt").apply { writeText("important data") }

        val container = tempFolder.newFolder("container")
        val linkFile = File(container, "link_to_target")

        try {
            Files.createSymbolicLink(linkFile.toPath(), targetDir.toPath())
        } catch (e: Exception) {
            // Creating symlinks on Windows without Developer Mode/Admin throws FileSystemException
            Assume.assumeNoException("Symlinks not supported in this test environment", e)
        }

        assertTrue(isSymbolicLink(linkFile))
        assertTrue(deleteRecursivelySafe(container))
        assertFalse(container.exists())
        // Target directory and its file must remain intact
        assertTrue(targetDir.exists())
        assertTrue(importantFile.exists())
    }
}
