package dev.narayan.rose.filejob

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ConflictManagerTest {

    @Test
    fun resolveConflict_returnsSubmittedDecisionAndClearsActive() {
        val resultRef = AtomicReference<ConflictDecision?>()
        val doneLatch = CountDownLatch(1)

        val worker = Thread {
            val decision = ConflictManager.resolveConflict(
                FileConflictRequest(
                    id = "c-1",
                    jobId = "job-1",
                    fileName = "photo.jpg",
                    targetPath = "/sdcard/Download/photo.jpg",
                    targetDirDisplay = "/sdcard/Download",
                    incomingIsDirectory = false,
                    incomingSize = 1024L,
                    incomingLastModified = 1000L,
                    existingIsDirectory = false,
                    existingSize = 2048L,
                    existingLastModified = 900L,
                    canReplace = true,
                    operationLabel = "Copy"
                )
            )
            resultRef.set(decision)
            doneLatch.countDown()
        }
        worker.start()

        val deadline = System.currentTimeMillis() + 3000L
        while (ConflictManager.activeConflict.value?.id != "c-1" && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals("c-1", ConflictManager.activeConflict.value?.id)

        ConflictManager.submitDecision("c-1", ConflictAction.REPLACE, applyToAll = true)

        assertEquals(true, doneLatch.await(3, TimeUnit.SECONDS))
        assertEquals(ConflictDecision(ConflictAction.REPLACE, true), resultRef.get())
        assertNull(ConflictManager.activeConflict.value)
    }

    @Test
    fun cancelForJob_unblocksWaitingConflictWithCancel() {
        val resultRef = AtomicReference<ConflictDecision?>()
        val doneLatch = CountDownLatch(1)

        Thread {
            val decision = ConflictManager.resolveConflict(
                FileConflictRequest(
                    id = "c-cancel",
                    jobId = "job-cancel-1",
                    fileName = "doc.txt",
                    targetPath = "/sdcard/Download/doc.txt",
                    targetDirDisplay = "/sdcard/Download",
                    incomingIsDirectory = false,
                    incomingSize = 10L,
                    incomingLastModified = null,
                    existingIsDirectory = false,
                    existingSize = 20L,
                    existingLastModified = null,
                    canReplace = true,
                    operationLabel = "Move"
                )
            )
            resultRef.set(decision)
            doneLatch.countDown()
        }.start()

        val deadline = System.currentTimeMillis() + 3000L
        while (ConflictManager.activeConflict.value?.id != "c-cancel" && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        ConflictManager.cancelForJob("job-cancel-1")

        assertEquals(true, doneLatch.await(3, TimeUnit.SECONDS))
        assertEquals(ConflictAction.CANCEL, resultRef.get()?.action)
        assertNull(ConflictManager.activeConflict.value)
    }

    @Test
    fun conflictSession_applyToAllReusesActionAndProtectsSameFileReplace() {
        val session = ConflictSession(jobId = "job-session", operationLabel = "Copy")

        val firstRef = AtomicReference<ConflictAction?>()
        val latch = CountDownLatch(1)
        Thread {
            val action = session.resolve(
                fileName = "a.txt",
                targetPath = "/dest/a.txt",
                targetDirDisplay = "/dest",
                incomingIsDirectory = false,
                incomingSize = 10L,
                incomingLastModified = null,
                existingIsDirectory = false,
                existingSize = 20L,
                existingLastModified = null,
                canReplace = true
            )
            firstRef.set(action)
            latch.countDown()
        }.start()

        val deadline = System.currentTimeMillis() + 3000L
        while (ConflictManager.activeConflict.value == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        val activeId = ConflictManager.activeConflict.value!!.id
        ConflictManager.submitDecision(activeId, ConflictAction.REPLACE, applyToAll = true)

        assertEquals(true, latch.await(3, TimeUnit.SECONDS))
        assertEquals(ConflictAction.REPLACE, firstRef.get())

        // Subsequent conflict resolves immediately without prompting
        val second = session.resolve(
            fileName = "b.txt",
            targetPath = "/dest/b.txt",
            targetDirDisplay = "/dest",
            incomingIsDirectory = false,
            incomingSize = 10L,
            incomingLastModified = null,
            existingIsDirectory = false,
            existingSize = 20L,
            existingLastModified = null,
            canReplace = true
        )
        assertEquals(ConflictAction.REPLACE, second)

        // Same-path conflict where canReplace = false safely degrades cached REPLACE to SKIP
        val samePath = session.resolve(
            fileName = "self.txt",
            targetPath = "/dest/self.txt",
            targetDirDisplay = "/dest",
            incomingIsDirectory = false,
            incomingSize = 10L,
            incomingLastModified = null,
            existingIsDirectory = false,
            existingSize = 10L,
            existingLastModified = null,
            canReplace = false
        )
        assertEquals(ConflictAction.SKIP, samePath)
    }
}
