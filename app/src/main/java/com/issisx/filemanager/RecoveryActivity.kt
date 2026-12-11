package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class RecoveryActivity:Activity() {
    private val worker=Executors.newSingleThreadExecutor()
    private lateinit var index:Index
    private lateinit var keys:ApiKeyStore
    private lateinit var root:LinearLayout
    private lateinit var status:TextView
    private lateinit var title:TextView
    private lateinit var content:LinearLayout
    private lateinit var scroll:ScrollView
    private lateinit var query:EditText
    private lateinit var searchBar:LinearLayout
    private lateinit var selectionBar:LinearLayout
    private lateinit var selectionLabel:TextView
    private lateinit var cancel:Button
    private val tabs=linkedMapOf<String,Button>()
    private val locked=mutableListOf<View>()
    private var snapshot:Recovery.Snapshot?=null
    private var catalog:Catalog?=null
    private var busy=false
    @Volatile private var running:Thread?=null
    private var page="Home"
    private var folder=""
    private var sizeSort=false
    private var limit=80
    private var localHits=emptyList<Match>()
    private var searchTerm=""
    private var searchDetail=""
    private var aiGroups=emptyList<ReviewGroup>()
    private var groupDetail=""
    private var openedGroup:ReviewGroup?=null
    private var duplicates:Recovery.DuplicateScan?=null
    private var indexStats:Index.Stats?=null
    private val selected=linkedMapOf<String,Recovery.Item>()
    private val bg=Color.rgb(12,18,29)
    private val surface=Color.rgb(23,34,51)
    private val raised=Color.rgb(31,45,64)
    private val line=Color.rgb(43,57,76)
    private val ink=Color.rgb(235,241,249)
    private val muted=Color.rgb(159,177,198)
    private val accent=Color.rgb(125,226,207)
    private val darkInk=Color.rgb(15,35,36)
    private val settings by lazy { getSharedPreferences("recovery_ui",MODE_PRIVATE) }

    private data class Match(val item:Recovery.Item,val evidence:String="",val part:String="")
    private data class ReviewGroup(val name:String,val reason:String,val members:List<Recovery.Item>)
    private data class Catalog(
        val byPath:Map<String,Recovery.Item>,
        val folders:Map<String,List<String>>,
        val files:Map<String,List<Recovery.Item>>,
        val totals:Map<String,Long>,
        val counts:Map<String,Int>
    ) {
        companion object {
            fun build(s:Recovery.Snapshot):Catalog {
                val folders=mutableMapOf<String,MutableSet<String>>()
                val files=mutableMapOf<String,MutableList<Recovery.Item>>()
                val totals=mutableMapOf<String,Long>()
                val counts=mutableMapOf<String,Int>()
                for(item in s.items) {
                    if(Thread.currentThread().isInterrupted) throw InterruptedException()
                    var parent=item.path.substringBeforeLast('/',"")
                    files.getOrPut(parent){mutableListOf()}.add(item)
                    while(true) {
                        totals[parent]=(totals[parent]?:0)+item.bytes
                        counts[parent]=(counts[parent]?:0)+1
                        if(parent.isEmpty()) break
                        val next=parent.substringBeforeLast('/',"")
                        folders.getOrPut(next){linkedSetOf()}.add(parent)
                        parent=next
                    }
                }
                for(dir in s.directories) {
                    var path=dir
                    while(path.isNotEmpty()) {
                        val parent=path.substringBeforeLast('/',"")
                        folders.getOrPut(parent){linkedSetOf()}.add(path)
                        path=parent
                    }
                }
                return Catalog(s.items.associateBy{it.path},folders.mapValues{it.value.sorted()},files,totals,counts)
            }
        }
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        index=Index(applicationContext); keys=ApiKeyStore(this)
        root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(bg) }
        setContentView(root)
        root.setOnApplyWindowInsetsListener { v,insets ->
            val sys=insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime=insets.getInsets(WindowInsets.Type.ime())
            v.setPadding(sys.left,sys.top,sys.right,maxOf(sys.bottom,ime.bottom))
            insets
        }
        val header=horizontal().apply { setPadding(dp(16),dp(6),dp(10),dp(6)); gravity=Gravity.CENTER_VERTICAL }
        val brand=vertical()
        brand.addView(label("FILE MANAGER",11,accent,true))
        title=label("Storage overview",22,ink,true); brand.addView(title)
        header.addView(brand,LinearLayout.LayoutParams(0,-2,1f))
        header.addView(button("Settings",false){ preferences() })
        root.addView(header)
        searchBar=horizontal().apply { setPadding(dp(12),0,dp(12),dp(6)); gravity=Gravity.CENTER_VERTICAL }
        query=EditText(this).apply {
            hint="Find files by name or meaning"
            setHintTextColor(muted); setTextColor(ink); textSize=14f
            setSingleLine(true); imeOptions=EditorInfo.IME_ACTION_SEARCH
            background=round(surface,12,line); setPadding(dp(12),dp(10),dp(12),dp(10))
            setOnEditorActionListener { _,action,_ -> if(action==EditorInfo.IME_ACTION_SEARCH) { find(); true } else false }
        }
        searchBar.addView(query,LinearLayout.LayoutParams(0,dp(48),1f))
        searchBar.addView(button("Find",true){ find() },LinearLayout.LayoutParams(-2,dp(48)).apply{marginStart=dp(6)})
        root.addView(searchBar)
        val statusRow=horizontal().apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(16),0,dp(12),dp(4)) }
        status=label("Scan accessible storage to get started.",12,muted)
        status.maxLines=3
        statusRow.addView(status,LinearLayout.LayoutParams(0,-2,1f))
        cancel=button("Stop",false){ running?.interrupt() }.apply { visibility=View.GONE }
        statusRow.addView(cancel);root.addView(statusRow)
        scroll=ScrollView(this).apply { isFillViewport=true; clipToPadding=false }
        content=vertical().apply { setPadding(dp(12),dp(4),dp(12),dp(12)) }
        scroll.addView(content);root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        selectionBar=horizontal().apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(12),dp(4),dp(12),dp(4)); setBackgroundColor(raised) }
        selectionLabel=label("",13,ink,true)
        selectionBar.addView(selectionLabel,LinearLayout.LayoutParams(0,-2,1f))
        selectionBar.addView(button("Clear",false){ selected.clear(); render() })
        selectionBar.addView(button("Share",true){ share(selected.values.toList()) })
        root.addView(selectionBar)
        val nav=horizontal().apply { setPadding(dp(6),dp(4),dp(6),dp(4)); setBackgroundColor(surface) }
        for(name in listOf("Home","Files","Search","Groups")) {
            val b=button(name,false){ switch(name) }
            tabs[name]=b
            nav.addView(b,LinearLayout.LayoutParams(0,dp(48),1f).apply{marginStart=dp(2);marginEnd=dp(2)})
        }
        root.addView(nav)
        root.requestApplyInsets()
        render()
        if(granted()) scan()
    }
    private fun dp(value:Int)=(value*resources.displayMetrics.density+0.5f).toInt()
    private fun vertical()=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
    private fun horizontal()=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
    private fun round(color:Int,radius:Int=12,stroke:Int?=null)=GradientDrawable().apply{
        setColor(color);cornerRadius=dp(radius).toFloat(); if(stroke!=null)setStroke(dp(1),stroke)
    }
    private fun label(text:String,size:Int,color:Int=ink,bold:Boolean=false)=TextView(this).apply{
        this.text=text; textSize=size.toFloat(); setTextColor(color)
        if(bold)setTypeface(typeface,Typeface.BOLD)
    }
    private fun button(text:String,primary:Boolean=false,action:()->Unit)=Button(this).apply {
        this.text=text; isAllCaps=false; textSize=13f; minHeight=dp(44); minimumHeight=dp(44)
        minWidth=0; minimumWidth=0; setPadding(dp(10),0,dp(10),0)
        background=round(if(primary)accent else raised,10)
        backgroundTintList=null
        setTextColor(if(primary)darkInk else ink)
        setOnClickListener{action()}
    }
    private fun row(vararg actions:Pair<String,()->Unit>,primary:Boolean=false) {
        val bar=horizontal()
        actions.forEachIndexed { i,(name,action) ->
            val b=button(name,primary && i==0){if(!busy)action()}
            bar.addView(b,LinearLayout.LayoutParams(0,dp(46),1f).apply{if(i>0)marginStart=dp(6)})
        }
        content.addView(bar,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(8)})
    }
    private fun card():LinearLayout {
        val card=vertical().apply{background=round(surface,14,line);setPadding(dp(12),dp(12),dp(12),dp(12))}
        content.addView(card,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(8)})
        return card
    }
    private fun section(name:String,description:String?=null) {
        content.addView(label(name,15,ink,true).apply{setPadding(dp(2),dp(10),0,dp(6))})
        if(description!=null)content.addView(label(description,12,muted).apply{setPadding(dp(2),0,0,dp(8))})
    }
    private fun message(name:String,description:String) {
        val c=card();c.addView(label(name,16,ink,true));c.addView(label(description,13,muted).apply{setPadding(0,dp(5),0,0)})
    }
    private fun bytes(n:Long)=android.text.format.Formatter.formatFileSize(this,n.coerceAtLeast(0))
    private fun granted()=Environment.isExternalStorageManager()
    private fun allowed():Boolean {
        if(granted()) return true
        status.text="Grant all-files access in Android settings. Private app data remains protected."
        try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,Uri.parse("package:"+packageName))) }
        catch(e:Exception){startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))}
        return false
    }
    override fun onResume() {
        super.onResume()
        if(::content.isInitialized && !busy) {
            if(!granted()) {
                snapshot=null;catalog=null;selected.clear();localHits=emptyList();aiGroups=emptyList();duplicates=null;openedGroup=null;indexStats=null
                render()
            } else if(snapshot==null)scan()
            else render()
        }
    }
    private fun switch(name:String) {
        if(busy)return
        page=name;limit=80;openedGroup=null;render()
    }
    private fun render(resetScroll:Boolean=true) {
        title.text=when(page){"Files"->"Browse files";"Search"->"Intelligent search";"Groups"->"Review groups";"Largest"->"Largest files";"Copies"->"Duplicate files";else->"Storage overview"}
        searchBar.visibility=if(page=="Home"||page=="Files"||page=="Search"||page=="Groups")View.VISIBLE else View.GONE
        tabs.forEach{(name,b)->val active=name==page || (name=="Home" && page in setOf("Largest","Copies")); b.background=round(if(active)accent else surface,10);b.setTextColor(if(active)darkInk else muted)}
        selectionBar.visibility=if(selected.isEmpty())View.GONE else View.VISIBLE
        selectionLabel.text=selected.size.toString()+" selected · "+bytes(selected.values.sumOf{it.bytes})
        content.removeAllViews()
        when(page) {
            "Files"->browse()
            "Search"->searchPage()
            "Groups"->groupsPage()
            "Largest"->largestPage()
            "Copies"->copiesPage()
            else->home()
        }
        if(resetScroll)scroll.post{scroll.scrollTo(0,0)}
    }
    private fun home() {
        val c=card()
        c.addView(label("INTERNAL STORAGE",11,muted,true))
        try {
            val fs=StatFs(Environment.getExternalStorageDirectory().absolutePath)
            val total=fs.totalBytes; val free=fs.availableBytes; val used=(total-free).coerceAtLeast(0)
            c.addView(label(bytes(free)+" free",26,ink,true).apply{setPadding(0,dp(5),0,0)})
            c.addView(label(bytes(used)+" used of "+bytes(total),13,muted))
            val bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{
                max=1000;progress=if(total>0)(used.toDouble()/total*1000).toInt() else 0
                progressTintList=ColorStateList.valueOf(accent);progressBackgroundTintList=ColorStateList.valueOf(line)
            }
            c.addView(bar,LinearLayout.LayoutParams(-1,dp(10)).apply{topMargin=dp(12);bottomMargin=dp(10)})
            c.addView(label("Filesystem usage includes apps and protected data.",11,muted))
        } catch(e:Exception){c.addView(label("Storage totals unavailable",16,muted))}
        row("Scan storage" to {scan()},"Browse files" to {switch("Files")},primary=true)
        val s=snapshot
        if(s==null) {
            message("Find what is taking up space","Scan shared storage to discover files. Content is not uploaded during scanning.")
        } else {
            section("Accessible files",s.items.size.toString()+" files · "+bytes(s.bytes)+" logical size · "+s.skipped+" skipped paths")
            val folders=catalog?.folders?.get("").orEmpty().sortedByDescending{catalog?.totals?.get(it)?:0}
            folders.take(5).forEach { path -> folderRow(path) }
            row("Largest files" to {switch("Largest")},"Exact duplicates" to {scanCopies()})
        }
        section("Intelligence")
        val ai=card()
        ai.addView(label("Claude Haiku 5.5",17,ink,true))
        ai.addView(label(if(keys.configured())"API key saved · ready for approved requests" else "Connect your Anthropic API key once.",12,muted))
        ai.addView(button(if(keys.configured())"Find & group files" else "Set up AI",true){if(keys.configured())switch("Groups") else preferences()})
        val local=card()
        local.addView(label("On-device content index",16,ink,true))
        val st=indexStats
        local.addView(label(if(st==null)"Build the local content index for meaning-based search. Encoder installs automatically on first use." else st.files.toString()+" cached file rows · "+st.chunks+" chunks · "+st.embedded+" current vectors\n"+st.states,12,muted))
        local.addView(button("Index next batch",false){indexBatch()})
        content.addView(label("Each batch processes up to 250 files. Scan and index status are separate.",11,muted))
    }
    private fun folderRow(path:String) {
        val c=card()
        val r=horizontal().apply{gravity=Gravity.CENTER_VERTICAL}
        r.addView(label("▰",23,accent,true),LinearLayout.LayoutParams(dp(32),-2))
        val details=vertical()
        details.addView(label(path.substringAfterLast('/'),16,ink,true))
        details.addView(label((catalog?.counts?.get(path)?:0).toString()+" files · "+bytes(catalog?.totals?.get(path)?:0),12,muted))
        r.addView(details,LinearLayout.LayoutParams(0,-2,1f));r.addView(label("›",24,muted))
        c.addView(r)
        c.setOnClickListener{if(!busy){folder=path;page="Files";limit=80;render()}}
    }
    private fun fileRow(item:Recovery.Item,evidence:String="",part:String="",showPath:Boolean=true) {
        val c=card()
        val r=horizontal().apply{gravity=Gravity.CENTER_VERTICAL}
        val checkbox=CheckBox(this).apply {
            buttonTintList=ColorStateList.valueOf(accent)
            isChecked=selected.containsKey(item.path)
            contentDescription="Select "+item.file.name
            setOnCheckedChangeListener{_,checked->
                if(checked)selected[item.path]=item else selected.remove(item.path)
                selectionBar.visibility=if(selected.isEmpty())View.GONE else View.VISIBLE
                selectionLabel.text=selected.size.toString()+" selected · "+bytes(selected.values.sumOf{it.bytes})
            }
        }
        r.addView(checkbox)
        val ext=item.file.extension.uppercase(Locale.ROOT).take(5).ifEmpty{"FILE"}
        r.addView(label(ext,10,accent,true).apply{gravity=Gravity.CENTER;background=round(raised,7)},LinearLayout.LayoutParams(dp(38),dp(40)).apply{marginEnd=dp(8)})
        val details=vertical()
        details.addView(label(item.file.name,15,ink,true).apply{maxLines=2;ellipsize=TextUtils.TruncateAt.END})
        details.addView(label(bytes(item.bytes)+(if(showPath)" · "+item.path.substringBeforeLast('/',"Internal storage") else ""),11,muted).apply{maxLines=2;ellipsize=TextUtils.TruncateAt.MIDDLE})
        r.addView(details,LinearLayout.LayoutParams(0,-2,1f))
        r.addView(button("Open",false){if(!busy)open(item)})
        c.addView(r)
        if(evidence.isNotBlank()) {
            c.addView(label(part.ifBlank{"Indexed content"},11,accent).apply{setPadding(dp(6),dp(8),0,0)})
            c.addView(label(evidence.take(300),12,muted).apply{setPadding(dp(6),dp(2),dp(6),0);maxLines=5;ellipsize=TextUtils.TruncateAt.END})
        }
    }
    private fun browse() {
        val c=catalog
        if(c==null){message("Internal storage","Scan your device to browse accessible folders.");row("Scan storage" to {scan()},primary=true);return}
        if(folder.isNotEmpty())row("Up" to {folder=folder.substringBeforeLast('/',"");limit=80;render()},"Root" to {folder="";limit=80;render()})
        section(if(folder.isEmpty())"Internal storage" else folder)
        row((if(sizeSort)"Sort: size" else "Sort: name") to {sizeSort=!sizeSort;render()},"Organize this folder" to {group(folderScope=true)})
        val directories=c.folders[folder].orEmpty().let{if(sizeSort)it.sortedByDescending{p->c.totals[p]?:0} else it}
        val files=c.files[folder].orEmpty().let{if(sizeSort)it.sortedByDescending{f->f.bytes} else it.sortedBy{f->f.file.name.lowercase(Locale.ROOT)}}
        section(directories.size.toString()+" folders · "+files.size+" files")
        directories.take(limit).forEach{folderRow(it)}
        files.take((limit-directories.size).coerceAtLeast(0)).forEach{fileRow(it,showPath=false)}
        if(directories.size+files.size>limit)row("Show more" to {limit+=80;render(false)})
        if(directories.isEmpty()&&files.isEmpty())message("Empty folder","No accessible files in this snapshot.")
    }
    private fun largestPage() {
        val s=snapshot ?: return
        row("Overview" to {switch("Home")},"Organize largest" to {group()})
        section("Largest accessible files","Logical file sizes, not guaranteed recoverable space.")
        s.items.sortedByDescending{it.bytes}.take(limit).forEach{fileRow(it)}
        if(s.items.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun searchPage() {
        row("AI group results" to {group()},"Index content" to {indexBatch()},primary=true)
        if(searchTerm.isEmpty()) {message("Find anything","Enter a name, topic or description above. Local search uses indexed content and filenames; AI can organize the matching candidates.");return}
        section("Results for "+searchTerm,searchDetail)
        if(localHits.isEmpty())message("No indexed candidates","Try a different query or index more content.")
        localHits.take(limit).forEach{fileRow(it.item,it.evidence,it.part)}
        if(localHits.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun groupsPage() {
        val g=openedGroup
        if(g!=null) {
            row("All groups" to {openedGroup=null;render()},"Select all" to {g.members.forEach{selected[it.path]=it};render()})
            section(g.name,g.reason+" · "+g.members.size+" files · "+bytes(g.members.sumOf{it.bytes}))
            g.members.take(limit).forEach{fileRow(it)}
            if(g.members.size>limit)row("Show more" to {limit+=80;render(false)})
            return
        }
        row("AI organize" to {group()},"Largest files" to {switch("Largest")},primary=true)
        if(aiGroups.isEmpty()){message("Organize scattered files","Use the search field for a goal, or organize the largest accessible files. AI reviews bounded candidate sets using paths and extracted content.");return}
        section("AI review groups",groupDetail)
        aiGroups.forEach{groupCard(it)}
    }
    private fun groupCard(g:ReviewGroup) {
        val c=card()
        c.addView(label(g.name,17,ink,true))
        c.addView(label(g.members.size.toString()+" files · "+bytes(g.members.sumOf{it.bytes}),13,accent,true))
        c.addView(label(g.reason,13,muted).apply{setPadding(0,dp(5),0,dp(6))})
        c.addView(button("Review files",false){if(!busy){openedGroup=g;page="Groups";limit=80;render()}})
    }
    private fun copiesPage() {
        row("Overview" to {switch("Home")},"Scan copies" to {scanCopies()})
        val result=duplicates
        if(result==null){message("Exact duplicates","Compare SHA-256 hashes of same-size files at least 1 MiB. No files are removed.");return}
        section("Potential savings "+bytes(result.groups.sumOf{it.potentialBytes}),result.groups.size.toString()+" groups · "+result.unreadable+" failed hashes · "+bytes(result.hashedBytes)+" read. Keep one copy; dependencies and backup are not verified.")
        result.groups.take(limit).forEach{g->
            groupCard(ReviewGroup(bytes(g.potentialBytes)+" potential savings","Exact content hash at scan time. Review each location before acting.",g.members))
        }
        if(result.groups.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun current():Recovery.Snapshot? {
        if(!granted()){status.text="Storage access unavailable";return null}
        return snapshot.also{if(it==null)status.text="Scan storage first"}
    }
    private fun scan() {
        if(busy||!allowed())return
        runTask {
            val result=Recovery.scan(Environment.getExternalStorageDirectory()){update(it)}
            val derived=Catalog.build(result)
            check(granted()){"Storage access revoked"}
            val stats=try { index.modelStatus();index.sharedStats(result) }catch(e:Exception){null}
            ui {
                snapshot=result;catalog=derived;indexStats=stats;selected.clear();duplicates=null;aiGroups=emptyList();localHits=emptyList();searchTerm="";openedGroup=null
                if(folder.isNotEmpty() && !derived.folders.values.any{folder in it})folder=""
                status.text=result.items.size.toString()+" files · "+bytes(result.bytes)+" scanned · "+result.elapsedMs+" ms"
                render()
            }
        }
    }
    private fun indexBatch() {
        val s=current() ?: return
        runTask {
            val report=index.scanShared(s){update(it)}
            val stats=index.sharedStats(s)
            ui{indexStats=stats;status.text=report;render(false)}
        }
    }
    private fun scanCopies() {
        val s=current() ?: return
        page="Copies";limit=80;duplicates=null;render()
        runTask {
            val result=Recovery.duplicates(s){update(it)}
            check(granted())
            ui{duplicates=result;status.text="Duplicate scan · "+result.elapsedMs+" ms";render()}
        }
    }
    private fun matches(s:Recovery.Snapshot,term:String):Pair<List<Match>,String> {
        val terms=Retrieval.tokens(term)
        val started=System.nanoTime()
        val indexed=index.sharedSearch(s,term,80)
        val byPath=catalog?.byPath ?: s.items.associateBy{it.path}
        val hits=linkedMapOf<String,Match>()
        indexed.first.forEach{hit->byPath[hit.path]?.let{hits[it.path]=Match(it,hit.text,hit.part)}}
        s.items.asSequence().filter{item->item.path.contains(term,true)||Retrieval.keyword(terms,item.path)>0.0}
            .sortedByDescending{item->if(item.path.contains(term,true))2.0 else Retrieval.keyword(terms,item.path)}
            .take(200).forEach{item->hits.putIfAbsent(item.path,Match(item))}
        val filtered=hits.values.filter{Recovery.unchanged(it.item)}
        return filtered to (filtered.size.toString()+" candidates · "+(System.nanoTime()-started)/1_000_000+" ms · "+indexed.second+" · partial content coverage")
    }
    private fun find() {
        if(busy)return
        val s=current() ?: return
        val term=query.text.toString().trim()
        if(term.isEmpty()){status.text="Enter a name, topic or description";return}
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(query.windowToken,0)
        page="Search";searchTerm=term;localHits=emptyList();searchDetail="Searching…";limit=80;render()
        runTask {
            val result=matches(s,term)
            ui{localHits=result.first;searchDetail=result.second;status.text=result.second;render()}
        }
    }
    private fun group(folderScope:Boolean=false) {
        if(busy)return
        val s=current() ?: return
        if(!keys.configured()){preferences();return}
        val term=query.text.toString().trim()
        val explicit=selected.values.toList()
        val targetFolder=folder
        runTask {
            val candidates=when {
                explicit.isNotEmpty()->explicit
                folderScope->s.items.filter{targetFolder.isEmpty()||it.path.startsWith(targetFolder+"/")}.sortedByDescending{it.bytes}
                term.isNotEmpty()->matches(s,term).first.map{it.item}
                else->s.items.sortedByDescending{it.bytes}
            }
            val items=candidates.filter(Recovery::unchanged).distinctBy{it.path}.take(80)
            require(items.isNotEmpty()){"No candidates; search or index more content"}
            val modelCandidates=items.mapIndexed{i,item->
                if(Thread.currentThread().isInterrupted)throw InterruptedException()
                update("Preparing AI evidence "+(i+1)+"/"+items.size)
                val excerpt=try {index.localExcerpt(item.file)} catch(e:InterruptedException){throw e} catch(e:Exception){""}
                check(Recovery.unchanged(item)){"A file changed; rescan"}
                Haiku.Candidate(item.path,excerpt,item.bytes)
            }
            val goal=if(term.isBlank()||folderScope||explicit.isNotEmpty())"Group related files to recover storage" else term
            val plan=Haiku.prepare(goal,modelCandidates)
            ui{approve(plan,items,candidates.size)}
        }
    }
    private fun approve(plan:Haiku.Plan,items:List<Recovery.Item>,available:Int) {
        val body=vertical().apply{setPadding(dp(16),dp(8),dp(16),dp(8))}
        body.addView(label(items.size.toString()+" of "+available+" candidates · "+bytes(items.sumOf{it.bytes}),14,ink,true))
        body.addView(label("Sends paths, sizes and extracted excerpts to Anthropic. Your API account is billed for this request. No files will be changed.",13,muted))
        val detail=TextView(this).apply{text=plan.payload;setTextIsSelectable(true);textSize=11f;visibility=View.GONE}
        body.addView(button("Inspect exact request",false){detail.visibility=if(detail.visibility==View.GONE)View.VISIBLE else View.GONE})
        body.addView(detail)
        val sc=ScrollView(this).apply{addView(body)}
        AlertDialog.Builder(this).setTitle("Organize with Haiku").setView(sc).setNegativeButton("Cancel",null)
            .setPositiveButton("Run AI"){_,_->
                runTask {
                    check(granted()&&items.all(Recovery::unchanged)){"Files changed; rescan"}
                    val key=keys.read() ?: error("Set up your API key")
                    val response=Haiku.execute(plan,key)
                    check(granted())
                    val groups=response.groups.map{g->ReviewGroup(g.title,g.reason,g.refs.map{items[it-1]})}
                    ui{aiGroups=groups;openedGroup=null;groupDetail=items.size.toString()+" of "+available+" candidates · AI suggestions, not deletion decisions";page="Groups";limit=80;status.text="Haiku · "+response.elapsedMs+" ms · "+response.usage;render()}
                }
            }.show()
    }
    private fun preferences() {
        if(busy)return
        val layout=vertical().apply{setPadding(dp(18),dp(12),dp(18),dp(12))}
        layout.addView(label("Claude Haiku 5.5",18,ink,true))
        layout.addView(label(if(keys.configured())"API key saved in Android Keystore-protected storage." else "Enter your Anthropic API key to enable intelligent grouping.",13,muted))
        val input=EditText(this).apply{hint=if(keys.configured())"Replace API key (optional)" else "Anthropic API key";inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD;setSingleLine(true);isSaveEnabled=false}
        layout.addView(input)
        layout.addView(label("Requests are approved before file excerpts leave the device. API usage is billed by Anthropic.",12,muted))
        layout.addView(button("Open Anthropic console",false){startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://platform.claude.com/settings/keys")))})
        val dialog=AlertDialog.Builder(this).setTitle("AI & settings").setView(layout).setNegativeButton("Close",null).setPositiveButton("Save",null).create()
        layout.addView(button("Index diagnostics",false){dialog.dismiss();startActivity(Intent(this,MainActivity::class.java))})
        if(keys.configured())layout.addView(button("Remove saved key",false){try{keys.clear();dialog.dismiss();render()}catch(e:Exception){status.text="Unable to clear key"}})
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener{
            try {
                if(input.text.isNotBlank())keys.save(input.text.toString().trim())
                else require(keys.configured()){"Enter an API key"}
                input.text.clear();dialog.dismiss();status.text="API key saved · not yet tested against Anthropic";render()
            }catch(e:Exception){input.error=e.message ?: "Could not save key"}
        }
    }
    private fun open(item:Recovery.Item) {
        if(!granted())return
        try {
            check(Recovery.unchanged(item)){"File changed; rescan"}
            val uri=FileProvider.getUriForFile(this,packageName+".recovery",item.file)
            val mime=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(item.file.extension.lowercase(Locale.ROOT)) ?: "*/*"
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }catch(e:Exception){status.text="Open failed: "+e.message}
    }
    private fun share(items:List<Recovery.Item>) {
        if(busy||!granted()||items.isEmpty())return
        if(items.size>80){status.text="Select up to 80 files per share";return}
        AlertDialog.Builder(this).setTitle("Share copies / Google Drive")
            .setMessage("Share "+items.size+" files ("+bytes(items.sumOf{it.bytes})+"). The receiving app handles upload. Local originals stay intact; upload completion is not verified.")
            .setNegativeButton("Cancel",null).setPositiveButton("Choose app"){_,_->
                try {
                    check(granted()&&items.all(Recovery::unchanged)){"Files changed; rescan"}
                    val uris=ArrayList(items.map{FileProvider.getUriForFile(this,packageName+".recovery",it.file)})
                    val intent=Intent(Intent.ACTION_SEND_MULTIPLE).apply{
                        type="*/*";putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris)
                        clipData=ClipData.newRawUri("Files",uris.first()).apply{uris.drop(1).forEach{addItem(ClipData.Item(it))}}
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent,"Share copies"))
                }catch(e:Exception){status.text="Share failed: "+e.message}
            }.show()
    }
    private fun ui(action:()->Unit){runOnUiThread{if(!isDestroyed&&!isFinishing)action()}}
    private fun update(message:String){ui{status.text=message}}
    private fun runTask(action:()->Unit) {
        if(busy)return
        busy=true;cancel.visibility=View.VISIBLE;status.text="Working…"
        worker.execute{
            running=Thread.currentThread()
            try{action()}catch(e:InterruptedException){update("Stopped; committed index entries are retained")}
            catch(e:Exception){update("Error: "+(e.message ?: e.javaClass.simpleName))}
            finally{running=null;Thread.interrupted();ui{busy=false;cancel.visibility=View.GONE}}
        }
    }
    @Deprecated("Use platform back dispatch")
    override fun onBackPressed() {
        if(busy){running?.interrupt();return}
        if(openedGroup!=null){openedGroup=null;render();return}
        if(page=="Files"&&folder.isNotEmpty()){folder=folder.substringBeforeLast('/',"");limit=80;render();return}
        if(page!="Home"){switch("Home");return}
        super.onBackPressed()
    }
    override fun onDestroy(){running?.interrupt();worker.execute{index.dispose()};worker.shutdown();super.onDestroy()}
}
