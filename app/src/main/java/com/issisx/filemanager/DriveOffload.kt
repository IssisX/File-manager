package com.issisx.filemanager

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.RandomAccessFile
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/** User-authorized Drive API; no server, no client secret, no persistent OAuth token. */
class DriveOffload(private val token:String,private val journal:OffloadJournal) {
    companion object {
        const val SCOPE="https://www.googleapis.com/auth/drive.file"
        private const val API="https://www.googleapis.com/drive/v3"
        private const val UPLOAD="https://www.googleapis.com/upload/drive/v3/files"
        private const val FIELDS="id,name,size,sha256Checksum,trashed,ownedByMe,capabilities(canDownload)"
        private const val CHUNK=8*1024*1024
        fun active(){if(Thread.currentThread().isInterrupted)throw InterruptedException("Cancelled")}
        fun hash(root:File,item:Recovery.Item):String {
            val file=FileActions.validatedSource(root,item)
            val digest=MessageDigest.getInstance("SHA-256")
            var count=0L
            file.inputStream().buffered().use{input->
                val bytes=ByteArray(256*1024)
                while(true){active();val n=input.read(bytes);if(n<0)break;digest.update(bytes,0,n);count+=n}
            }
            require(count==item.bytes){"Local size changed"}
            FileActions.validatedSource(root,item)
            return digest.digest().joinToString(""){"%02x".format(it)}
        }
        fun matches(meta:JSONObject,id:String,bytes:Long,sha:String):Boolean =
            meta.optString("id")==id && meta.has("trashed") && !meta.optBoolean("trashed",true) &&
                meta.optBoolean("ownedByMe",false) && meta.optJSONObject("capabilities")?.optBoolean("canDownload",false)==true &&
                meta.optString("size").toLongOrNull()==bytes && sha.matches(Regex("[0-9a-f]{64}")) &&
                meta.optString("sha256Checksum").equals(sha,true)
    }
    data class Account(val id:String,val email:String)
    private data class Response(val code:Int,val body:String,val location:String?,val range:String?)
    private fun request(url:String,method:String="GET",headers:Map<String,String> = emptyMap(),body:ByteArray?=null):Response {
        active()
        val target=URL(url)
        require(target.protocol=="https" && target.host=="www.googleapis.com" && target.port in setOf(-1,443) && target.userInfo==null){"Unexpected Drive endpoint"}
        val c=target.openConnection() as HttpsURLConnection
        try {
            c.instanceFollowRedirects=false;c.connectTimeout=15000;c.readTimeout=60000;c.requestMethod=method
            c.setRequestProperty("Authorization","Bearer "+token)
            headers.forEach{(k,v)->c.setRequestProperty(k,v)}
            if(body!=null){c.doOutput=true;c.setFixedLengthStreamingMode(body.size);c.outputStream.use{it.write(body)}}
            val status=c.responseCode
            val data=if(status in 200..299)c.inputStream?.use{Content.bounded(it,512*1024)} else null
            return Response(status,data?.toString(Charsets.UTF_8).orEmpty(),c.getHeaderField("Location"),c.getHeaderField("Range"))
        } finally{c.disconnect()}
    }
    private fun ok(r:Response):JSONObject {
        require(r.code in 200..299){"Drive HTTP "+r.code+"; originals retained. Check authorization, network and available Drive quota."}
        return JSONObject(r.body)
    }
    private fun id(value:String):String {require(value.matches(Regex("[A-Za-z0-9_-]{1,200}"))){"Invalid Drive file ID"};return value}
    fun account():Account {
        val user=ok(request(API+"/about?fields=user(permissionId,emailAddress)")).getJSONObject("user")
        val account=Account(user.getString("permissionId"),user.getString("emailAddress"))
        require(account.id.isNotBlank()&&account.email.isNotBlank()){"Drive account identity unavailable"}
        return account
    }
    private fun metadata(remote:String):JSONObject? {
        val r=request(API+"/files/"+id(remote)+"?fields="+FIELDS)
        return if(r.code==404)null else ok(r)
    }
    private fun newId()=id(ok(request(API+"/files/generateIds?count=1&space=drive")).getJSONArray("ids").getString(0))
    private fun begin(item:Recovery.Item,entry:OffloadJournal.Entry):String {
        val meta=JSONObject().put("id",entry.remote).put("name",item.file.name)
            .put("description","File Manager offload. Original relative path: "+item.path)
            .put("mimeType","application/octet-stream")
        val r=request(UPLOAD+"?uploadType=resumable&fields="+FIELDS,"POST",mapOf(
            "Content-Type" to "application/json; charset=UTF-8","X-Upload-Content-Type" to "application/octet-stream",
            "X-Upload-Content-Length" to item.bytes.toString()),meta.toString().toByteArray(Charsets.UTF_8))
        require(r.code in 200..299){"Drive upload initialization HTTP "+r.code}
        return r.location ?: error("Drive did not provide upload session")
    }
    private fun offset(r:Response,total:Long):Long {
        val range=r.range ?: return 0L
        val last=Regex("^bytes=0-([0-9]+)$").matchEntire(range)?.groupValues?.get(1)?.toLongOrNull()
            ?: error("Invalid Drive upload range")
        require(last in 0 until total){"Invalid Drive offset"}
        return last+1
    }
    fun upload(root:File,item:Recovery.Item,account:Account,progress:(Long,Long)->Unit):OffloadJournal.Entry {
        val sha=hash(root,item)
        var entry=journal.find(account.id,item,sha) ?: OffloadJournal.Entry(account.id,item.path,item.bytes,item.modified,sha,newId(),"",false,false).also{journal.save(it)}
        var meta=metadata(entry.remote)
        if(meta==null) {
            var session=entry.session
            var position=0L
            var completed=false
            if(session.isNotEmpty()){
                val probe=request(session,"PUT",mapOf("Content-Range" to "bytes */"+item.bytes),byteArrayOf())
                when(probe.code){
                    200,201->completed=true
                    308->position=offset(probe,item.bytes)
                    404,410->{session="";position=0}
                    else->error("Drive resume HTTP "+probe.code)
                }
            }
            if(!completed){
                if(session.isEmpty()){
                    session=begin(item,entry);entry=entry.copy(session=session);journal.save(entry)
                }
                val file=FileActions.validatedSource(root,item)
                RandomAccessFile(file,"r").use{input->
                    input.seek(position)
                    if(item.bytes==0L){
                        val response=request(session,"PUT",mapOf("Content-Type" to "application/octet-stream"),byteArrayOf())
                        require(response.code in 200..299){"Drive empty upload HTTP "+response.code}
                        completed=true
                    }
                    while(position<item.bytes){
                        active()
                        val data=ByteArray(minOf(CHUNK.toLong(),item.bytes-position).toInt())
                        input.readFully(data)
                        val end=position+data.size-1
                        val response=request(session,"PUT",mapOf("Content-Type" to "application/octet-stream","Content-Range" to "bytes "+position+"-"+end+"/"+item.bytes),data)
                        when(response.code){
                            200,201->{require(end+1==item.bytes){"Premature upload completion"};position=item.bytes;completed=true}
                            308->{val next=offset(response,item.bytes);require(next>position&&next<=end+1){"Upload made no confirmed progress"};position=next;input.seek(position)}
                            else->error("Drive chunk HTTP "+response.code+"; retry to resume")
                        }
                        progress(position,item.bytes)
                    }
                }
                require(completed){"Drive has not confirmed completion"}
            }
            meta=metadata(entry.remote)
        }
        require(meta!=null&&matches(meta,entry.remote,item.bytes,sha)){"Drive SHA-256, size or download access not verified; original retained"}
        require(hash(root,item)==sha){"Local content changed during transfer; original retained"}
        entry=entry.copy(verified=true,session="",removed=false)
        journal.save(entry)
        return entry
    }
    /** Fetch server metadata again and rehash local contents before an explicitly authorized delete. */
    fun removeVerified(root:File,account:Account,item:Recovery.Item,entry:OffloadJournal.Entry):FileActions.Change {
        require(entry.verified&&!entry.removed&&entry.account==account.id&&entry.path==item.path&&entry.bytes==item.bytes&&entry.modified==item.modified){"No matching verified receipt"}
        require(hash(root,item)==entry.sha){"Local content changed; original retained"}
        val meta=metadata(entry.remote) ?: error("Drive copy missing; original retained")
        require(matches(meta,entry.remote,entry.bytes,entry.sha)){"Drive copy changed, trashed or unavailable; original retained"}
        check(android.os.Environment.isExternalStorageManager()){"Local permission revoked"}
        return FileActions.delete(root,item)
    }
}
class OffloadJournal(context:Context):SQLiteOpenHelper(context.applicationContext,"drive_offload.db",null,1) {
    data class Entry(val account:String,val path:String,val bytes:Long,val modified:Long,val sha:String,val remote:String,val session:String,val verified:Boolean,val removed:Boolean)
    override fun onCreate(db:SQLiteDatabase){
        db.execSQL("CREATE TABLE transfers(account TEXT NOT NULL,path TEXT NOT NULL,bytes INTEGER NOT NULL,modified INTEGER NOT NULL,sha TEXT NOT NULL,remote TEXT NOT NULL,session TEXT NOT NULL,verified INTEGER NOT NULL,removed INTEGER NOT NULL,PRIMARY KEY(account,path,bytes,modified,sha))")
    }
    override fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int){error("Unsupported offload journal migration")}
    private fun read(c:android.database.Cursor)=Entry(c.getString(0),c.getString(1),c.getLong(2),c.getLong(3),c.getString(4),c.getString(5),c.getString(6),c.getInt(7)!=0,c.getInt(8)!=0)
    fun find(account:String,item:Recovery.Item,sha:String):Entry?=readableDatabase.rawQuery("SELECT * FROM transfers WHERE account=? AND path=? AND bytes=? AND modified=? AND sha=?",arrayOf(account,item.path,item.bytes.toString(),item.modified.toString(),sha)).use{if(it.moveToFirst())read(it)else null}
    fun receipts(account:String):List<Entry> = readableDatabase.rawQuery("SELECT * FROM transfers WHERE account=? ORDER BY removed,verified DESC,bytes DESC",arrayOf(account)).use{c->buildList{while(c.moveToNext())add(read(c))}}
    fun save(entry:Entry){
        val e=entry
        val values=ContentValues().apply{put("account",e.account);put("path",e.path);put("bytes",e.bytes);put("modified",e.modified);put("sha",e.sha);put("remote",e.remote);put("session",e.session);put("verified",if(e.verified)1 else 0);put("removed",if(e.removed)1 else 0)}
        check(writableDatabase.insertWithOnConflict("transfers",null,values,SQLiteDatabase.CONFLICT_REPLACE)!=-1L){"Could not save transfer receipt"}
    }
}
