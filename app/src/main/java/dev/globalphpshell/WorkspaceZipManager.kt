package dev.globalphpshell

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object WorkspaceZipManager {

    private val EXCLUDED_EXPORT_FILES = setOf(
        "php_server.log",
        "ip.info",
        "last_error.txt"
    )

    fun importZipToWorkspace(context: Context, zipUri: Uri, workspaceDir: File): Result<Unit> {
        return runCatching {
            val stagingDir = File(context.cacheDir, "zip_import_staging_${System.currentTimeMillis()}")
            if (stagingDir.exists()) {
                stagingDir.deleteRecursively()
            }
            if (!stagingDir.mkdirs()) {
                throw IllegalStateException("Failed to create staging directory")
            }

            try {
                val inputStream = context.contentResolver.openInputStream(zipUri)
                    ?: throw IllegalStateException("Cannot open selected ZIP file")

                var extractedFilesCount = 0
                val stagingCanonical = stagingDir.canonicalFile

                ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
                    var entry: ZipEntry? = zis.nextEntry
                    while (entry != null) {
                        val rawName = entry.name.replace('\\', '/')
                        if (rawName.isNotBlank() && !isIgnoredArchiveEntry(rawName)) {
                            val targetFile = File(stagingDir, rawName)
                            val targetCanonical = targetFile.canonicalFile
                            val validPrefix = stagingCanonical.path + File.separator
                            if (targetCanonical.path != stagingCanonical.path &&
                                !targetCanonical.path.startsWith(validPrefix)
                            ) {
                                throw SecurityException("Unsafe ZIP entry path: ${entry.name}")
                            }

                            if (entry.isDirectory) {
                                targetCanonical.mkdirs()
                            } else {
                                targetCanonical.parentFile?.mkdirs()
                                BufferedOutputStream(FileOutputStream(targetCanonical)).use { out ->
                                    zis.copyTo(out)
                                }
                                extractedFilesCount++
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }

                if (extractedFilesCount == 0) {
                    throw IllegalArgumentException("ZIP archive is empty or contains no valid files")
                }

                val contentRoot = unwrapSingleTopDirectory(stagingDir)

                // Полностью очищаем текущий workspace перед распаковкой нового архива
                if (workspaceDir.exists()) {
                    workspaceDir.listFiles()?.forEach { child ->
                        child.deleteRecursively()
                    }
                } else {
                    workspaceDir.mkdirs()
                }

                // Переносим содержимое в очищенный workspace
                contentRoot.listFiles()?.forEach { item ->
                    val dest = File(workspaceDir, item.name)
                    if (!item.renameTo(dest)) {
                        item.copyRecursively(dest, overwrite = true)
                        item.deleteRecursively()
                    }
                }
            } finally {
                stagingDir.deleteRecursively()
            }
        }
    }

    fun exportWorkspaceToZip(context: Context, workspaceDir: File, targetUri: Uri): Result<Unit> {
        return runCatching {
            if (!workspaceDir.isDirectory) {
                throw IllegalStateException("Workspace directory does not exist")
            }
            val outStream = context.contentResolver.openOutputStream(targetUri, "wt")
                ?: throw IllegalStateException("Cannot open destination URI for writing")

            val baseCanonical = workspaceDir.canonicalFile
            ZipOutputStream(BufferedOutputStream(outStream)).use { zos ->
                zipDirectoryRecursive(baseCanonical, workspaceDir, zos)
            }
        }
    }

    private fun zipDirectoryRecursive(baseDir: File, currentDir: File, zos: ZipOutputStream) {
        val children = currentDir.listFiles() ?: return
        for (child in children) {
            val relPath = child.canonicalFile.relativeTo(baseDir).path.replace('\\', '/')
            if (relPath.isEmpty()) continue

            if (child.parentFile?.canonicalFile == baseDir && EXCLUDED_EXPORT_FILES.contains(child.name)) {
                continue
            }

            if (child.isDirectory) {
                val dirEntry = ZipEntry("$relPath/")
                dirEntry.time = child.lastModified()
                zos.putNextEntry(dirEntry)
                zos.closeEntry()
                zipDirectoryRecursive(baseDir, child, zos)
            } else if (child.isFile) {
                val fileEntry = ZipEntry(relPath)
                fileEntry.time = child.lastModified()
                fileEntry.size = child.length()
                zos.putNextEntry(fileEntry)
                BufferedInputStream(FileInputStream(child)).use { input ->
                    input.copyTo(zos)
                }
                zos.closeEntry()
            }
        }
    }

    private fun unwrapSingleTopDirectory(stagingDir: File): File {
        var current = stagingDir
        while (true) {
            val entries = current.listFiles()?.filter { !isIgnoredArchiveEntry(it.name) } ?: break
            if (entries.size == 1 && entries[0].isDirectory) {
                val sub = entries[0]
                if (sub.name.equals("myapp", ignoreCase = true)) {
                    break
                }
                current = sub
            } else {
                break
            }
        }
        return current
    }

    private fun isIgnoredArchiveEntry(name: String): Boolean {
        val normalized = name.trimStart('/')
        return normalized.startsWith("__MACOSX/") ||
            normalized == "__MACOSX" ||
            normalized.endsWith("/.DS_Store") ||
            normalized == ".DS_Store"
    }
}
