package com.cndrih.oreshnik.tools

import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

class WorkspaceCommandOutputPathPolicyTest {
    private fun withWorkspace(block: (File, File, File) -> Unit) {
        val parent = kotlin.io.path.createTempDirectory("oreshnik-workspace-policy-").toFile()
        try {
            val root = File(parent, "workspace/projects").apply { mkdirs() }
            val project = File(root, "my-app").apply { mkdirs() }
            val outside = File(parent, "outside").apply { mkdirs() }
            block(root, project, outside)
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test
    fun allowsProjectOutputsInsideWorkspace() = withWorkspace { root, project, _ ->
        assertNull(WorkspaceCommandOutputPathPolicy.rejectionReason(
            "jadx", listOf("-d", "decompiled/app", "app.apk"), root, project
        ))
        assertNull(WorkspaceCommandOutputPathPolicy.rejectionReason(
            "unzip", listOf("source.zip", "-d", "extracted"), root, project
        ))
        assertNull(WorkspaceCommandOutputPathPolicy.rejectionReason(
            "curl", listOf("-L", "https://example.org/tool.zip", "-o", "downloads/tool.zip"), root, project
        ))
    }

    @Test
    fun rejectsAbsoluteAndTraversalOutputsOutsideWorkspace() = withWorkspace { root, project, outside ->
        assertNotNull(WorkspaceCommandOutputPathPolicy.rejectionReason(
            "jadx", listOf("-d", File(outside, "decompiled").absolutePath, "app.apk"), root, project
        ))
        assertNotNull(WorkspaceCommandOutputPathPolicy.rejectionReason(
            "wget", listOf("-O", "../../outside/tool.zip", "https://example.org/tool.zip"), root, project
        ))
        assertNotNull(WorkspaceCommandOutputPathPolicy.rejectionReason(
            "cp", listOf("source.txt", File(outside, "copy.txt").absolutePath), root, project
        ))
    }

    @Test
    fun recognizesAttachedOutputOptions() = withWorkspace { root, project, outside ->
        assertNotNull(WorkspaceCommandOutputPathPolicy.rejectionReason(
            "jadx", listOf("-d=" + File(outside, "decompiled").absolutePath, "app.apk"), root, project
        ))
        assertNotNull(WorkspaceCommandOutputPathPolicy.rejectionReason(
            "curl", listOf("-o=" + File(outside, "payload.zip").absolutePath, "https://example.org/payload.zip"), root, project
        ))
    }

    @Test
    fun rejectsProjectRootsOutsideWorkspace() = withWorkspace { root, _, outside ->
        assertNotNull(WorkspaceCommandOutputPathPolicy.rejectionReason(
            "mkdir", listOf("build"), root, outside
        ))
    }
}
