package com.cndrih.oreshnik.data

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AttachmentCleanupPolicyTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun onlyReturnsUnreferencedFilesInsideAttachmentDirectory() {
        val root = temporaryFolder.newFolder("attachments")
        val nested = File(root, "video").apply { mkdirs() }
        val photo = File(root, "photo.jpg").apply { writeText("photo") }
        val thumbnail = File(nested, "clip.mp4.thumb.jpg").apply { writeText("thumb") }
        val external = temporaryFolder.newFile("not-an-attachment.txt").apply { writeText("keep") }

        val result = AttachmentCleanupPolicy.unreferencedFiles(
            root,
            listOf(photo.path, thumbnail.path, external.path, photo.path),
            emptyList()
        )

        assertEquals(setOf(photo.canonicalPath, thumbnail.canonicalPath), result.map { it.path }.toSet())
        assertTrue(external.exists())
    }

    @Test
    fun keepsFilesReferencedByAnotherSessionEvenWhenPathsUseDifferentAliases() {
        val root = temporaryFolder.newFolder("attachments")
        val shared = File(root, "shared.bin").apply { writeText("shared") }
        val onlyThisSession = File(root, "only-this-session.bin").apply { writeText("private") }
        val alias = File(File(root, "unused"), ".." + File.separator + shared.name).path

        val result = AttachmentCleanupPolicy.unreferencedFiles(
            root,
            listOf(shared.path, onlyThisSession.path),
            listOf(alias)
        )

        assertEquals(listOf(onlyThisSession.canonicalFile), result)
        assertTrue(shared.exists())
    }

    @Test
    fun refusesSymlinksThatPointOutsideAttachmentDirectory() {
        val root = temporaryFolder.newFolder("attachments")
        val external = temporaryFolder.newFile("outside.bin").apply { writeText("keep") }
        val link = File(root, "external.bin")
        Files.createSymbolicLink(link.toPath(), external.toPath())

        val result = AttachmentCleanupPolicy.unreferencedFiles(root, listOf(link.path), emptyList())

        assertTrue(result.isEmpty())
        assertTrue(external.exists())
    }
}
