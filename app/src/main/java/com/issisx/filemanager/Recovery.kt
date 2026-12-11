package com.issisx.filemanager

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/** Read-only census; measures logical bytes, not allocated blocks. */
object Recovery {
    data class Item(val file:File,val path:String,val bytes:Long,val modified:Long)
    data class Snapshot(val root:File,val items:List<Item>,val skipped:Long,val elapsedMs:Long,val directories:List<String> = emptyList()) {
        val bytes get()=items.sumOf{it.bytes}
        fun folderTotals():List<Pair<String,Long>> = items.groupBy { it.path.substringBeforeLast('/', "(root)") }
            .map { (path,files)->path to files.sumOf { it.bytes } }.sortedByDescending { it.second }
    }
    data class Copies(val digest:String,val members:List<Item>) {
        val potentialBytes get()=members.first().bytes*(members.size-1)
    }
    data class DuplicateScan(val groups:List<Copies>,val unreadable:Int,val hashedBytes:Long,val elapsedMs:Long)
    private fun active() { if(Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled") }
    fun scan(root:File,progress:(String)->Unit={}):Snapshot {
        val start=System.nanoTime()
        val canonical=root.canonicalFile
        require(canonical.isDirectory) { "Storage root unavailable" }
        val pending=ArrayDeque<File>(); pending.add(canonical)
        val items=mutableListOf<Item>()
        val directories=mutableListOf<String>()
        var skipped=0L; var visited=0L
        while(pending.isNotEmpty()) {
            active()
            val directory=pending.removeLast()
            val children=directory.listFiles()
            if(children==null) { skipped++; continue }
            for(file in children) {
                active()
                try {
                    if(Files.isSymbolicLink(file.toPath())) { skipped++; continue }
                    val path=file.relativeTo(canonical).invariantSeparatorsPath
                    if(path=="Android/data" || path=="Android/obb") { skipped++; continue }
                    if(file.isDirectory) { directories.add(path);pending.add(file) }
                    else if(file.isFile) items.add(Item(file,path,file.length(),file.lastModified()))
                    else skipped++
                } catch(e:SecurityException) { skipped++ }
            }
            visited++
            if(visited%100L==0L) progress("Discovered "+items.size+" files")
        }
        return Snapshot(canonical,items,skipped,(System.nanoTime()-start)/1_000_000,directories)
    }
    fun unchanged(item:Item):Boolean = item.file.isFile && !Files.isSymbolicLink(item.file.toPath()) &&
        item.file.length()==item.bytes && item.file.lastModified()==item.modified
    private fun digest(item:Item):String {
        require(unchanged(item)) { "File changed since scan" }
        val md=MessageDigest.getInstance("SHA-256")
        var read=0L
        item.file.inputStream().buffered().use { input ->
            val buffer=ByteArray(256*1024)
            while(true) {
                active(); val n=input.read(buffer); if(n<0) break
                md.update(buffer,0,n); read+=n
            }
        }
        require(read==item.bytes && unchanged(item)) { "File changed while hashing" }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
    fun duplicates(snapshot:Snapshot,minBytes:Long=1024L*1024,progress:(String)->Unit={}):DuplicateScan {
        val start=System.nanoTime()
        val candidates=snapshot.items.filter{it.bytes>=minBytes}.groupBy{it.bytes}.values.filter{it.size>1}.flatten()
        val hashes=mutableMapOf<Pair<Long,String>,MutableList<Item>>()
        var unreadable=0; var hashed=0L
        candidates.forEachIndexed { i,item ->
            active()
            progress("Hashing "+(i+1)+"/"+candidates.size+" · "+item.path)
            try {
                val key=item.bytes to digest(item)
                hashes.getOrPut(key){mutableListOf()}.add(item); hashed+=item.bytes
            } catch(e:InterruptedException) { throw e }
            catch(e:Exception) { unreadable++ }
        }
        val groups=hashes.entries.filter{it.value.size>1}.map{Copies(it.key.second,it.value.sortedBy{f->f.path})}
            .sortedByDescending{it.potentialBytes}
        return DuplicateScan(groups,unreadable,hashed,(System.nanoTime()-start)/1_000_000)
    }
}
