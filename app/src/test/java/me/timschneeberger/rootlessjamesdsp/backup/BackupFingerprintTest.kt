package me.timschneeberger.rootlessjamesdsp.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The unchanged check and the delete-after-write rule for automatic backups. */
class BackupFingerprintTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun source(name: String, content: String): BackupFingerprint.Source {
        val f = File(tmp.root, name)
        f.parentFile.mkdirs()
        f.writeText(content)
        return BackupFingerprint.Source(name, f)
    }

    @Test
    fun `a changed setting changes the code even in the same minute`() {
        val s1 = listOf(source("shared_prefs/dsp_bass.xml", "<on/>"))
        val a = BackupFingerprint.of(s1)
        File(tmp.root, "shared_prefs/dsp_bass.xml").writeText("<off/>")
        val b = BackupFingerprint.of(s1)
        assertTrue(a != b)
    }

    @Test
    fun `an unchanged library keeps the code`() {
        val s = listOf(
            source("shared_prefs/dsp_bass.xml", "<on/>"),
            source("Convolver/ir.wav", "pcm"),
        )
        assertEquals(BackupFingerprint.of(s), BackupFingerprint.of(s))
    }

    @Test
    fun `order of the sources does not matter`() {
        val a = source("a.xml", "1")
        val b = source("b.xml", "2")
        assertEquals(BackupFingerprint.of(listOf(a, b)), BackupFingerprint.of(listOf(b, a)))
    }

    @Test
    fun `an app version bump changes the code`() {
        val s = listOf(source("shared_prefs/dsp_bass.xml", "<on/>"))
        assertTrue(BackupFingerprint.of(s, listOf("100")) != BackupFingerprint.of(s, listOf("101")))
    }

    @Test
    fun `old backups are removed after the new one is written`() {
        val names = listOf("jamesdsp_backup_2026-01-01_10-00.tar.gz", "jamesdsp_backup_2026-01-02_10-00.tar.gz", "jamesdsp_backup_2026-01-03_10-00.tar.gz")
        // Keep 2 of the 3, but never the one just written
        assertEquals(
            listOf("jamesdsp_backup_2026-01-01_10-00.tar.gz"),
            BackupFingerprint.expired(names, 2, "jamesdsp_backup_2026-01-04_10-00.tar.gz")
        )
    }

    @Test
    fun `zero means unlimited`() {
        val names = listOf("b.tar.gz", "a.tar.gz", "c.tar.gz")
        assertTrue(BackupFingerprint.expired(names, 0, "c.tar.gz").isEmpty())
    }
}
