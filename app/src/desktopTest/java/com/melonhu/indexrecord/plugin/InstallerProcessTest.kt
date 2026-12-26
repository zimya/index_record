package com.melonhu.indexrecord.plugin

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Local pipes only. No actual package manager, privilege request or device. */
class InstallerProcessTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test(timeout = 5000) fun blockedInputHitsDeadlineAndReleasesProcess() {
        val input = tmp.newFile().apply { writeBytes(ByteArray(2 * 1024 * 1024)) }
        val process = ProcessBuilder("sleep", "30").start()
        assertFalse(finishInstallation(process, input, 100))
        assertTrue(process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test fun successAndFailureRequireExitCodeAndAcknowledgement() {
        val input = tmp.newFile().apply { writeText("Success") }
        assertTrue(finishInstallation(ProcessBuilder("cat").start(), input, 2000))
        assertFalse(finishInstallation(ProcessBuilder("false").start(), input, 2000))
        input.writeText("Failure")
        assertFalse(finishInstallation(ProcessBuilder("cat").start(), input, 2000))
    }
}
