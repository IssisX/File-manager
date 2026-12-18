package com.issisx.filemanager

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** File actions are explicit user decisions, never model commands. No overwrite. */
object FileActions {
    data class Change(val source:Recovery.Item,val destination:Recovery.Item?)
    private fun active() {
        if(Thread.currentThread().isInterrupted)throw InterruptedException("Cancelled")
    }
    @Volatile
    internal var digestHookForTest: ((File) -> String)? = null

    fun digest(file: File): String {
        digestHookForTest?.let { return it(file) }
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
    private fun resolve(root:File,path:String):File {
        require(!path.startsWith("/") && path.split('/').none{it=="."||it==".."} &&
            (path.isEmpty()||path.split('/').none{it.isEmpty()})){"Invalid relative path"}
        require(path!="Android/data"&&!path.startsWith("Android/data/")&&
            path!="Android/obb"&&!path.startsWith("Android/obb/")){"Protected location"}
        val result=File(root,path).absoluteFile
        require(result.canonicalFile==result && (result==root||result.path.startsWith(root.path+File.separator))){"Unsafe or redirected path"}
        return result
    }
    private fun read(file:File,path:String):Recovery.Item {
        val attrs=Files.readAttributes(file.toPath(),BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
        require(attrs.isRegularFile){"Not a regular file"}
        return Recovery.Item(file,path,attrs.size(),attrs.lastModifiedTime().toMillis())
    }
    fun currentSource(root:File,expected:Recovery.Item):Recovery.Item {
        active()
        val file=resolve(root.canonicalFile,expected.path)
        require(file==expected.file.absoluteFile){"Source path mismatch"}
        return read(file,expected.path)
    }
    fun validatedSource(root:File,expected:Recovery.Item):File {
        val current=currentSource(root,expected)
        require(current.bytes==expected.bytes&&current.modified==expected.modified){"File changed; refresh and review again"}
        return current.file
    }
    fun delete(root:File,expected:Recovery.Item):Change {
        val base=root.canonicalFile
        val file=validatedSource(base,expected)
        Files.delete(file.toPath())
        return Change(expected,null)
    }
    data class FolderInspection(
        val path: String,
        val files: List<Recovery.Item>,
        val totalBytes: Long,
        val nestedFolders: Int,
        val skipped: List<String>,
        val digests: Map<String, String> = emptyMap()
    )

    data class FolderDeleteResult(
        val path: String,
        val deletedFiles: Int,
        val deletedBytes: Long,
        val deletedChanges: List<Change>,
        val mediaScanPaths: List<String>,
        val skipped: List<String>
    )

    data class FolderMoveResult(
        val sourcePath: String,
        val destinationPath: String,
        val mediaScanPaths: List<String>
    )

    private fun isProtected(path: String): Boolean =
        path == "Android/data" || path.startsWith("Android/data/") ||
            path == "Android/obb" || path.startsWith("Android/obb/")

    private fun resolveFolder(root: File, path: String): File {
        require(path.isNotEmpty()) { "Cannot modify storage root" }
        val dir = resolve(root, path)
        val attrs = Files.readAttributes(dir.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        require(attrs.isDirectory && !attrs.isSymbolicLink) { "Not a regular folder" }
        return dir
    }

    /**
     * Removes redundant descendant folders and files already covered by a selected parent folder
     * so batch delete/move/upload never double-processes nested items.
     */
    fun dedupeSelection(
        folders: Collection<String>,
        items: Collection<Recovery.Item>
    ): Pair<List<String>, List<Recovery.Item>> {
        val sortedFolders = folders.map { it.trim('/') }.filter { it.isNotEmpty() }.distinct().sortedBy { it.length }
        val keptFolders = ArrayList<String>()
        for (f in sortedFolders) {
            if (keptFolders.none { parent -> f == parent || f.startsWith("$parent/") }) {
                keptFolders.add(f)
            }
        }
        val keptItems = items.distinctBy { it.path }.filter { item ->
            keptFolders.none { parent -> item.path.startsWith("$parent/") }
        }
        return keptFolders to keptItems
    }

    /**
     * Recursively inspects a folder without following symlinks and respecting protected directories.
     * When [includeDigests] is true, computes SHA-256 digests for regular files and excludes any
     * unreadable or unverifiable files from [FolderInspection.files] (recording them in [FolderInspection.skipped]).
     */
    fun inspectFolder(root: File, relPath: String, includeDigests: Boolean = false): FolderInspection {
        active()
        val base = root.canonicalFile
        val top = resolveFolder(base, relPath)
        val files = ArrayList<Recovery.Item>()
        val digests = HashMap<String, String>()
        val skipped = ArrayList<String>()
        var totalBytes = 0L
        var nestedFolders = 0
        val queue = ArrayDeque<Pair<File, String>>()
        queue.add(top to relPath)
        while (queue.isNotEmpty()) {
            active()
            val (dir, rel) = queue.removeFirst()
            val children = dir.listFiles()
            if (children == null) {
                skipped.add("$rel · Folder unreadable")
                continue
            }
            for (child in children) {
                active()
                val childRel = "$rel/${child.name}"
                if (isProtected(childRel)) {
                    skipped.add("$childRel · Protected location")
                    continue
                }
                try {
                    val attrs = Files.readAttributes(child.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    when {
                        attrs.isSymbolicLink -> skipped.add("$childRel · Symbolic link skipped")
                        attrs.isDirectory -> {
                            nestedFolders++
                            queue.add(child to childRel)
                        }
                        attrs.isRegularFile -> {
                            if (includeDigests) {
                                val hash = try {
                                    digest(child)
                                } catch (e: InterruptedException) {
                                    throw e
                                } catch (e: Exception) {
                                    skipped.add("$childRel · Unreadable or unverifiable (${e.message ?: e.javaClass.simpleName})")
                                    continue
                                }
                                digests[childRel] = hash
                            }
                            val item = Recovery.Item(child, childRel, attrs.size(), attrs.lastModifiedTime().toMillis())
                            files.add(item)
                            totalBytes += item.bytes
                        }
                        else -> skipped.add("$childRel · Special file skipped")
                    }
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    skipped.add("$childRel · ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
        return FolderInspection(relPath, files, totalBytes, nestedFolders, skipped, digests)
    }

    /**
     * Deletes a folder bottom-up without following symlinks or touching protected directories.
     * Any protected or symlinked entries are skipped and leave their parent directory intact.
     * If [expectedFiles] is provided, validates that every deleted file matches the confirmed inventory
     * and its confirmed content digest in [expectedDigests].
     */
    fun deleteFolder(
        root: File,
        relPath: String,
        expectedFiles: Collection<Recovery.Item>? = null,
        expectedDigests: Map<String, String>? = null,
        onProgress: (Int) -> Unit = {}
    ): FolderDeleteResult {
        val changes = ArrayList<Change>()
        val mediaPaths = ArrayList<String>()
        val skipped = ArrayList<String>()
        var deletedFiles = 0
        var deletedBytes = 0L

        if (Thread.currentThread().isInterrupted) {
            skipped.add("$relPath · Operation stopped")
            return FolderDeleteResult(relPath, deletedFiles, deletedBytes, changes, mediaPaths, skipped)
        }
        val base = root.canonicalFile
        val top = resolveFolder(base, relPath)

        val expectedMap = expectedFiles?.associateBy { it.path }

        fun removeDir(dir: File, rel: String): Boolean {
            if (Thread.currentThread().isInterrupted) {
                skipped.add("$rel · Operation stopped")
                return false
            }
            val children = dir.listFiles()
            if (children == null) {
                skipped.add("$rel · Folder unreadable")
                return false
            }
            var allClean = true
            for (child in children) {
                if (Thread.currentThread().isInterrupted) {
                    skipped.add("$rel · Operation stopped")
                    allClean = false
                    break
                }
                val childRel = "$rel/${child.name}"
                if (isProtected(childRel)) {
                    skipped.add("$childRel · Protected location")
                    allClean = false
                    continue
                }
                try {
                    val attrs = Files.readAttributes(child.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    when {
                        attrs.isSymbolicLink -> {
                            skipped.add("$childRel · Symbolic link skipped")
                            allClean = false
                        }
                        attrs.isDirectory -> {
                            if (!removeDir(child, childRel)) allClean = false
                        }
                        attrs.isRegularFile -> {
                            if (expectedMap != null) {
                                val expectedItem = expectedMap[childRel]
                                if (expectedItem == null) {
                                    skipped.add("$childRel · File was added or unverified after review; skipped to protect data")
                                    allClean = false
                                    continue
                                }
                                if (attrs.size() != expectedItem.bytes || attrs.lastModifiedTime().toMillis() != expectedItem.modified) {
                                    skipped.add("$childRel · File changed after review; skipped to protect data")
                                    allClean = false
                                    continue
                                }
                                val expectedHash = expectedDigests?.get(childRel)
                                if (expectedHash.isNullOrEmpty()) {
                                    skipped.add("$childRel · Missing confirmation digest; skipped to protect data")
                                    allClean = false
                                    continue
                                }
                                val liveHash = try {
                                    digest(child)
                                } catch (e: InterruptedException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                }
                                if (liveHash == null || liveHash != expectedHash) {
                                    skipped.add("$childRel · File changed or unreadable after review; skipped to protect data")
                                    allClean = false
                                    continue
                                }
                            }
                            val item = Recovery.Item(child, childRel, attrs.size(), attrs.lastModifiedTime().toMillis())
                            Files.delete(child.toPath())
                            changes.add(Change(item, null))
                            mediaPaths.add(child.absolutePath)
                            deletedFiles++
                            deletedBytes += item.bytes
                            onProgress(deletedFiles)
                        }
                        else -> {
                            skipped.add("$childRel · Special file skipped")
                            allClean = false
                        }
                    }
                } catch (e: InterruptedException) {
                    skipped.add("$childRel · Operation stopped")
                    allClean = false
                    Thread.currentThread().interrupt()
                    break
                } catch (e: Exception) {
                    skipped.add("$childRel · ${e.message ?: e.javaClass.simpleName}")
                    allClean = false
                }
            }
            if (!allClean || Thread.currentThread().isInterrupted) return false
            return try {
                Files.delete(dir.toPath())
                mediaPaths.add(dir.absolutePath)
                true
            } catch (e: Exception) {
                skipped.add("$rel · ${e.message ?: e.javaClass.simpleName}")
                false
            }
        }

        removeDir(top, relPath)
        return FolderDeleteResult(relPath, deletedFiles, deletedBytes, changes, mediaPaths, skipped)
    }

    /** True when two inspections of a folder list the same files (path, size, time), subfolders and skipped items. */
    fun sameInventory(reviewed: FolderInspection, live: FolderInspection): Boolean =
        reviewed.files.map { Triple(it.path, it.bytes, it.modified) }.toSet() == live.files.map { Triple(it.path, it.bytes, it.modified) }.toSet() &&
            reviewed.nestedFolders == live.nestedFolders && reviewed.skipped.toSet() == live.skipped.toSet()

    /** Moves a folder into [destinationDir] with strict self/descendant and no-overwrite guards. */
    fun moveFolder(root: File, relPath: String, destinationDir: String): FolderMoveResult {
        active()
        val base = root.canonicalFile
        val from = resolveFolder(base, relPath)
        val targetParent = resolve(base, destinationDir)
        require(targetParent.isDirectory) { "Destination folder unavailable" }
        require(destinationDir != relPath && !destinationDir.startsWith("$relPath/")) {
            "Cannot move a folder into itself"
        }
        val destRel = if (destinationDir.isEmpty()) from.name else "$destinationDir/${from.name}"
        val target = resolve(base, destRel)
        require(target != from) { "Already in destination" }
        require(!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Destination already exists" }
        Files.move(from.toPath(), target.toPath())
        return FolderMoveResult(relPath, destRel, listOf(from.absolutePath, target.absolutePath))
    }

    fun move(root:File,expected:Recovery.Item,directory:String):Change {
        val base=root.canonicalFile
        val from=validatedSource(base,expected)
        val targetDir=resolve(base,directory)
        require(targetDir.isDirectory){"Destination folder unavailable"}
        val path=if(directory.isEmpty())from.name else "$directory/"+from.name
        val target=resolve(base,path)
        require(target!=from){"Already in destination"}
        require(!Files.exists(target.toPath(),LinkOption.NOFOLLOW_LINKS)){"Destination already exists"}
        // No REPLACE_EXISTING and no ATOMIC_MOVE (which permits replacement on some providers).
        Files.move(from.toPath(),target.toPath())
        // A successful move retains the same file's metadata on this shared volume.
        // Reconciliation independently reads the destination after the operation.
        return Change(expected,Recovery.Item(target,path,expected.bytes,expected.modified))
    }
}
