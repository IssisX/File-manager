package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.InputType
import android.widget.*
import androidx.core.content.FileProvider
import java.util.concurrent.Executors

class RecoveryActivity:Activity() {
    private val worker=Executors.newSingleThreadExecutor()
    private lateinit var status:TextView
    private lateinit var filter:EditText
    private lateinit var cards:LinearLayout
    private lateinit var index:Index
    private val buttons=mutableListOf<Button>()
    private var snapshot:Recovery.Snapshot?=null
    private var busy=false
    @Volatile private var running:Thread?=null
    private var apiKey=""
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        index=Index(applicationContext)
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(16,16,16,16) }
        setContentView(root)
        root.addView(TextView(this).apply { text="Storage recovery"; textSize=24f })
        status=TextView(this).apply { text="Scan shared storage. Nothing is deleted."; textSize=15f }; root.addView(status)
        fun row(vararg entries:Pair<String,()->Unit>) {
            val bar=LinearLayout(this)
            entries.forEach { (label,action) ->
                val b=Button(this).apply { text=label; setOnClickListener { if(!busy) action() } }
                buttons.add(b); bar.addView(b,LinearLayout.LayoutParams(0,-2,1f))
            }
            root.addView(bar)
        }
        row("Scan device" to { scan() },"Largest folders" to { folders() })
        row("Exact copies" to { duplicates() },"Haiku groups" to { group() })
        filter=EditText(this).apply { hint="Filter paths (optional)"; setSingleLine(true) }; root.addView(filter)
        row("Largest files" to { largest() })
        val stop=Button(this).apply { text="Cancel current task"; setOnClickListener { running?.interrupt() } }; root.addView(stop)
        val scroll=ScrollView(this); cards=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        scroll.addView(cards); root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
    }
    private fun bytes(n:Long):String=android.text.format.Formatter.formatFileSize(this,n)
    private fun granted()=Environment.isExternalStorageManager()
    private fun allowed():Boolean {
        if(granted()) return true
        status.text="Grant all-files access, then press Scan device again. Protected app data remains excluded."
        startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,Uri.parse("package:"+packageName)))
        return false
    }
    private fun scan() {
        if(!allowed()) return
        snapshot=null; cards.removeAllViews()
        runTask {
            val result=Recovery.scan(Environment.getExternalStorageDirectory()){ update(it) }
            check(granted()) { "Storage access revoked" }
            ui { snapshot=result; largest(); status.text=result.items.size.toString()+" files · "+bytes(result.bytes)+" logical bytes · "+result.skipped+" skipped paths · "+result.elapsedMs+" ms" }
        }
    }
    private fun current():Recovery.Snapshot? {
        if(!granted()) { status.text="Storage access unavailable"; return null }
        return snapshot.also { if(it==null) status.text="Scan device first" }
    }
    private fun matches(s:Recovery.Snapshot):List<Recovery.Item> {
        val q=filter.text.toString().trim()
        return s.items.filter { q.isEmpty() || it.path.contains(q,true) }.sortedByDescending { it.bytes }
    }
    private fun section(title:String,body:String,items:List<Recovery.Item> = emptyList()) {
        cards.addView(TextView(this).apply { text=title; textSize=18f; setPadding(4,14,4,2) })
        cards.addView(TextView(this).apply { text=body; textSize=14f; setTextIsSelectable(true); setPadding(4,2,4,8) })
        if(items.isNotEmpty() && items.size<=40) cards.addView(Button(this).apply { text="Share "+items.size+" files / Drive"; setOnClickListener { if(!busy) share(items) } })
    }
    private fun largest() {
        val s=current() ?: return
        val items=matches(s)
        cards.removeAllViews()
        section("Largest files","Showing "+minOf(100,items.size)+" of "+items.size+" matching paths. "+bytes(items.sumOf { it.bytes })+" logical bytes.")
        items.take(100).forEach { item -> section(bytes(item.bytes),item.path,listOf(item)) }
    }
    private fun folders() {
        val s=current() ?: return
        val grouped=matches(s).groupBy { it.path.substringBeforeLast('/',"(root)") }
        cards.removeAllViews()
        section("Largest direct folders","Totals include direct files only, not descendant directories.")
        grouped.entries.sortedByDescending { it.value.sumOf { item->item.bytes } }.take(100).forEach { (path,items) ->
            section(bytes(items.sumOf { it.bytes })+" · "+items.size+" files",path,items)
        }
    }
    private fun duplicates() {
        val s=current() ?: return
        cards.removeAllViews()
        runTask {
            val result=Recovery.duplicates(s){ update(it) }
            check(granted())
            ui {
                section("Exact-copy candidates",result.groups.size.toString()+" groups · "+bytes(result.groups.sumOf { it.potentialBytes })+" potential logical savings. Retain at least one copy; dependency and backup status not verified.")
                result.groups.take(100).forEach { g -> section(bytes(g.potentialBytes)+" potential",g.members.joinToString("\n"){it.path}) }
                status.text="Hashed "+bytes(result.hashedBytes)+" · "+result.unreadable+" failed · "+result.elapsedMs+" ms · files ≥ 1 MiB"
            }
        }
    }
    private fun group() {
        val s=current() ?: return
        val items=matches(s).take(40)
        if(items.isEmpty()) { status.text="No matching paths"; return }
        runTask {
            val candidates=items.map { item ->
                if(Thread.currentThread().isInterrupted) throw InterruptedException()
                val excerpt=try {
                    check(Recovery.unchanged(item))
                    index.localExcerpt(item.file)
                } catch(e:InterruptedException) { throw e }
                catch(e:Exception) { "" }
                check(Recovery.unchanged(item)) { "Files changed; rescan" }
                Haiku.Candidate(item.path,excerpt,item.bytes)
            }
            val plan=Haiku.prepare("Find related files and useful storage recovery groups",candidates)
            ui { preview(plan,items) }
        }
    }
    private fun preview(plan:Haiku.Plan,items:List<Recovery.Item>) {
        val content=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(16,8,16,8) }
        val key=EditText(this).apply { hint="Anthropic API key"; inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; setText(apiKey) }
        content.addView(key)
        val scroll=ScrollView(this)
        scroll.addView(TextView(this).apply { text=plan.payload; setTextIsSelectable(true); textSize=12f })
        content.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        val dialog=AlertDialog.Builder(this).setTitle("Review exact Haiku request")
            .setMessage("Sends "+items.size+" paths and bounded excerpts to Anthropic. API charges apply. The key stays in this session.")
            .setView(content).setNegativeButton("Cancel",null).setPositiveButton("Approve API call"){_,_->
                apiKey=key.text.toString().trim()
                if(apiKey.isBlank()) { status.text="API key required"; return@setPositiveButton }
                val token=apiKey
                cards.removeAllViews()
                runTask {
                    check(granted())
                    val result=Haiku.execute(plan,token)
                    check(granted())
                    ui {
                        section("AI review groups","Grouped the selected "+items.size+" largest matching files only. Suggestions are not proof that a file is disposable.")
                        result.groups.forEach { group ->
                            val members=group.refs.map { items[it-1] }
                            section(group.title+" · "+bytes(members.sumOf { it.bytes }),group.reason+"\n"+members.joinToString("\n"){it.path},members)
                        }
                        status.text="Haiku "+result.elapsedMs+" ms · "+result.usage
                    }
                }
            }.create()
        dialog.show()
        dialog.window?.setLayout(-1,-1)
    }
    private fun share(items:List<Recovery.Item>) {
        if(!granted()) return
        AlertDialog.Builder(this).setTitle("Share copies")
            .setMessage("Send "+items.size+" files ("+bytes(items.sumOf { it.bytes })+") to an app you select, such as Google Drive. This does not verify upload or remove local files.")
            .setNegativeButton("Cancel",null).setPositiveButton("Choose app"){_,_->
                try {
                    check(items.all(Recovery::unchanged)) { "Files changed; rescan first" }
                    val uris=ArrayList(items.map { FileProvider.getUriForFile(this,packageName+".recovery",it.file) })
                    val intent=Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type="*/*"; putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris)
                        clipData=ClipData.newRawUri("Files",uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent,"Share copies"))
                } catch(e:Exception) { status.text="Share failed: "+e.message }
            }.show()
    }
    private fun ui(action:()->Unit) { runOnUiThread { if(!isDestroyed) action() } }
    private fun update(message:String) { ui { status.text=message } }
    private fun runTask(action:()->Unit) {
        if(busy) return
        busy=true; buttons.forEach { it.isEnabled=false }; status.text="Working"
        worker.execute {
            running=Thread.currentThread()
            try { action() } catch(e:InterruptedException) { update("Cancelled") }
            catch(e:Exception) { update("Error: "+(e.message ?: e.javaClass.simpleName)) }
            finally { running=null; Thread.interrupted(); ui { busy=false; buttons.forEach { it.isEnabled=true } } }
        }
    }
    override fun onDestroy() {
        running?.interrupt(); apiKey=""; worker.execute { index.dispose() }; worker.shutdown()
        super.onDestroy()
    }
}
