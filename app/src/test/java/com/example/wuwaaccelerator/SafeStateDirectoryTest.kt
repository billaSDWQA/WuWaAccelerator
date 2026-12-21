package com.example.wuwaaccelerator

import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeStateDirectoryTest {
    @Test
    fun acceptsNormalDirectoryAndRegularFiles() {
        val root = Files.createTempDirectory("wuwa-safe-state")
        try {
            val directory = root.resolve("state")
            Files.createDirectory(directory)
            val regular = directory.resolve("state.txt")
            Files.write(regular, byteArrayOf(1, 2, 3))

            assertTrue(SafeStateDirectory.ensure(directory.toFile()))
            assertTrue(SafeStateDirectory.isRegularFileOrAbsent(regular.toFile()))
            assertTrue(SafeStateDirectory.isRegularFileOrAbsent(directory.resolve("missing").toFile()))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun rejectsSymlinkDirectoryAndSymlinkStateFile() {
        val root = Files.createTempDirectory("wuwa-safe-state-link")
        try {
            val targetDirectory = Files.createDirectory(root.resolve("target"))
            val linkedDirectory = root.resolve("linked")
            Files.createSymbolicLink(linkedDirectory, targetDirectory)
            assertFalse(SafeStateDirectory.ensure(linkedDirectory.toFile()))

            val targetFile = Files.write(targetDirectory.resolve("target.txt"), byteArrayOf(1))
            val linkedFile = targetDirectory.resolve("linked.txt")
            Files.createSymbolicLink(linkedFile, targetFile)
            assertFalse(SafeStateDirectory.isRegularFileOrAbsent(linkedFile.toFile()))
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
