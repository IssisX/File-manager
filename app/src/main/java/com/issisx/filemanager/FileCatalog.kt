package com.issisx.filemanager

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/** Durable shared-storage metadata. MediaStore supplies provisional entries; direct directory reads own reconciliation. */
class FileCatalog(context:Context,private val databaseName:String="file_catalog.db"):SQLiteOpenHelper(context.applicationContext,databaseName,null,3) {
    private val app=context.applicationContext
    private val base by lazy { Environment.getExternalStorageDirectory().canonicalFile }
    init { setWriteAheadLoggingEnabled(true) }
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE files(path TEXT PRIMARY KEY,parent TEXT NOT NULL,name TEXT NOT NULL,ext TEXT NOT NULL,bytes INTEGER NOT NULL,modified INTEGER NOT NULL,verified INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX file_parent ON files(parent)")
        db.execSQL("CREATE INDEX file_size ON files(bytes DESC,path)")
        db.execSQL("CREATE TABLE dirs(path TEXT PRIMARY KEY,parent TEXT NOT NULL DEFAULT '',pending INTEGER NOT NULL,priority INTEGER NOT NULL DEFAULT 0,skipped INTEGER NOT NULL DEFAULT 0,revision INTEGER NOT NULL DEFAULT 0,modified INTEGER NOT NULL DEFAULT 0,listed INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX dir_parent ON dirs(parent)")
        db.execSQL("CREATE INDEX file_name ON files(name,path)")
        db.execSQL("CREATE INDEX file_ext ON files(ext)")
        db.execSQL("CREATE INDEX dir_queue ON dirs(pending,priority DESC,path)")
        db.execSQL("CREATE TABLE state(key TEXT PRIMARY KEY,value INTEGER NOT NULL)")
        db.execSQL("INSERT INTO dirs(path,pending) VALUES('',1)")
    }
    override fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int) {
        require(old in 1..2 && new==3){"Unsupported catalog migration $old to $new"}
        if(old<2)db.execSQL("ALTER TABLE dirs ADD COLUMN revision INTEGER NOT NULL DEFAULT 0")
        // The time each folder last changed, as of its last listing (0 = not known). An app update keeps
        // every saved file; folders without a time are listed once more, then only changed ones are.
        db.execSQL("ALTER TABLE dirs ADD COLUMN modified INTEGER NOT NULL DEFAULT 0")
        // When each folder was last listed, so every folder is listed again now and then (see checkForChanges).
        db.execSQL("ALTER TABLE dirs ADD COLUMN listed INTEGER NOT NULL DEFAULT 0")
    }
    private fun active() {
        if(Thread.currentThread().isInterrupted)throw InterruptedException("Cancelled")
        check(Environment.isExternalStorageManager()){"Storage permission unavailable"}
    }
    private inline fun <T> write(block:(SQLiteDatabase)->T):T = write(true,block)
    /** [bump] false: the block calls [bumpRevision] itself, only when the files it serves changed. */
    private inline fun <T> write(bump:Boolean,block:(SQLiteDatabase)->T):T {
        val db=writableDatabase
        db.beginTransactionNonExclusive()
        try { active();val result=block(db);if(bump)bumpRevision(db);db.setTransactionSuccessful();return result }
        finally {db.endTransaction()}
    }
    private fun bumpRevision(db:SQLiteDatabase)=flag(db,"revision",flag(db,"revision")+1)
    private fun scalar(db:SQLiteDatabase,sql:String,args:Array<String> = emptyArray()):Long =
        db.rawQuery(sql,args).use {it.moveToFirst();it.getLong(0)}
    private fun parent(path:String)=path.substringBeforeLast('/',"")
    private fun safe(path:String)=path.isNotEmpty() && !path.startsWith("/") &&
        path.split('/').none{it=="."||it==".."||it.isEmpty()} &&
        path!="Android/data" && !path.startsWith("Android/data/") &&
        path!="Android/obb" && !path.startsWith("Android/obb/")
    private fun item(path:String,bytes:Long,modified:Long)=Recovery.Item(File(base,path),path,bytes,modified)
    private fun put(db:SQLiteDatabase,i:Recovery.Item,verified:Boolean) {
        val values=ContentValues().apply {
            put("path",i.path);put("parent",parent(i.path));put("name",i.file.name.lowercase(java.util.Locale.ROOT));put("ext",i.file.extension.lowercase(java.util.Locale.ROOT));put("bytes",i.bytes);put("modified",i.modified);put("verified",if(verified)1 else 0)
        }
        db.insertWithOnConflict("files",null,values,if(verified)SQLiteDatabase.CONFLICT_REPLACE else SQLiteDatabase.CONFLICT_IGNORE)
    }
    private fun flag(db:SQLiteDatabase,key:String)=scalar(db,"SELECT COALESCE((SELECT value FROM state WHERE key=?),0)",arrayOf(key))
    private fun flag(db:SQLiteDatabase,key:String,value:Long) {
        db.execSQL("INSERT OR REPLACE INTO state(key,value) VALUES(?,?)",arrayOf<Any>(key,value))
    }
    fun revision():Long {active();return flag(readableDatabase,"revision")}
    fun pending(scope:Recovery.SearchScope):Long {
        active()
        val db=readableDatabase
        if(scope.folder.isEmpty()&&scope.recursive)return scalar(db,"SELECT count(*) FROM dirs WHERE pending=1")
        val p=scope.folder
        return if(!scope.recursive)scalar(db,"SELECT count(*) FROM dirs WHERE pending=1 AND path=?",arrayOf(p))
        else scalar(db,"SELECT count(*) FROM dirs WHERE pending=1 AND (path=? OR (path>=? AND path<?))",arrayOf(p,p+"/",p+"0"))
    }
    data class Summary(val count:Long,val bytes:Long,val pending:Long,val skipped:Long,val provisional:Long,val completedAt:Long)
    fun summary():Summary {
        active()
        return readableDatabase.rawQuery("""SELECT count(*),coalesce(sum(bytes),0),coalesce(sum(CASE WHEN verified=0 THEN 1 ELSE 0 END),0),
            (SELECT count(*) FROM dirs WHERE pending=1),(SELECT coalesce(sum(skipped),0) FROM dirs),
            coalesce((SELECT value FROM state WHERE key='completed'),0) FROM files""",null).use {
            it.moveToFirst();Summary(it.getLong(0),it.getLong(1),it.getLong(3),it.getLong(4),it.getLong(2),it.getLong(5))
        }
    }
    private fun seed(progress:(String)->Unit):Boolean {
        if(flag(readableDatabase,"seeded")!=0L)return true
        val root=base.absolutePath+"/"
        val batch=ArrayList<Recovery.Item>(512)
        var checkpoint=flag(readableDatabase,"media_checkpoint")
        fun flush() {
            write {db->
                val parents=HashSet<String>()
                val observedParents=HashMap<String,Boolean>()
                batch.forEach {
                    val p0=parent(it.path)
                    val observed=observedParents.getOrPut(p0){scalar(db,"SELECT count(*) FROM dirs WHERE path=? AND pending=0",arrayOf(p0))>0}
                    if(!observed)put(db,it,false)
                    var p=p0
                    while(p.isNotEmpty()&&parents.add(p))p=parent(p)
                }
                parents.forEach { p->db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending) VALUES(?,?,1)",arrayOf<Any>(p,parent(p))) }
                flag(db,"media_checkpoint",checkpoint)
            }
            batch.clear()
        }
        var count=0L;var last=0L
        val uri=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        try {
            app.contentResolver.query(uri,arrayOf("_data","_size","date_modified","format","_id"),"_id>?",arrayOf(checkpoint.toString()),"_id ASC")?.use { c->
                while(c.moveToNext()) {
                    active()
                    checkpoint=c.getLong(4)
                    val absolute=c.getString(0) ?: continue
                    if(!absolute.startsWith(root)||c.isNull(1)||c.getLong(1)<0||c.getInt(3)==12289)continue
                    val path=absolute.substring(root.length)
                    if(!safe(path))continue
                    batch.add(item(path,c.getLong(1),c.getLong(2)*1000))
                    count++
                    if(batch.size>=512){
                        flush()
                        val now=System.nanoTime()
                        if(now-last>=1_500_000_000L){progress("Android media catalog · "+count+" candidates");last=now}
                        if(scalar(readableDatabase,"SELECT EXISTS(SELECT 1 FROM dirs WHERE pending=1 AND priority>=2)")!=0L)return false
                    }
                }
                flush()
            }
            write{flag(it,"seeded",1)}
        }catch(e:InterruptedException){throw e}
        catch(e:android.database.sqlite.SQLiteException){throw e}
        catch(e:Exception){active();progress("MediaStore unavailable; continuing direct discovery")}
        return true
    }
    fun prioritize(scope:Recovery.SearchScope) {
        if(scope.folder.isEmpty())return
        require(safe(scope.folder))
        write {db->
            val priority=if(scope.recursive)3 else 2
            db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending,priority) VALUES(?,?,1,?)",arrayOf<Any>(scope.folder,parent(scope.folder),priority))
            db.execSQL("UPDATE dirs SET priority=max(priority,?) WHERE path=? AND pending=1",arrayOf<Any>(priority,scope.folder))
            if(scope.recursive)db.execSQL("UPDATE dirs SET priority=3 WHERE pending=1 AND path>=? AND path<?",arrayOf<Any>(scope.folder+"/",scope.folder+"0"))
        }
    }
    fun requestRefresh(scope:Recovery.SearchScope=Recovery.SearchScope()) {
        write {db->
            if(scope.folder.isEmpty() && scope.recursive) {
                db.execSQL("UPDATE dirs SET pending=1,priority=0,revision=revision+1")
                db.execSQL("UPDATE dirs SET priority=1 WHERE path=''")
            }else {
                require(scope.folder.isEmpty()||safe(scope.folder))
                val priority=if(scope.recursive)3 else 2
                if(scope.recursive)db.execSQL("UPDATE dirs SET pending=1,priority=3,revision=revision+1 WHERE path>=? AND path<?",arrayOf<Any>(scope.folder+"/",scope.folder+"0"))
                db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending,priority) VALUES(?,?,1,?)",arrayOf<Any>(scope.folder,parent(scope.folder),priority))
                db.execSQL("UPDATE dirs SET pending=1,priority=max(priority,?),revision=revision+1 WHERE path=?",arrayOf<Any>(priority,scope.folder))
            }
        }
    }
    private fun removeSubtree(db:SQLiteDatabase,path:String) {
        db.delete("files","substr(path,1,?)=?",arrayOf((path.length+1).toString(),path+"/"))
        db.delete("dirs","path=? OR substr(path,1,?)=?",arrayOf(path,(path.length+1).toString(),path+"/"))
    }
    /** One folder as read from disk. [modified] is the folder's own time, read just before its listing. */
    private class Observed(val path:String,val revision:Long,val modified:Long,val listing:Recovery.Directory?)

    /**
     * Publish an observed directory inside the caller's transaction; failed or incomplete listings never imply
     * deletion. True when anything a snapshot reads (file rows, skipped counts) changed.
     */
    private fun observeIn(db:SQLiteDatabase,o:Observed):Boolean {
        val path=o.path
        if(scalar(db,"SELECT COALESCE((SELECT revision FROM dirs WHERE path=?),-1)",arrayOf(path))!=o.revision)return false
        val skippedBefore=scalar(db,"SELECT skipped FROM dirs WHERE path=?",arrayOf(path))
        val listing=o.listing
        if(listing==null) {
            // Unreadable now: its saved files stay, and the next check looks at it again (time 0 = unknown).
            db.execSQL("UPDATE dirs SET pending=0,priority=0,skipped=1,modified=0,listed=? WHERE path=?",arrayOf<Any>(System.currentTimeMillis(),path))
            return skippedBefore!=1L
        }
        val priority=scalar(db,"SELECT priority FROM dirs WHERE path=?",arrayOf(path))
        // Keep verified, unchanged rows in place. REPLACE used to rewrite every file
        // and every secondary index on each launch, even on an unchanged phone.
        val changes=listing.items.associateByTo(HashMap()){it.path}
        val dirs=listing.folders.toHashSet()
        listing.folders.forEach{child->
            db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending,priority) VALUES(?,?,1,?)",arrayOf<Any>(child,path,if(priority>=3)priority else 0))
        }
        val missing=ArrayList<String>()
        db.rawQuery("SELECT path,bytes,modified,verified FROM files WHERE parent=?",arrayOf(path)).use { cursor ->
            while(cursor.moveToNext()) {
                val key=cursor.getString(0)
                val current=changes[key]
                if(current==null) {
                    if(key !in listing.uncertain) missing.add(key)
                } else if(cursor.getInt(3)==1 && current.bytes==cursor.getLong(1) && current.modified==cursor.getLong(2)) {
                    changes.remove(key)
                }
            }
        }
        changes.values.forEach{put(db,it,true)}
        missing.forEach{db.delete("files","path=?",arrayOf(it))}
        val children=ArrayList<String>()
        db.rawQuery("SELECT path FROM dirs WHERE parent=? AND path!=?",arrayOf(path,path)).use {c->
            while(c.moveToNext()){val child=c.getString(0);if(child !in dirs && child !in listing.uncertain)children.add(child)}
        }
        children.forEach{removeSubtree(db,it)}
        db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending) VALUES(?,?,0)",arrayOf<Any>(path,parent(path)))
        // Some entries couldn't be read: keep the time unknown so the next check lists this folder again.
        val modified=if(listing.uncertain.isEmpty())o.modified else 0L
        db.execSQL("UPDATE dirs SET pending=0,priority=0,skipped=?,modified=?,listed=? WHERE path=?",arrayOf<Any>(listing.skipped,modified,System.currentTimeMillis(),path))
        return changes.isNotEmpty()||missing.isNotEmpty()||children.isNotEmpty()||skippedBefore!=listing.skipped
    }
    /** A folder's own time; it moves when anything directly inside it is added, removed or renamed. -1 if unreadable. */
    private fun folderTime(path:String):Long = try {
        Files.readAttributes(File(base,path).toPath(),BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS).lastModifiedTime().toMillis()
    } catch(e:Exception) { -1L }
    /** Read before listing, so a change during the listing still shows next time. A folder changed this very
     *  moment could change again within the same millisecond, so its time is saved as unknown (0). */
    private fun look(path:String,revision:Long):Observed {
        val time=folderTime(path)
        val modified=if(time<=0L||System.currentTimeMillis()-time<RECENT_MS)0L else time
        val listing=try { Recovery.list(base,path) }
        catch(e:InterruptedException){throw e}
        catch(e:Exception){ if(Thread.currentThread().isInterrupted)throw InterruptedException("Cancelled");null }
        return Observed(path,revision,modified,listing)
    }
    /** Folder reads overlap: each waits on storage, not on the processor, and Android's storage layer serves several at once. */
    private fun readers()=java.util.concurrent.Executors.newFixedThreadPool(READERS){r->Thread(r,"catalog-reader").apply{isDaemon=true}}
    private fun <T> runAll(pool:java.util.concurrent.ExecutorService,tasks:List<java.util.concurrent.Callable<T>>):List<T> =
        pool.invokeAll(tasks).map{f->
            try { f.get() } catch(e:java.util.concurrent.ExecutionException) {
                val cause=e.cause
                throw if(cause is InterruptedException) cause else IllegalStateException(cause?.message ?: "Could not read storage",cause)
            }
        }
    /** What the last walk and check cost, for timing lines and the phone status file. */
    data class WalkStats(val folders:Long,val ms:Long,val readMs:Long,val saveMs:Long)
    /** [relisted]: folders listed again only because their turn came (see [checkForChanges]). */
    data class CheckStats(val folders:Int,val changedFolders:Int,val editedFiles:Int,val ms:Long,val relisted:Int=0,val mediaReported:Int=-1)
    @Volatile var lastWalk:WalkStats?=null; private set
    @Volatile var lastCheck:CheckStats?=null; private set
    // Only one census at a time. This must be a private lock, not @Synchronized: SQLiteOpenHelper's
    // getReadableDatabase()/getWritableDatabase() lock the helper itself, so holding `this` for the
    // whole census froze every other catalog read (folder listing totals, search, Largest) until it ended.
    private val populateLock=Any()
    fun populate(progress:(String)->Unit,onCommit:()->Unit):Unit=synchronized(populateLock){populateLocked(progress,onCommit)}
    private fun populateLocked(progress:(String)->Unit,onCommit:()->Unit) {
        active()
        // A pending user-selected folder must not wait for MediaStore enumeration.
        var seeded=false
        var last=0L
        val started=System.nanoTime()
        var folders=0L;var readNs=0L;var saveNs=0L
        val pool=readers()
        try {
            while(true) {
                active()
                val head=readableDatabase.rawQuery("SELECT priority FROM dirs WHERE pending=1 ORDER BY priority DESC,path LIMIT 1",null).use{
                    if(it.moveToFirst())it.getInt(0) else null
                }
                if(!seeded&&(head==null||head<2)){
                    seeded=seed{progress(it);onCommit()}
                    continue
                }
                if(head==null)break
                // Folders read together and saved in one transaction: one commit per folder (each a disk sync)
                // and one folder at a time made ~18k folders take many minutes. A folder someone opened goes
                // in a batch of its own kind, so a long batch never holds it up.
                val floor=if(head>=2)2 else 0
                val batch=readableDatabase.rawQuery("SELECT path,revision FROM dirs WHERE pending=1 AND priority>=? ORDER BY priority DESC,path LIMIT $READ_BATCH",arrayOf(floor.toString())).use{c->
                    buildList{while(c.moveToNext())add(c.getString(0) to c.getLong(1))}
                }
                val t0=System.nanoTime()
                val observed=runAll(pool,batch.map{(path,revision)->java.util.concurrent.Callable{look(path,revision)}})
                val t1=System.nanoTime()
                write(false){db->
                    var changed=false
                    for(o in observed)if(observeIn(db,o))changed=true
                    if(changed)bumpRevision(db)
                }
                folders+=batch.size;readNs+=t1-t0;saveNs+=System.nanoTime()-t1
                val now=System.nanoTime()
                if(head>=2 || now-last>=1_500_000_000L){onCommit();last=now}
            }
            // Not a change to the list itself, so text search and saved snapshots stay valid.
            write(false){flag(it,"completed",System.currentTimeMillis())}
        } finally {
            pool.shutdownNow()
            if(folders>0)lastWalk=WalkStats(folders,(System.nanoTime()-started)/1_000_000,readNs/1_000_000,saveNs/1_000_000)
        }
        onCommit()
    }
    /**
     * Finds what changed since the saved list was made without listing every folder again. A folder's own time
     * moves whenever something directly in it is added, removed or renamed, so only folders whose time moved
     * (or was never saved) are queued to be listed. Editing a file in place doesn't move its folder's time;
     * Android's media index numbers each change it records (its generation), so files it reports changed since
     * the last check are read again one by one. The media index skips some folders (hidden ones, ones marked
     * no-media), so on top of that the [relist] folders listed longest ago are listed again: every folder is
     * looked at within about [ROTATE_SHARE] opens whatever changed. Returns after queueing; [populate] lists.
     */
    fun checkForChanges(relist:Int=-1):CheckStats=synchronized(populateLock){
        active()
        val started=System.nanoTime()
        val known=ArrayList<Triple<String,Long,Long>>()
        // Pages by path: one cursor over tens of thousands of rows refills its window from the first row.
        var after:String?=null
        while(true) {
            val rows=readableDatabase.rawQuery(
                if(after==null)"SELECT path,modified,listed FROM dirs WHERE pending=0 ORDER BY path LIMIT $SNAPSHOT_PAGE"
                else "SELECT path,modified,listed FROM dirs WHERE pending=0 AND path>? ORDER BY path LIMIT $SNAPSHOT_PAGE",
                if(after==null)null else arrayOf(after)).use{c->
                buildList{while(c.moveToNext())add(Triple(c.getString(0),c.getLong(1),c.getLong(2)))}
            }
            known.addAll(rows)
            if(rows.size<SNAPSHOT_PAGE)break
            after=rows.last().first
        }
        val moved=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val pool=readers()
        try {
            runAll(pool,known.chunked(256).map{part->java.util.concurrent.Callable{
                for((path,saved,_) in part) {
                    if(Thread.currentThread().isInterrupted)throw InterruptedException("Cancelled")
                    if(saved<=0L||folderTime(path)!=saved)moved.add(path)
                }
            }})
        } finally { pool.shutdownNow() }
        active()
        val media=mediaChanges()
        // Files the media index saw change, in folders not being listed anyway. The index also renumbers files
        // whose details it merely refreshed, so only those whose size or time differs from the list are read.
        val edits=ArrayList<Recovery.Item>()
        val gone=HashSet<String>()
        val reader=readableDatabase
        media?.files?.forEach{m->
            val p=parent(m.path)
            if(p in moved||p in gone)return@forEach
            val same=reader.rawQuery("SELECT bytes,modified,verified FROM files WHERE path=?",arrayOf(m.path)).use{c->
                c.moveToFirst()&&c.getInt(2)==1&&c.getLong(0)==m.bytes&&c.getLong(1)/1000L==m.seconds
            }
            if(same)return@forEach
            val a=try{Files.readAttributes(File(base,m.path).toPath(),BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)}catch(e:Exception){null}
            if(a==null||!a.isRegularFile)gone.add(p) else edits.add(item(m.path,a.size(),a.lastModifiedTime().toMillis()))
        }
        val turn=if(relist>=0)relist else if(known.isEmpty())0 else maxOf(ROTATE_MIN,known.size/ROTATE_SHARE)
        val due=known.asSequence().filter{it.first !in moved&&it.first !in gone}
            .sortedWith(compareBy({it.third},{it.first})).take(turn).map{it.first}.toList()
        var edited=0
        write(false){db->
            for(path in moved+gone+due)db.execSQL("UPDATE dirs SET pending=1,revision=revision+1 WHERE path=? AND pending=0",arrayOf<Any>(path))
            for(i in edits) {
                val same=db.rawQuery("SELECT bytes,modified,verified FROM files WHERE path=?",arrayOf(i.path)).use{c->
                    if(!c.moveToFirst())null else c.getInt(2)==1&&c.getLong(0)==i.bytes&&c.getLong(1)==i.modified
                }
                when(same) {
                    // Not in the list yet although its folder didn't move: list the folder to be sure.
                    null->db.execSQL("UPDATE dirs SET pending=1,revision=revision+1 WHERE path=? AND pending=0",arrayOf<Any>(parent(i.path)))
                    false->{put(db,i,true);edited++}
                    true->{}
                }
            }
            if(media!=null){flag(db,"media_version",media.version);flag(db,"media_generation",media.generation)}
            if(edited>0)bumpRevision(db)
        }
        CheckStats(known.size,moved.size+gone.size,edited,(System.nanoTime()-started)/1_000_000,due.size,media?.files?.size ?: -1).also{lastCheck=it}
    }
    private class MediaFile(val path:String,val bytes:Long,val seconds:Long)
    private class MediaChanges(val version:Long,val generation:Long,val files:List<MediaFile>)
    /** Paths Android's media index changed since the last check; none on the first check or after it was rebuilt. */
    private fun mediaChanges():MediaChanges? = try {
        val volume=MediaStore.VOLUME_EXTERNAL_PRIMARY
        val version=MediaStore.getVersion(app,volume).hashCode().toLong()
        val generation=MediaStore.getGeneration(app,volume)
        val db=readableDatabase
        val since=flag(db,"media_generation")
        val files=ArrayList<MediaFile>()
        if(since>0L&&flag(db,"media_version")==version&&generation>since) {
            val root=base.absolutePath+"/"
            app.contentResolver.query(MediaStore.Files.getContentUri(volume),arrayOf("_data","_size","date_modified","format"),
                "generation_modified>?",arrayOf(since.toString()),null)?.use{c->
                while(c.moveToNext()) {
                    if(Thread.currentThread().isInterrupted)throw InterruptedException("Cancelled")
                    val absolute=c.getString(0) ?: continue
                    if(!absolute.startsWith(root)||c.getInt(3)==12289)continue // 12289: a folder
                    val path=absolute.substring(root.length)
                    if(safe(path))files.add(MediaFile(path,c.getLong(1),c.getLong(2)))
                }
            }
        }
        MediaChanges(version,generation,files)
    } catch(e:InterruptedException){throw e} catch(e:Exception){null}
    fun isProvisional(item:Recovery.Item):Boolean {
        active()
        return scalar(readableDatabase,"SELECT count(*) FROM files WHERE path=? AND bytes=? AND modified=? AND verified=0",arrayOf(item.path,item.bytes.toString(),item.modified.toString()))>0
    }
    data class Results(val items:List<Recovery.Item>,val matched:Long)
    fun search(expression:String,scope:Recovery.SearchScope,order:Recovery.SortOrder,limit:Int=5000):Results {
        active()
        val pattern=Recovery.NamePattern(expression)
        val conditions=mutableListOf<String>()
        val args=mutableListOf<String>()
        if(!scope.recursive){conditions.add("parent=?");args.add(scope.folder)}
        else if(scope.folder.isNotEmpty()){
            conditions.add("path>=? AND path<?");args.add(scope.folder+"/");args.add(scope.folder+"0")
        }
        // The common extension wildcard uses a B-tree, not a filesystem traversal.
        val extension=Regex("""^\*\.([A-Za-z0-9]+)$""").matchEntire(expression)?.groupValues?.get(1)
        if(extension!=null && extension.none{it.lowercaseChar() in "iks"}){conditions.add("ext=?");args.add(extension.lowercase(java.util.Locale.ROOT))}
        // Let SQLite drop rows that can't match before they cross into Kotlin: one row per match instead
        // of every file on the phone (seconds on a big phone). It only narrows; the matcher below decides.
        else namePrefilter(expression)?.let{conditions.add("path LIKE ? ESCAPE '\\'");args.add(it)}
        val where=if(conditions.isEmpty())"" else " WHERE "+conditions.joinToString(" AND ")
        val sort=when(order){
            Recovery.SortOrder.SIZE_DESC->"bytes DESC,name,path COLLATE NOCASE,path";Recovery.SortOrder.SIZE_ASC->"bytes,name,path COLLATE NOCASE,path"
            Recovery.SortOrder.DATE_DESC->"modified DESC,name,path COLLATE NOCASE,path";Recovery.SortOrder.DATE_ASC->"modified,name,path COLLATE NOCASE,path"
            Recovery.SortOrder.PATH_ASC->"path COLLATE NOCASE,path"
            Recovery.SortOrder.NAME_ASC->"name,path COLLATE NOCASE,path"
            Recovery.SortOrder.NAME_DESC->"name DESC,path COLLATE NOCASE,path"
            Recovery.SortOrder.TYPE_ASC->"ext,name,path COLLATE NOCASE,path"
            Recovery.SortOrder.TYPE_DESC->"ext DESC,name,path COLLATE NOCASE,path"
            else->"path"
        }
        val hits=ArrayList<Recovery.Item>()
        var count=0L;var visited=0L
        readableDatabase.rawQuery("SELECT path,bytes,modified FROM files"+where+" ORDER BY "+sort,args.toTypedArray()).use{c->
            while(c.moveToNext()){
                if(visited++%256L==0L&&Thread.currentThread().isInterrupted)throw InterruptedException()
                val path=c.getString(0)
                if(scope.includes(path)&&pattern.matches(scope.relative(path))){
                    count++
                    if(hits.size<limit)hits.add(item(path,c.getLong(1),c.getLong(2)))
                }
            }
        }
        return Results(hits,count)
    }
    data class FolderTotal(val path:String,val count:Long,val bytes:Long)
    fun folderTotals(folder:String, includeCompletedZero: Boolean = false):List<FolderTotal> {
        active()
        val prefix=if(folder.isEmpty())"" else folder+"/"
        val where=if(folder.isEmpty())"" else " WHERE path>=? AND path<?"
        val args=if(folder.isEmpty())arrayOf("1") else arrayOf((prefix.length+1).toString(),prefix,folder+"0")
        val totals = """
            SELECT ? || substr(tail, 1, instr(tail, '/') - 1) AS path,
                   count(*) AS count, sum(bytes) AS bytes
            FROM (SELECT substr(path, ?) AS tail, bytes FROM files$where)
            WHERE instr(tail, '/') > 0 GROUP BY 1
        """.trimIndent()
        val sql = if (includeCompletedZero) """
            WITH totals AS ($totals)
            SELECT path, count, bytes FROM totals
            UNION ALL
            SELECT d.path, 0, 0 FROM dirs d
            WHERE d.parent = ? AND d.path != '' AND d.pending = 0 AND d.skipped = 0
              AND d.path NOT IN (SELECT path FROM totals)
              AND NOT EXISTS (
                  SELECT 1 FROM dirs child
                  WHERE child.path >= d.path || '/' AND child.path < d.path || '0'
                    AND (child.pending != 0 OR child.skipped != 0)
              )
            ORDER BY 3 DESC
        """.trimIndent() else "$totals ORDER BY 3 DESC"
        val parameters = arrayOf(prefix, *args)
        return readableDatabase.rawQuery(sql, if (includeCompletedZero) parameters + folder else parameters).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(FolderTotal(cursor.getString(0), cursor.getLong(1), cursor.getLong(2)))
            }
        }
    }
    /** Record successful user operations and invalidate in-flight observations of affected parents. */
    fun recordChange(change:FileActions.Change) {
        write {db->
            val old=change.source
            // A replacement created at the same path is resolved by the next direct listing.
            db.delete("files","path=? AND bytes=? AND (modified=? OR (verified=0 AND modified=?))",arrayOf(old.path,old.bytes.toString(),old.modified.toString(),(old.modified/1000L*1000L).toString()))
            change.destination?.let{put(db,it,true)}
            val parents=listOfNotNull(parent(old.path),change.destination?.let{parent(it.path)}).distinct()
            parents.forEach{p->
                db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending,priority) VALUES(?,?,1,2)",arrayOf<Any>(p,parent(p)))
                db.execSQL("UPDATE dirs SET pending=1,priority=max(priority,2),revision=revision+1 WHERE path=?",arrayOf<Any>(p))
            }
        }
    }
    /** Record a deleted folder subtree immediately and schedule parent reconciliation. */
    fun recordFolderDeleted(relPath:String) {
        if(!safe(relPath))return
        write {db->
            removeSubtree(db,relPath)
            val p=parent(relPath)
            db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending,priority) VALUES(?,?,1,2)",arrayOf<Any>(p,parent(p)))
            db.execSQL("UPDATE dirs SET pending=1,priority=max(priority,2),revision=revision+1 WHERE path=?",arrayOf<Any>(p))
        }
    }
    /** Record a moved or renamed folder subtree immediately so folder totals and search update without delay. */
    fun recordFolderMoved(sourcePath:String,destinationPath:String) {
        if(!safe(sourcePath)||!safe(destinationPath))return
        write {db->
            val srcPrefix="$sourcePath/"
            val dstPrefix="$destinationPath/"
            val movedFiles=ArrayList<Recovery.Item>()
            db.rawQuery("SELECT path,bytes,modified FROM files WHERE path>=? AND path<?",arrayOf(srcPrefix,sourcePath+"0")).use { c->
                while(c.moveToNext()) {
                    val oldPath=c.getString(0)
                    if(oldPath.startsWith(srcPrefix)) {
                        val newPath=dstPrefix+oldPath.substring(srcPrefix.length)
                        movedFiles.add(item(newPath,c.getLong(1),c.getLong(2)))
                    }
                }
            }
            removeSubtree(db,sourcePath)
            movedFiles.forEach { put(db,it,true) }
            val parents=listOf(parent(sourcePath),parent(destinationPath),destinationPath).distinct()
            parents.forEach { p->
                db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending,priority) VALUES(?,?,1,2)",arrayOf<Any>(p,parent(p)))
                db.execSQL("UPDATE dirs SET pending=1,priority=max(priority,2),revision=revision+1 WHERE path=?",arrayOf<Any>(p))
            }
        }
    }
    fun largest(limit:Int):List<Recovery.Item> {
        active()
        return readableDatabase.rawQuery("SELECT path,bytes,modified FROM files ORDER BY bytes DESC,path LIMIT ?",arrayOf(limit.toString())).use { c->
            buildList{while(c.moveToNext())add(item(c.getString(0),c.getLong(1),c.getLong(2)))}
        }
    }
    /**
     * Every catalog row in scope, read in short pages. One cursor over ~245k rows is slow on a phone: each
     * time Android refills its 2 MB cursor window it runs the query again from the first row and steps past
     * everything already read, so the reads grow with the square of the row count. Pages that each fit one
     * window, continued from the last key, read every row once.
     */
    fun snapshot(scope:Recovery.SearchScope=Recovery.SearchScope()):Recovery.Snapshot {
        active()
        val start=System.nanoTime()
        val db=readableDatabase
        // Every change to the catalog moves its revision. While another task still holds a snapshot of
        // the same scope and revision (text search keeps one for its whole pass), hand out that one:
        // reading ~245k rows again would only make the same list.
        reusable?.let { shared ->
            if(shared.scope==scope&&shared.revision==flag(db,"revision"))shared.snapshot.get()?.let{return it}
        }
        val items=ArrayList<Recovery.Item>()
        // A folder and everything under it is a range of the path index, so it pages by path; the whole
        // catalog and a single folder (parent index) page by rowid. Each keeps the order it had before.
        val byPath=scope.recursive&&scope.folder.isNotEmpty()
        val sql=when {
            byPath->"SELECT path,bytes,modified,rowid FROM files WHERE path>? AND path<? ORDER BY path LIMIT $SNAPSHOT_PAGE"
            !scope.recursive->"SELECT path,bytes,modified,rowid FROM files WHERE parent=? AND rowid>? ORDER BY rowid LIMIT $SNAPSHOT_PAGE"
            else->"SELECT path,bytes,modified,rowid FROM files WHERE rowid>? ORDER BY rowid LIMIT $SNAPSHOT_PAGE"
        }
        var lastPath=scope.folder+"/"
        var lastRow=0L
        var visited=0L
        // One read-only transaction (WAL: it never blocks the scan's writes) keeps every page on the same
        // committed state, so a row the running scan rewrites (REPLACE gives it a new rowid) isn't read twice.
        val skipped:Long
        val revision:Long
        db.beginTransactionReadOnly()
        try {
            revision=flag(db,"revision")
            while(true) {
                val args=when {
                    byPath->arrayOf(lastPath,scope.folder+"0")
                    !scope.recursive->arrayOf(scope.folder,lastRow.toString())
                    else->arrayOf(lastRow.toString())
                }
                var rows=0
                db.rawQuery(sql,args).use{c->
                    while(c.moveToNext()){
                        if(visited++%256L==0L&&Thread.currentThread().isInterrupted)throw InterruptedException()
                        rows++
                        val p=c.getString(0)
                        lastPath=p
                        lastRow=c.getLong(3)
                        if(scope.includes(p))items.add(item(p,c.getLong(1),c.getLong(2)))
                    }
                }
                if(rows<SNAPSHOT_PAGE)break
                afterSnapshotPageForTest?.invoke()
            }
            // Only the skipped-folder count is needed; summary() would also total every file row.
            skipped=scalar(db,"SELECT coalesce(sum(skipped),0) FROM dirs")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val snapshot=Recovery.Snapshot(base,items,skipped,(System.nanoTime()-start)/1_000_000)
        reusable=SharedSnapshot(scope,revision,java.lang.ref.WeakReference(snapshot))
        return snapshot
    }
    /** The last snapshot, kept only while a task holds it (weakly), with the revision it was read at. */
    private class SharedSnapshot(val scope:Recovery.SearchScope,val revision:Long,val snapshot:java.lang.ref.WeakReference<Recovery.Snapshot>)
    @Volatile private var reusable:SharedSnapshot?=null
    companion object {
        /**
         * A LIKE pattern that every path [Recovery.NamePattern] accepts also satisfies, or null when none
         * narrows anything. It is the search's longest literal run (between * and ?), which must appear
         * somewhere in the full path. SQLite folds case only for ASCII, while the matcher also equates
         * K (Kelvin sign), ſ, İ and ı with k, s and i, so those three letters and every non-ASCII
         * character become a one-character wildcard.
         */
        internal fun namePrefilter(expression:String):String? {
            val term=expression.trim().removePrefix("/")
            val runs=ArrayList<String>()
            val run=StringBuilder()
            fun flush(){if(run.isNotEmpty()){runs.add(run.toString());run.setLength(0)}}
            var i=0
            while(i<term.length) {
                when(val c=term[i]) {
                    '*'->{
                        flush()
                        var j=i
                        while(j+1<term.length&&term[j+1]=='*')j++
                        // "**/" also matches no folder at all, so its slash is not a required literal.
                        if(j>i&&j+1<term.length&&term[j+1]=='/')j++
                        i=j
                    }
                    '?'->flush()
                    else->run.append(c)
                }
                i++
            }
            flush()
            val best=runs.maxByOrNull{it.length}?:return null
            if(best.any{it.isSurrogate()})return null
            var literal=0
            val pattern=buildString(best.length+2) {
                append('%')
                for(ch in best) when {
                    ch.code>=128||ch.lowercaseChar() in "iks"->append('_')
                    ch=='\\'||ch=='%'||ch=='_'->{append('\\').append(ch);literal++}
                    else->{append(ch);literal++}
                }
                append('%')
            }
            return if(literal==0)null else pattern
        }
        /** Rows per snapshot page: well inside one 2 MB cursor window even for long paths. */
        internal const val SNAPSHOT_PAGE=4000
        /** Folders read and saved together, and how many are read at once. */
        internal const val READ_BATCH=96
        internal const val READERS=4
        /** Each open lists again at least [ROTATE_MIN] folders, or 1/[ROTATE_SHARE] of them, longest-ago first. */
        internal const val ROTATE_MIN=200
        internal const val ROTATE_SHARE=24
        /** A folder whose time is this recent is saved as unknown, so the next check lists it again. */
        private const val RECENT_MS=2_000L
        @Volatile internal var afterSnapshotPageForTest:(()->Unit)?=null
        @Volatile private var instance:FileCatalog?=null
        fun get(context:Context):FileCatalog=instance ?: synchronized(this){instance ?: FileCatalog(context).also{instance=it}}
        internal fun resetForTest() { synchronized(this) { instance?.close(); instance = null } }
    }
}
