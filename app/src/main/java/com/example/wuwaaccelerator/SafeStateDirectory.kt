package com.example.wuwaaccelerator

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes

/**
 * Fail-closed checks for the shared Shizuku state directory.
 * Every final path component is inspected without following symbolic links.
 */
internal object SafeStateDirectory {
    fun ensure(directory: File): Boolean {
        return try {
            val path = directory.toPath()
            if (Files.isSymbolicLink(path)) return false

            if (!Files.exists(path, NOFOLLOW_LINKS)) {
                val parent = path.parent ?: return false
                if (Files.isSymbolicLink(parent)) return false
                val parentAttributes = Files.readAttributes(
                    parent, BasicFileAttributes::class.java, NOFOLLOW_LINKS
                )
                if (!parentAttributes.isDirectory || parentAttributes.isSymbolicLink) return false
                try {
                    Files.createDirectory(path)
                } catch (_: FileAlreadyExistsException) {
                    // Re-check below; a concurrent creator must not bypass validation.
                }
            }

            val attributes = Files.readAttributes(
                path, BasicFileAttributes::class.java, NOFOLLOW_LINKS
            )
            if (!attributes.isDirectory || attributes.isSymbolicLink) return false

            directory.setReadable(false, false)
            directory.setWritable(false, false)
            directory.setExecutable(false, false)
            if (!directory.setReadable(true, true) ||
                !directory.setWritable(true, true) ||
                !directory.setExecutable(true, true)
            ) return false

            !Files.isSymbolicLink(path) && Files.readAttributes(
                path, BasicFileAttributes::class.java, NOFOLLOW_LINKS
            ).isDirectory
        } catch (_: Exception) {
            false
        }
    }

    /** Missing files are allowed; symlinks, directories and special files are rejected. */
    fun isRegularFileOrAbsent(file: File): Boolean {
        return try {
            val path = file.toPath()
            if (!Files.exists(path, NOFOLLOW_LINKS)) return true
            val attributes = Files.readAttributes(
                path, BasicFileAttributes::class.java, NOFOLLOW_LINKS
            )
            attributes.isRegularFile && !attributes.isSymbolicLink
        } catch (_: Exception) {
            false
        }
    }
}
