package com.issisx.filemanager

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/** Durable shared-storage metadata. MediaStore supplies provisional entries; direct directory reads own reconciliation. */
class FileCatalog(context:Context):SQLiteOpenHelper(context.applicationContext,"file_catalog.db",null,1) {
    private val app=context.applicationContext
    private val base by lazy { Environment.getExternalStorageDirectory().canonicalFile }
    init { setWriteAheadLoggingEnabled(true) }
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE files(path TEXT PRIMARY KEY,parent TEXT NOT NULL,name TEXT NOT NULL,ext TEXT NOT NULL,bytes INTEGER NOT NULL,modified INTEGER NOT NULL,verified INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX file_parent ON files(parent)")
        db.execSQL("CREATE INDEX file_size ON files(bytes DESC,path)")
        db.execSQL("CREATE TABLE dirs(path TEXT PRIMARY KEY,parent TEXT NOT NULL DEFAULT '',pending INTEGER NOT NULL,priority INTEGER NOT NULL DEFAULT 0,skipped INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX dir_parent ON dirs(parent)")
        db.execSQL("CREATE INDEX file_name ON files(name,path)")
        db.execSQL("CREATE INDEX file_ext ON files(ext)")
        db.execSQL("CREATE INDEX dir_queue ON dirs(pending,priority DESC,path)")
        db.execSQL("CREATE TABLE state(key TEXT PRIMARY KEY,value INTEGER NOT NULL)")
        db.execSQL("INSERT INTO dirs(path,pending) VALUES('',1)")
    }
    override fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int) { error("Unsupported catalog migration") }
    private fun active() {
        if(Thread.currentThread().isInterrupted)throw InterruptedException("Cancelled")
        check(Environment.isExternalStorageManager()){"Storage permission unavailable"}
    }
    private inline fun <T> write(block:(SQLiteDatabase)->T):T {
        val db=writableDatabase
        db.beginTransactionNonExclusive()
        try { active();val result=block(db);db.setTransactionSuccessful();return result }
        finally {db.endTransaction()}
    }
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
    data class Summary(val count:Long,val bytes:Long,val pending:Long,val skipped:Long,val provisional:Long,val completedAt:Long)
    fun summary():Summary {
        active()
        return readableDatabase.rawQuery("""SELECT count(*),coalesce(sum(bytes),0),coalesce(sum(CASE WHEN verified=0 THEN 1 ELSE 0 END),0),
            (SELECT count(*) FROM dirs WHERE pending=1),(SELECT coalesce(sum(skipped),0) FROM dirs),
            coalesce((SELECT value FROM state WHERE key='completed'),0) FROM files""",null).use {
            it.moveToFirst();Summary(it.getLong(0),it.getLong(1),it.getLong(3),it.getLong(4),it.getLong(2),it.getLong(5))
        }
    }
    private fun seed(progress:(String)->Unit) {
        if(flag(readableDatabase,"seeded")!=0L)return
        val root=base.absolutePath+"/"
        val batch=ArrayList<Recovery.Item>(512)
        fun flush() {
            if(batch.isEmpty())return
            write {db->
                val parents=HashSet<String>()
                batch.forEach {
                    put(db,it,false)
                    var p=parent(it.path)
                    while(p.isNotEmpty()&&parents.add(p))p=parent(p)
                }
                parents.forEach { p->db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending) VALUES(?,?,1)",arrayOf<Any>(p,parent(p))) }
            }
            batch.clear()
        }
        var count=0L;var last=0L
        val uri=MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        try {
            app.contentResolver.query(uri,arrayOf("_data","_size","date_modified","format"),null,null,null)?.use { c->
                while(c.moveToNext()) {
                    active()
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
                    }
                }
                flush()
            }
            write{flag(it,"seeded",1)}
        }catch(e:InterruptedException){throw e}
        catch(e:android.database.sqlite.SQLiteException){throw e}
        catch(e:Exception){active();progress("MediaStore unavailable; continuing direct discovery")}
    }
    fun prioritize(scope:Recovery.SearchScope) {
        if(scope.folder.isEmpty())return
        require(safe(scope.folder))
        write {db->
            db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending,priority) VALUES(?,?,1,3)",arrayOf<Any>(scope.folder,parent(scope.folder)))
            db.execSQL("UPDATE dirs SET priority=3 WHERE path=? AND pending=1",arrayOf<Any>(scope.folder))
            if(scope.recursive)db.execSQL("UPDATE dirs SET priority=2 WHERE pending=1 AND substr(path,1,?)=?",arrayOf<Any>(scope.folder.length+1,scope.folder+"/"))
        }
    }
    fun requestRefresh(scope:Recovery.SearchScope=Recovery.SearchScope()) {
        write {db->
            if(scope.folder.isEmpty() && scope.recursive) {
                db.execSQL("UPDATE dirs SET pending=1,priority=0")
                db.execSQL("UPDATE dirs SET priority=2 WHERE path=''")
            }else {
                require(scope.folder.isEmpty()||safe(scope.folder))
                if(scope.recursive)db.execSQL("UPDATE dirs SET pending=1,priority=1 WHERE substr(path,1,?)=?",arrayOf<Any>(scope.folder.length+1,scope.folder+"/"))
                db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending,priority) VALUES(?,?,1,2)",arrayOf<Any>(scope.folder,parent(scope.folder)))
                db.execSQL("UPDATE dirs SET pending=1,priority=2 WHERE path=?",arrayOf<Any>(scope.folder))
            }
        }
    }
    private fun removeSubtree(db:SQLiteDatabase,path:String) {
        db.delete("files","substr(path,1,?)=?",arrayOf((path.length+1).toString(),path+"/"))
        db.delete("dirs","path=? OR substr(path,1,?)=?",arrayOf(path,(path.length+1).toString(),path+"/"))
    }
    /** Publish an observed directory atomically; failed or incomplete listings never imply deletion. */
    fun observe(path:String,listing:Recovery.Directory,enqueueChildren:Boolean=true) {
        write {db->
            val names=listing.items.mapTo(HashSet()){it.path}
            val dirs=listing.folders.toHashSet()
            listing.items.forEach{put(db,it,true)}
            listing.folders.forEach{child->
                db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending) VALUES(?,?,?)",arrayOf<Any>(child,path,if(enqueueChildren)1 else 0))
            }
            if(listing.skipped==0L) {
                val missing=ArrayList<String>()
                db.rawQuery("SELECT path FROM files WHERE parent=?",arrayOf(path)).use {c->while(c.moveToNext())if(c.getString(0) !in names)missing.add(c.getString(0))}
                missing.forEach{db.delete("files","path=?",arrayOf(it))}
                val children=ArrayList<String>()
                db.rawQuery("SELECT path FROM dirs WHERE parent=? AND path!=?",arrayOf(path,path)).use {c->
                    while(c.moveToNext()){val child=c.getString(0);if(child !in dirs)children.add(child)}
                }
                children.forEach{removeSubtree(db,it)}
            }
            db.execSQL("INSERT OR IGNORE INTO dirs(path,parent,pending) VALUES(?,?,0)",arrayOf<Any>(path,parent(path)))
            db.execSQL("UPDATE dirs SET pending=0,priority=0,skipped=? WHERE path=?",arrayOf<Any>(listing.skipped,path))
        }
    }
    @Synchronized fun populate(progress:(String)->Unit,onCommit:()->Unit) {
        active()
        seed{progress(it);onCommit()}
        var last=0L
        while(true) {
            active()
            val path=readableDatabase.rawQuery("SELECT path FROM dirs WHERE pending=1 ORDER BY priority DESC,path LIMIT 1",null).use{if(it.moveToFirst())it.getString(0) else null} ?: break
            val listing=try {Recovery.list(base,path)}
            catch(e:InterruptedException){throw e}
            catch(e:Exception){
                active()
                write{it.execSQL("UPDATE dirs SET pending=0,priority=0,skipped=1 WHERE path=?",arrayOf<Any>(path))}
                null
            }
            if(listing!=null)observe(path,listing)
            val now=System.nanoTime()
            if(now-last>=1_500_000_000L){onCommit();last=now}
        }
        write{flag(it,"completed",System.currentTimeMillis())}
        onCommit()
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
        val where=if(conditions.isEmpty())"" else " WHERE "+conditions.joinToString(" AND ")
        val sort=when(order){
            Recovery.SortOrder.SIZE_DESC->"bytes DESC,name,path COLLATE NOCASE,path";Recovery.SortOrder.SIZE_ASC->"bytes,name,path COLLATE NOCASE,path"
            Recovery.SortOrder.DATE_DESC->"modified DESC,name,path COLLATE NOCASE,path";Recovery.SortOrder.DATE_ASC->"modified,name,path COLLATE NOCASE,path"
            Recovery.SortOrder.PATH_ASC->"path COLLATE NOCASE,path"
            Recovery.SortOrder.NAME_ASC->"name,path COLLATE NOCASE,path"
            Recovery.SortOrder.NAME_DESC->"name DESC,path COLLATE NOCASE,path"
            Recovery.SortOrder.TYPE_ASC->"ext,name,path COLLATE NOCASE,path"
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
    fun folderTotals(folder:String):List<FolderTotal> {
        active()
        val prefix=if(folder.isEmpty())"" else folder+"/"
        val where=if(folder.isEmpty())"" else " WHERE path>=? AND path<?"
        val args=if(folder.isEmpty())arrayOf("1") else arrayOf((prefix.length+1).toString(),prefix,folder+"0")
        return readableDatabase.rawQuery("SELECT substr(tail,1,instr(tail,'/')-1),count(*),sum(bytes) FROM (SELECT substr(path,?) AS tail,bytes FROM files"+where+") WHERE instr(tail,'/')>0 GROUP BY 1 ORDER BY 3 DESC",args).use{cursor->
            buildList{while(cursor.moveToNext())add(FolderTotal(prefix+cursor.getString(0),cursor.getLong(1),cursor.getLong(2)))}
        }
    }
    fun largest(limit:Int):List<Recovery.Item> {
        active()
        return readableDatabase.rawQuery("SELECT path,bytes,modified FROM files ORDER BY bytes DESC,path LIMIT ?",arrayOf(limit.toString())).use { c->
            buildList{while(c.moveToNext())add(item(c.getString(0),c.getLong(1),c.getLong(2)))}
        }
    }
    fun snapshot(scope:Recovery.SearchScope=Recovery.SearchScope()):Recovery.Snapshot {
        active()
        val start=System.nanoTime()
        val items=ArrayList<Recovery.Item>()
        readableDatabase.rawQuery("SELECT path,bytes,modified FROM files",null).use{c->
            while(c.moveToNext()){if(Thread.currentThread().isInterrupted)throw InterruptedException()
                val p=c.getString(0);if(scope.includes(p))items.add(item(p,c.getLong(1),c.getLong(2)))}
        }
        return Recovery.Snapshot(base,items,summary().skipped,(System.nanoTime()-start)/1_000_000)
    }
    companion object {
        @Volatile private var instance:FileCatalog?=null
        fun get(context:Context):FileCatalog=instance ?: synchronized(this){instance ?: FileCatalog(context).also{instance=it}}
    }
}
