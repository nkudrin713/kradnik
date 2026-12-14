package com.nkudrin713.kradnik.workspace

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkspaceSizeTest {
    @Test
    fun separatesIndividualFileAndTotalLimits(@TempDir root: Path) = runTest {
        Files.write(root.resolve("part"), ByteArray(4))
        Files.write(Files.createDirectory(root.resolve("nested")).resolve("track"), ByteArray(6))
        assertFalse(workspaceExceedsLimit(root, 10, 6))
        assertTrue(workspaceExceedsLimit(root, 10, 5))
        assertTrue(workspaceExceedsLimit(root, 9))
    }

    @Test
    fun preservesLinkCountingWithoutTraversingDirectoryLinks(@TempDir temp: Path) = runTest {
        val root = Files.createDirectory(temp.resolve("work"))
        val file = Files.write(temp.resolve("source"), ByteArray(5))
        Files.createSymbolicLink(root.resolve("alias"), file)
        Files.createSymbolicLink(root.resolve("loop"), temp)
        Files.createSymbolicLink(root.resolve("missing"), temp.resolve("removed"))
        assertTrue(workspaceExceedsLimit(root, 4))
        assertFalse(workspaceExceedsLimit(root, 5))
        assertFalse(workspaceExceedsLimit(root, 0, countLinkedFiles = false))
    }
}
