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
    private val browseWorker=Executors.newSingleThreadExecutor()
    private val searchWorker=Executors.newSingleThreadExecutor()
    private val censusWorker=Executors.newSingleThreadExecutor()
    private lateinit var searchIndex:Index
    private var browseJob:java.util.concurrent.Future<*>?=null
    private var searchJob:java.util.concurrent.Future<*>?=null
    private var censusJob:java.util.concurrent.Future<*>?=null
    private var browseGeneration=0L
    private var searchGeneration=0L
    private var censusGeneration=0L
    private var listingPath:String?=null
    private var listing:Recovery.Directory?=null
    private var listingError:String?=null
    private var loadingPath:String?=null
    private var searching=false
    private var analyzing=false
    private var permissionPrompted=false
    private lateinit var analysisStatus:TextView
    private var analysisMessage=""
    private fun storageRoot()=Environment.getExternalStorageDirectory()
    private lateinit var index:Index
    private lateinit var keys:ApiKeyStore
    private lateinit var root:LinearLayout
    private lateinit var status:TextView
    private lateinit var title:TextView
    private lateinit var content:LinearLayout
    private lateinit var scroll:ScrollView
    private lateinit var listContent:LinearLayout
    private lateinit var detailContent:LinearLayout
    private lateinit var detailScroll:ScrollView
    private lateinit var divider:View
    private var focusedFile:Match?=null
    private var fileDialog:AlertDialog?=null
    private var categoryName=""
    private var categoryItems=emptyList<Recovery.Item>()
    private fun expanded()=resources.configuration.screenWidthDp>=600
    private lateinit var query:EditText
    private lateinit var searchBar:LinearLayout
    private lateinit var selectionBar:LinearLayout
    private lateinit var selectionLabel:TextView
    private lateinit var cancel:Button
    private val tabs=linkedMapOf<String,Button>()
    private var snapshot:Recovery.Snapshot?=null
    private var catalog:Catalog?=null
    private var busy=false
    @Volatile private var running:Thread?=null
    private var page="Home"
    private var folder=""
    private var sizeSort=false
    private var limit=80
    private var localHits=emptyList<Match>()
    private var searchScope=Recovery.SearchScope()
    private var resultScope=Recovery.SearchScope()
    private var searchSort=Recovery.SortOrder.RELEVANCE
    private var searchTerm=""
    private var searchDetail=""
    private var aiGroups=emptyList<ReviewGroup>()
    private var groupDetail=""
    private var openedGroup:ReviewGroup?=null
    private var duplicates:Recovery.DuplicateScan?=null
    private var indexStats:Index.Stats?=null
    private val selected=linkedMapOf<String,Recovery.Item>()
    private val bg=Color.rgb(19,19,21)
    private val surface=Color.rgb(26,26,29)
    private val raised=Color.rgb(38,36,36)
    private val line=Color.rgb(61,59,61)
    private val ink=Color.rgb(232,229,230)
    private val muted=Color.rgb(168,165,168)
    private val accent=Color.rgb(244,170,115)
    private val darkInk=Color.rgb(34,23,17)

    private data class Match(val item:Recovery.Item,val evidence:String="",val part:String="")
    private data class ReviewGroup(val name:String,val reason:String,val members:List<Recovery.Item>,val potentialBytes:Long?=null)
    private data class Catalog(
        val byPath:Map<String,Recovery.Item>,
        val folders:Map<String,List<String>>,
        val files:Map<String,List<Recovery.Item>>,
        val totals:Map<String,Long>,
        val counts:Map<String,Int>,
        val storage:StorageBreakdown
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
                return Catalog(s.items.associateBy{it.path},folders.mapValues{it.value.sorted()},files,totals,counts,StorageBreakdown.build(s.items))
            }
        }
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        index=Index(applicationContext); searchIndex=Index(applicationContext); keys=ApiKeyStore(this)
        permissionPrompted=savedInstanceState?.getBoolean("permissionPrompted") ?: false
        root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(bg) }
        setContentView(root)
        root.setOnApplyWindowInsetsListener { v,insets ->
            val sys=insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime=insets.getInsets(WindowInsets.Type.ime())
            v.setPadding(sys.left,sys.top,sys.right,maxOf(sys.bottom,ime.bottom))
            insets
        }
        val header=horizontal().apply { setPadding(dp(14),0,dp(8),0); gravity=Gravity.CENTER_VERTICAL }
        title=label("Storage",19,ink,true)
        header.addView(title,LinearLayout.LayoutParams(0,dp(48),1f))
        title.gravity=Gravity.CENTER_VERTICAL
        header.addView(button("Settings",false){ preferences() })
        root.addView(header)
        searchBar=horizontal().apply { setPadding(dp(12),0,dp(12),dp(4)); gravity=Gravity.CENTER_VERTICAL }
        query=EditText(this).apply {
            hint="Search files  ·  *.zip"
            setHintTextColor(muted); setTextColor(ink); textSize=14f
            setSingleLine(true); imeOptions=EditorInfo.IME_ACTION_SEARCH
            background=round(surface,5,line); setPadding(dp(10),dp(6),dp(10),dp(6))
            setOnEditorActionListener { _,action,_ -> if(action==EditorInfo.IME_ACTION_SEARCH) { find(); true } else false }
        }
        searchBar.addView(query,LinearLayout.LayoutParams(0,dp(44),1f))
        searchBar.addView(button("Find",false){ find() },LinearLayout.LayoutParams(-2,dp(44)).apply{marginStart=dp(6)})
        root.addView(searchBar)
        val statusRow=horizontal().apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(16),0,dp(12),dp(4)) }
        status=label("",11,muted)
        status.maxLines=3
        statusRow.addView(status,LinearLayout.LayoutParams(0,-2,1f))
        cancel=button("Stop",false){ stopWork() }.apply { visibility=View.GONE }
        statusRow.addView(cancel);root.addView(statusRow)
        analysisStatus=label("",11,muted).apply{setPadding(dp(14),0,dp(14),dp(4));visibility=View.GONE}
        root.addView(analysisStatus)
        val panes=horizontal()
        scroll=ScrollView(this).apply { id=R.id.file_list_pane; isFillViewport=true; clipToPadding=false; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES }
        listContent=vertical().apply { setPadding(dp(12),0,dp(12),dp(8)) }
        content=listContent
        scroll.addView(listContent)
        panes.addView(scroll,LinearLayout.LayoutParams(0,-1,1f))
        divider=View(this).apply {setBackgroundColor(line)}
        panes.addView(divider,LinearLayout.LayoutParams(dp(1),-1))
        detailScroll=ScrollView(this).apply { id=R.id.file_detail_pane; isFillViewport=true; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES }
        detailContent=vertical().apply{setPadding(dp(16),dp(8),dp(16),dp(12))}
        detailScroll.addView(detailContent)
        panes.addView(detailScroll,LinearLayout.LayoutParams(0,-1,1.25f))
        root.addView(panes,LinearLayout.LayoutParams(-1,0,1f))
        selectionBar=horizontal().apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(12),dp(4),dp(12),dp(4)); setBackgroundColor(raised) }
        selectionLabel=label("",13,ink,true)
        selectionBar.addView(selectionLabel,LinearLayout.LayoutParams(0,-2,1f))
        selectionBar.addView(button("Clear",false){ selected.clear(); render() })
        selectionBar.addView(button("Share",true){ share(selected.values.toList()) })
        root.addView(selectionBar)
        val nav=horizontal().apply { setPadding(dp(4),0,dp(4),0); setBackgroundColor(surface) }
        for(name in listOf("Home","Files","Search","Groups")) {
            val b=button(if(name=="Home")"Storage" else name,false){ switch(name) }
            tabs[name]=b
            nav.addView(b,LinearLayout.LayoutParams(0,dp(48),1f))
        }
        root.addView(nav)
        root.requestApplyInsets()
        render()
    }
    private fun dp(value:Int)=(value*resources.displayMetrics.density+0.5f).toInt()
    private fun vertical()=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
    private fun horizontal()=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
    private fun round(color:Int,radius:Int=5,stroke:Int?=null)=GradientDrawable().apply{
        setColor(color);cornerRadius=dp(radius).toFloat(); if(stroke!=null)setStroke(dp(1),stroke)
    }
    private fun label(text:String,size:Int,color:Int=ink,bold:Boolean=false)=TextView(this).apply{
        this.text=text; textSize=size.toFloat(); setTextColor(color)
        if(bold)setTypeface(typeface,Typeface.BOLD)
    }
    private fun button(text:String,primary:Boolean=false,action:()->Unit)=Button(this).apply {
        this.text=text; isAllCaps=false; textSize=13f; minHeight=dp(44); minimumHeight=dp(44)
        minWidth=0; minimumWidth=0; setPadding(dp(10),0,dp(10),0)
        background=round(if(primary)raised else surface,4,if(primary)accent else line)
        backgroundTintList=null
        setTextColor(if(primary)accent else ink)
        setOnClickListener{action()}
    }
    private fun row(vararg actions:Pair<String,()->Unit>,primary:Boolean=false) {
        val bar=horizontal()
        actions.forEachIndexed { i,(name,action) ->
            val b=button(name,primary && i==0){action()}
            bar.addView(b,LinearLayout.LayoutParams(0,dp(44),1f).apply{if(i>0)marginStart=dp(6)})
        }
        content.addView(bar,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(5)})
    }
    private fun card():LinearLayout {
        val card=vertical().apply{background=round(surface,5,line);setPadding(dp(12),dp(8),dp(12),dp(8))}
        content.addView(card,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(8)})
        return card
    }
    private fun section(name:String,description:String?=null) {
        content.addView(label(name,13,ink,true).apply{setPadding(dp(2),dp(7),0,dp(5))})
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
    override fun onSaveInstanceState(outState:Bundle) {
        outState.putBoolean("permissionPrompted",permissionPrompted)
        super.onSaveInstanceState(outState)
    }
    override fun onResume() {
        super.onResume()
        if(!::content.isInitialized)return
        if(!granted()) {
            fileDialog?.dismiss()
            stopAll()
            snapshot=null;catalog=null;selected.clear();localHits=emptyList();aiGroups=emptyList();duplicates=null;openedGroup=null;focusedFile=null;categoryItems=emptyList();indexStats=null
            listing=null;listingPath=null;loadingPath=null;listingError=null
            status.text="File access required."
            render()
            if(!permissionPrompted) {
                permissionPrompted=true
                root.post { if(!isFinishing && !granted()) allowed() }
            }
        } else {
            // Refresh the visible directory after a permission grant or returning from another app.
            if(page=="Files")invalidateBrowse()
            if(status.text.toString()=="File access required." || status.text.toString().startsWith("Grant all-files"))status.text=""
            render()
        }
    }
    private fun switch(name:String) {
        page=name;limit=80;openedGroup=null;focusedFile=null;render()
    }
    private fun stopAll() {
        browseGeneration++;searchGeneration++;censusGeneration++
        browseJob?.cancel(true);searchJob?.cancel(true);censusJob?.cancel(true)
        running?.interrupt()
        searching=false;analyzing=false
        analysisMessage="";refreshWork()
    }
    private fun stopWork() {
        when {
            busy -> running?.interrupt()
            searching -> {
                searchGeneration++;searchJob?.cancel(true);searching=false
                searchDetail="Stopped · "+localHits.size+" retained matches; incomplete search"
                status.text=searchDetail
                if(page=="Search")render(false)
            }
            analyzing -> {
                censusGeneration++;censusJob?.cancel(true);analyzing=false
                analysisMessage="Storage analysis stopped; "+if(snapshot==null)"no complete snapshot" else "previous snapshot retained"
                if(page=="Home")render(false)
            }
        }
        refreshWork()
    }
    private fun refreshWork() {
        cancel.visibility=if(busy||searching||analyzing)View.VISIBLE else View.GONE
        cancel.text=when{busy->"Stop task";searching->"Stop search";else->"Stop scan"}
        analysisStatus.text=analysisMessage
        analysisStatus.visibility=if(analysisMessage.isBlank())View.GONE else View.VISIBLE
    }
    private fun invalidateBrowse() {
        browseGeneration++;browseJob?.cancel(true)
        listingPath=null;listing=null;loadingPath=null;listingError=null
    }
    private fun loadDirectory(path:String) {
        if(loadingPath==path)return
        browseJob?.cancel(true)
        val generation=++browseGeneration
        loadingPath=path
        browseJob=browseWorker.submit {
            val result=try { Result.success(Recovery.list(storageRoot(),path)) }
                catch(e:Exception){Result.failure(e)}
            ui {
                if(generation==browseGeneration && granted()) {
                    loadingPath=null;listingPath=path;listing=result.getOrNull()
                    listingError=result.exceptionOrNull()?.message
                    if(page=="Files"&&folder==path)render(false)
                }
            }
        }
    }
    private fun render(resetScroll:Boolean=true) {
        title.text=when(page){"Files"->"Files";"Search"->"Search";"Groups"->"Review groups";"Largest"->"Largest files";"Copies"->"Exact copies";"Category"->categoryName;else->"Storage"}
        searchBar.visibility=if(page=="Home"||page=="Files"||page=="Search"||page=="Groups")View.VISIBLE else View.GONE
        query.hint=if(page=="Files"&&folder.isNotEmpty())"Search "+folder.substringAfterLast('/') else "Search files · *.zip"
        tabs.forEach{(name,b)->val active=name==page || (name=="Home" && page in setOf("Largest","Copies","Category")); b.background=round(surface,0);b.setTextColor(if(active)accent else muted);b.setTypeface(b.typeface,if(active)Typeface.BOLD else Typeface.NORMAL)}
        selectionBar.visibility=if(selected.isEmpty())View.GONE else View.VISIBLE
        selectionLabel.text=selected.size.toString()+" selected · "+bytes(selected.values.sumOf{it.bytes})
        refreshWork()
        content=listContent
        listContent.removeAllViews()
        detailContent.removeAllViews()
        val split=expanded() && page in setOf("Files","Search","Groups","Largest","Copies","Category")
        divider.visibility=if(split)View.VISIBLE else View.GONE
        detailScroll.visibility=if(split)View.VISIBLE else View.GONE
        when(page) {
            "Files"->browse()
            "Search"->searchPage()
            "Groups"->groupsPage()
            "Largest"->largestPage()
            "Copies"->copiesPage()
            "Category"->categoryPage()
            else->home()
        }
        if(split)renderDetails()
        if(resetScroll)scroll.post{scroll.scrollTo(0,0)}
    }
    private fun metricRow(name:String,subtitle:String,value:String,action:()->Unit,color:Int?=null) {
        val c=fileLine()
        val r=horizontal().apply{gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(50);setPadding(dp(3),dp(4),dp(3),dp(4))}
        if(color!=null)r.addView(View(this).apply{background=round(color,3)},LinearLayout.LayoutParams(dp(12),dp(12)).apply{marginEnd=dp(10)})
        val text=vertical()
        text.addView(label(name,15,ink).apply{maxLines=2})
        if(subtitle.isNotBlank())text.addView(label(subtitle,11,muted))
        r.addView(text,LinearLayout.LayoutParams(0,-2,1f))
        r.addView(label(value,13,ink).apply{gravity=Gravity.END;maxLines=2},LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(6)})
        r.addView(label("›",20,muted),LinearLayout.LayoutParams(dp(16),-2).apply{marginStart=dp(8)})
        c.addView(r)
        r.setOnClickListener{action()}
    }
    private fun home() {
        section("Internal storage")
        try {
            val fs=StatFs(storageRoot().absolutePath)
            val total=fs.totalBytes;val free=fs.availableBytes;val used=(total-free).coerceAtLeast(0)
            content.addView(label(bytes(free)+" free",32,ink,true).apply{setPadding(0,dp(4),0,0)})
            content.addView(label(bytes(used)+" of "+bytes(total)+" used",14,muted))
            val bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{
                max=1000;progress=if(total>0)(used.toDouble()/total*1000).toInt() else 0
                progressTintList=ColorStateList.valueOf(Color.rgb(138,144,153));progressBackgroundTintList=ColorStateList.valueOf(line)
            }
            content.addView(bar,LinearLayout.LayoutParams(-1,dp(10)).apply{topMargin=dp(12);bottomMargin=dp(5)})
            content.addView(label("Device filesystem usage includes apps and protected data.",11,muted))
        }catch(e:Exception){content.addView(label("Device storage totals unavailable",14,muted))}
        row((if(!granted())"Allow file access" else if(analyzing)"Analyzing…" else "Analyze storage") to {
            if(granted())scan() else allowed()
        },"Browse files" to {switch("Files")},primary=true)
        val s=snapshot
        val breakdown=catalog?.storage
        if(s==null||breakdown==null) {
            section("Files by category")
            message("Not analyzed","Run storage analysis for actual file counts and sizes. Browsing and wildcard search do not require it.")
        } else {
            section("Scanned files",s.items.size.toString()+" accessible files · "+bytes(s.bytes)+" logical bytes · "+s.skipped+" skipped paths")
            if(s.bytes>0) {
                val composition=horizontal().apply{background=round(line,3);clipToOutline=true}
                breakdown.categories.filter{it.bytes>0}.forEach{category->
                    composition.addView(View(this).apply{setBackgroundColor(category.kind.color)},
                        LinearLayout.LayoutParams(0,dp(8),(category.bytes.toDouble()/s.bytes).toFloat()))
                }
                content.addView(composition,LinearLayout.LayoutParams(-1,dp(8)).apply{topMargin=dp(4);bottomMargin=dp(4)})
            }
            for(category in breakdown.categories) {
                if(category.items.isNotEmpty())metricRow(category.kind.label,category.items.size.toString()+" files",bytes(category.bytes),
                    {openCategory(category.kind.label,category.items)},category.kind.color)
            }
            content.addView(label("Categories describe scanned logical file sizes, not a breakdown of total device usage.",11,muted).apply{setPadding(0,dp(6),0,0)})
        }
        section("Review for cleanup")
        val copies=duplicates
        metricRow("Exact copies",if(copies==null)"Compare file contents" else copies.groups.size.toString()+" verified hash groups",
            if(copies==null)"Not checked" else bytes(copies.groups.sumOf{it.potentialBytes})+" possible",{
                if(copies!=null)switch("Copies") else if(snapshot!=null)scanCopies() else status.text="Analyze storage first"
            })
        if(breakdown!=null) {
            metricRow("Large archives","Archives at least 100 MiB",bytes(breakdown.largeArchives.sumOf{it.bytes}),
                {openCategory("Large archives",breakdown.largeArchives)})
            metricRow("Largest files","Review by size",s?.items?.size?.toString().orEmpty(),{switch("Largest")})
        }
        metricRow("AI groups","Related files to review",if(aiGroups.isEmpty())"Not grouped" else aiGroups.size.toString()+" groups",
            {switch("Groups")})
        section("Intelligence")
        metricRow("Claude Haiku","Anthropic API",if(keys.configured())"Key saved" else "Set up",{preferences()})
        val st=indexStats
        metricRow("Content index",if(st==null)"Local content search · optional" else st.chunks.toString()+" chunks · "+st.embedded+" vectors",
            "Index files",{indexBatch()})
    }
    private fun openCategory(name:String,items:List<Recovery.Item>) {
        categoryName=name;categoryItems=items;focusedFile=null;openedGroup=null;page="Category";limit=80;render()
    }
    private fun categoryPage() {
        row("Storage" to {switch("Home")},"Select shown" to {categoryItems.take(limit).forEach{selected[it.path]=it};render(false)})
        section(categoryName,categoryItems.size.toString()+" files · "+bytes(categoryItems.sumOf{it.bytes})+" · largest first")
        categoryItems.take(limit).forEach{fileRow(it)}
        if(categoryItems.size>limit)row("Show more" to {limit+=80;render(false)})
        if(categoryItems.isEmpty())message("No matching files","No files in this category in the completed scan.")
    }
    private fun renderDetails() {
        val original=content
        content=detailContent
        try {
            val file=focusedFile
            val group=openedGroup
            when {
                file!=null -> {
                    if(group!=null)row("Back to group" to {focusedFile=null;render(false)})
                    fileDetails(content,file)
                }
                group!=null && page in setOf("Groups","Copies")->groupMembers(group,true)
                else->message("Details","Select a file or review group to see its location, size and available actions.")
            }
        } finally {content=original}
    }
    private fun showFile(item:Recovery.Item,evidence:String,part:String) {
        if(!granted())return
        val match=Match(item,evidence,part)
        focusedFile=match
        if(expanded()){render(false);detailScroll.scrollTo(0,0);return}
        val panel=vertical().apply{setPadding(dp(18),dp(12),dp(18),dp(12))}
        fileDetails(panel,match)
        val sc=ScrollView(this).apply{addView(panel)}
        fileDialog?.dismiss()
        fileDialog=AlertDialog.Builder(this).setTitle("File details").setView(sc).setNegativeButton("Close",null).create()
        fileDialog?.setOnDismissListener{fileDialog=null;if(!expanded())focusedFile=null}
        fileDialog?.show()
    }
    private fun fileDetails(panel:LinearLayout,match:Match) {
        val item=match.item
        panel.addView(fileIcon(R.drawable.ic_file_outline),LinearLayout.LayoutParams(dp(42),dp(42)))
        panel.addView(label(item.file.name,19,ink,true).apply{setTextIsSelectable(true);setPadding(0,dp(8),0,dp(8))})
        panel.addView(label(bytes(item.bytes),16,ink))
        panel.addView(label("Location",12,muted).apply{setPadding(0,dp(14),0,dp(4))})
        panel.addView(label(item.path,14,ink).apply{setTextIsSelectable(true)})
        panel.addView(label("Modified",12,muted).apply{setPadding(0,dp(12),0,dp(4))})
        panel.addView(label(if(item.modified>0)java.text.DateFormat.getDateTimeInstance().format(java.util.Date(item.modified)) else "Unavailable",14,ink))
        if(match.evidence.isNotBlank()){
            panel.addView(label(match.part.ifBlank{"Indexed content"},12,muted).apply{setPadding(0,dp(12),0,dp(4))})
            panel.addView(label(match.evidence.take(600),13,ink).apply{setTextIsSelectable(true)})
        }
        panel.addView(button("Open original",true){fileDialog?.dismiss();open(item)},LinearLayout.LayoutParams(-1,dp(44)).apply{topMargin=dp(16)})
        panel.addView(button("Share copy",false){fileDialog?.dismiss();share(listOf(item))},LinearLayout.LayoutParams(-1,dp(44)).apply{topMargin=dp(6)})
        panel.addView(button(if(selected.containsKey(item.path))"Deselect file" else "Select file",false){
            if(selected.containsKey(item.path))selected.remove(item.path) else selected[item.path]=item
            fileDialog?.dismiss();render(false)
        },LinearLayout.LayoutParams(-1,dp(44)).apply{topMargin=dp(6)})
    }
    private fun folderRow(path:String) {
        val c=fileLine()
        val r=horizontal().apply{gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(46)}
        r.addView(fileIcon(R.drawable.ic_folder_outline),LinearLayout.LayoutParams(dp(28),dp(24)).apply{marginEnd=dp(8)})
        val details=vertical()
        details.addView(label(path.substringAfterLast('/'),14,ink).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.END})
        val count=catalog?.counts?.get(path)
        if(count!=null)details.addView(label(count.toString()+" files · "+bytes(catalog?.totals?.get(path)?:0),11,muted))
        r.addView(details,LinearLayout.LayoutParams(0,-2,1f));r.addView(label("›",18,muted))
        c.addView(r)
        c.setOnClickListener{folder=path;page="Files";focusedFile=null;limit=80;render()}
    }
    private fun fileIcon(res:Int)=ImageView(this).apply{setImageResource(res);scaleType=ImageView.ScaleType.CENTER_INSIDE}
    private fun fileLine():LinearLayout {
        val outer=vertical().apply{setPadding(dp(2),0,dp(2),0)}
        val body=vertical()
        outer.addView(body)
        outer.addView(View(this).apply{setBackgroundColor(line)},LinearLayout.LayoutParams(-1,dp(1)))
        content.addView(outer)
        return body
    }
    private fun fileRow(item:Recovery.Item,evidence:String="",part:String="",showPath:Boolean=true) {
        val c=fileLine()
        val r=horizontal().apply{gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(48)}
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
        r.addView(checkbox,LinearLayout.LayoutParams(dp(44),dp(48)))
        r.addView(fileIcon(R.drawable.ic_file_outline),LinearLayout.LayoutParams(dp(24),dp(24)).apply{marginEnd=dp(6)})
        val details=vertical()
        details.addView(label(item.file.name,14,ink).apply{maxLines=2;ellipsize=TextUtils.TruncateAt.END})
        if(showPath)details.addView(label(item.path.substringBeforeLast('/',"Internal storage"),11,muted).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.MIDDLE})
        r.addView(details,LinearLayout.LayoutParams(0,-2,1f))
        r.addView(label(bytes(item.bytes),11,muted).apply{gravity=Gravity.END},LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(8)})
        r.setOnClickListener{showFile(item,evidence,part)};r.isClickable=true
        if(focusedFile?.item?.path==item.path&&expanded())r.setBackgroundColor(Color.rgb(54,43,36))
        r.setOnLongClickListener{checkbox.isChecked=!checkbox.isChecked;true}
        c.addView(r)
        if(evidence.isNotBlank()&&!expanded()) {
            c.addView(label(part.ifBlank{"Indexed content"},11,accent).apply{setPadding(dp(6),dp(8),0,0)})
            c.addView(label(evidence.take(300),12,muted).apply{setPadding(dp(6),dp(2),dp(6),0);maxLines=5;ellipsize=TextUtils.TruncateAt.END})
        }
    }
    private fun browse() {
        if(!granted()) {
            message("Storage access required","Allow access to browse and search the files on this device.")
            row("Allow file access" to {allowed()},primary=true);return
        }
        val bar=horizontal().apply{gravity=Gravity.CENTER_VERTICAL}
        if(folder.isNotEmpty())bar.addView(button("Up",false){folder=folder.substringBeforeLast('/',"");focusedFile=null;limit=80;render()})
        val pathLabel=label(if(folder.isEmpty())"Internal storage" else "/"+folder,12,muted).apply{maxLines=2;ellipsize=TextUtils.TruncateAt.MIDDLE;setPadding(dp(6),0,dp(6),0)}
        bar.addView(pathLabel,LinearLayout.LayoutParams(0,-2,1f))
        bar.addView(button("Refresh",false){invalidateBrowse();render(false)})
        content.addView(bar)
        row((if(sizeSort)"Sort: size" else "Sort: name") to {sizeSort=!sizeSort;render()},"Organize folder" to {group(folderScope=true)})
        row("Search this folder" to {searchScope=Recovery.SearchScope(folder,true);page="Search";render();query.requestFocus();(getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(query,InputMethodManager.SHOW_IMPLICIT)})
        if(listingPath!=folder) {
            content.addView(label("Opening folder…",13,muted))
            loadDirectory(folder);return
        }
        val data=listing
        if(data==null) {
            message("Folder unavailable",listingError ?: "Cannot read this location.")
            return
        }
        val directories=data.folders.let{paths->if(sizeSort&&catalog!=null)paths.sortedByDescending{catalog?.totals?.get(it)?:0} else paths.sortedBy{it.lowercase(Locale.ROOT)}}
        val files=data.items.let{if(sizeSort)it.sortedByDescending{f->f.bytes} else it.sortedBy{f->f.file.name.lowercase(Locale.ROOT)}}
        section(directories.size.toString()+" folders · "+files.size+" files"+if(data.skipped>0)" · "+data.skipped+" unavailable" else "")
        directories.take(limit).forEach{folderRow(it)}
        files.take((limit-directories.size).coerceAtLeast(0)).forEach{fileRow(it,showPath=false)}
        if(directories.size+files.size>limit)row("Show more" to {limit+=80;render(false)})
        if(directories.isEmpty()&&files.isEmpty())message("Empty folder","No accessible entries.")
    }
    private fun largestPage() {
        val s=snapshot ?: return
        row("Overview" to {switch("Home")},"Organize largest" to {group()})
        section("Largest accessible files","Logical file sizes, not guaranteed recoverable space.")
        (catalog?.storage?.largest ?: s.items.sortedByDescending{it.bytes}).take(limit).forEach{fileRow(it)}
        if(s.items.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun scopeLabel(scope:Recovery.SearchScope)=
        (if(scope.folder.isEmpty())"Internal storage" else "/"+scope.folder)+if(scope.recursive)" · subfolders" else " · this level only"
    private fun chooseScope() {
        val paths=listOf("",folder,searchScope.folder).distinct()
        val options=paths.map{if(it.isEmpty())"Internal storage" else "/"+it}+"Choose folder…"
        AlertDialog.Builder(this).setTitle("Search location").setItems(options.toTypedArray()){_,i->
            if(i==paths.size)pickScope(searchScope.folder) else setScope(paths[i])
        }.show()
    }
    private fun pickScope(path:String) {
        browseWorker.submit {
            try {
                val dirs=Recovery.list(storageRoot(),path).folders.sorted()
                ui {
                    if(!granted())return@ui
                    val options=listOf("Use this folder")+(if(path.isNotEmpty())listOf("Up one level") else emptyList())+dirs.map{it.substringAfterLast('/')}
                    AlertDialog.Builder(this).setTitle(if(path.isEmpty())"Internal storage" else "/"+path)
                        .setItems(options.toTypedArray()){_,i->
                            if(i==0)setScope(path)
                            else if(path.isNotEmpty()&&i==1)pickScope(path.substringBeforeLast('/',""))
                            else pickScope(dirs[i-(if(path.isEmpty())1 else 2)])
                        }.show()
                }
            }catch(e:Exception){update("Folder unavailable: "+e.message)}
        }
    }
    private fun setScope(path:String) {
        searchScope=Recovery.SearchScope(path,searchScope.recursive)
        if(query.text.isNotBlank())find() else render()
    }
    private fun orderedHits()=searchSort.sorted(localHits){it.item}
    private fun chooseSort() {
        val options=Recovery.SortOrder.entries.toTypedArray()
        AlertDialog.Builder(this).setTitle("Sort results")
            .setSingleChoiceItems(options.map{it.label}.toTypedArray(),options.indexOf(searchSort)){dialog,i->
                searchSort=options[i];dialog.dismiss();render()
            }.setNegativeButton("Cancel",null).show()
    }
    private fun searchPage() {
        row("Location: "+(if(searchScope.folder.isEmpty())"Storage" else searchScope.folder.substringAfterLast('/')) to {chooseScope()},
            (if(searchScope.recursive)"Subfolders: on" else "Subfolders: off") to {
                searchScope=searchScope.copy(recursive=!searchScope.recursive)
                if(query.text.isNotBlank())find() else render()
            })
        section(scopeLabel(searchScope))
        row("Sort: "+searchSort.label to {chooseSort()},"Select shown" to {
            orderedHits().take(limit).forEach{selected[it.item.path]=it.item};render(false)
        })
        row("AI group results" to {group()},"Live search" to {find(true)},primary=true)
        if(searchTerm.isEmpty()) {message("Search by name or content","Wildcards: *.zip, report-??.pdf, Download/**/*.apk. * matches any number of characters; ? matches one. ** crosses folders. Plain text also searches indexed contents.");return}
        section("Results for "+searchTerm,scopeLabel(resultScope)+"\n"+searchDetail)
        if(localHits.isEmpty())message(if(searching)"Searching…" else "No matching files",if(searching)"Results appear as they are found." else "Try another pattern, or index more content for meaning-based search.")
        orderedHits().take(limit).forEach{fileRow(it.item,it.evidence,it.part)}
        if(localHits.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun groupsPage() {
        val g=openedGroup
        if(g!=null&&!expanded()){groupMembers(g,false);return}
        row("AI organize" to {group()},"Largest files" to {switch("Largest")},primary=true)
        if(aiGroups.isEmpty()){message("Organize scattered files","Search by goal, select files or review the largest files. AI examines bounded sets of paths and extracted content.");return}
        section("AI review groups",groupDetail)
        aiGroups.forEach{groupCard(it)}
    }
    private fun groupMembers(g:ReviewGroup,inPane:Boolean) {
        if(!inPane)row("All groups" to {openedGroup=null;focusedFile=null;render()})
        section(g.name,g.members.size.toString()+" files · "+bytes(g.members.sumOf{it.bytes})+" logical size")
        if(g.potentialBytes!=null)content.addView(label(bytes(g.potentialBytes)+" possible savings · retain one copy",14,accent,true))
        content.addView(label(g.reason,12,muted).apply{setPadding(0,dp(4),0,dp(8))})
        row("Select all" to {g.members.forEach{selected[it.path]=it};render(false)},"Share copies" to {share(g.members)})
        g.members.take(limit).forEach{fileRow(it)}
        if(g.members.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun groupCard(g:ReviewGroup) {
        val c=fileLine()
        val active=openedGroup==g && expanded()
        val r=horizontal().apply{gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(56);setPadding(dp(5),dp(7),dp(5),dp(7))
            if(active)setBackgroundColor(Color.rgb(54,43,36))}
        if(active)r.addView(View(this).apply{setBackgroundColor(accent)},LinearLayout.LayoutParams(dp(3),dp(42)).apply{marginEnd=dp(8)})
        val text=vertical()
        text.addView(label(g.name,15,ink,true).apply{maxLines=2;ellipsize=TextUtils.TruncateAt.END})
        text.addView(label(g.members.size.toString()+" files · "+(if(g.potentialBytes!=null)bytes(g.potentialBytes)+" possible" else bytes(g.members.sumOf{it.bytes})),12,muted))
        r.addView(text,LinearLayout.LayoutParams(0,-2,1f))
        r.addView(label("›",20,muted))
        c.addView(r)
        r.setOnClickListener{openedGroup=g;focusedFile=null;limit=80;render();detailScroll.scrollTo(0,0)}
    }
    private fun copiesPage() {
        val g=openedGroup
        if(g!=null&&!expanded()){groupMembers(g,false);return}
        row("Storage" to {switch("Home")},"Scan copies" to {scanCopies()})
        val result=duplicates
        if(result==null){message("Exact duplicates","Compare SHA-256 hashes of same-size files at least 1 MiB. No files are removed.");return}
        section(bytes(result.groups.sumOf{it.potentialBytes})+" possible savings",result.groups.size.toString()+" groups · "+result.unreadable+" failed hashes. Retain one copy; backup and dependencies are not verified.")
        result.groups.take(limit).forEach{g->
            groupCard(ReviewGroup(g.members.first().file.name,"Exact content hash at scan time. Review each location before acting.",g.members,g.potentialBytes))
        }
        if(result.groups.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun current():Recovery.Snapshot? {
        if(!granted()){status.text="Storage access unavailable";return null}
        return snapshot.also{if(it==null)status.text="Scan storage first"}
    }
    private fun scan() {
        if(analyzing||!allowed())return
        analyzing=true
        val generation=++censusGeneration
        analysisMessage="Analyzing shared storage · browsing and search remain available"
        refreshWork()
        if(page=="Home")render(false)
        censusJob=censusWorker.submit {
            try {
                val result=Recovery.scan(storageRoot()){line->ui{
                    if(generation==censusGeneration){analysisMessage=line;refreshWork()}
                }}
                val derived=Catalog.build(result)
                check(granted()){"Storage access revoked"}
                ui {
                    if(generation==censusGeneration && granted()) {
                        snapshot=result;catalog=derived;duplicates=null;openedGroup=null;focusedFile=null
                        if(page=="Category"){page="Home";categoryItems=emptyList()}
                        analysisMessage=result.items.size.toString()+" files · "+bytes(result.bytes)+" · "+result.elapsedMs+" ms · "+result.skipped+" skipped"
                        analyzing=false;refreshWork()
                        if(page=="Home"||page=="Files"||page=="Category"||page=="Copies")render(false)
                    }
                }
            }catch(e:Exception){ui{
                if(generation==censusGeneration){
                    analyzing=false;analysisMessage="Storage analysis failed: "+(e.message ?: e.javaClass.simpleName);refreshWork()
                    if(page=="Home")render(false)
                }
            }}
        }
    }
    private fun indexBatch() {
        val s=current() ?: run { status.text="Analyze storage on Home before content indexing";return }
        runTask {
            val report=index.scanShared(s){update(it)}
            val stats=index.sharedStats(s)
            ui{indexStats=stats;status.text=report;render(false)}
        }
    }
    private fun scanCopies() {
        val s=current() ?: return
        page="Copies";limit=80;duplicates=null;openedGroup=null;focusedFile=null;render()
        runTask {
            val result=Recovery.duplicates(s){update(it)}
            check(granted())
            ui{duplicates=result;status.text="Duplicate scan · "+result.elapsedMs+" ms";render()}
        }
    }
    private fun find(forceLive:Boolean=false) {
        if(!allowed())return
        val term=query.text.toString().trim()
        if(term.isEmpty()||term.length>512){status.text="Enter a search pattern of 1–512 characters";return}
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(query.windowToken,0)
        searchJob?.cancel(true)
        val generation=++searchGeneration
        if(page=="Files")searchScope=Recovery.SearchScope(folder,true)
        val scope=searchScope
        resultScope=scope
        val cached=if(forceLive)null else snapshot
        val pattern=Recovery.NamePattern(term)
        page="Search";focusedFile=null;openedGroup=null;searchTerm=term;localHits=emptyList();searchDetail="Searching…";limit=80;searching=true;render()
        searchJob=searchWorker.submit {
            try {
                val started=System.nanoTime()
                val accumulated=linkedMapOf<String,Match>()
                val nameDetail:String
                if(cached!=null) {
                    var count=0L;var stale=0
                    for(item in cached.items) {
                        if(Thread.currentThread().isInterrupted)throw InterruptedException()
                        if(scope.includes(item.path)&&pattern.matches(scope.relative(item.path))) {
                            count++
                            if(accumulated.size<5000){
                                if(Recovery.unchanged(item))accumulated[item.path]=Match(item) else stale++
                            }
                        }
                    }
                    nameDetail=count.toString()+" snapshot name matches"+(if(stale>0)" · "+stale+" changed" else "")+" · Live search includes new files"
                } else {
                    val result=Recovery.searchNames(storageRoot(),term,startPath=scope.folder,recursive=scope.recursive){batch,count,visited,skipped->
                        if(Thread.currentThread().isInterrupted)throw InterruptedException()
                        batch.forEach{accumulated[it.path]=Match(it)}
                        val visible=accumulated.values.toList()
                        ui {
                            if(generation==searchGeneration && granted()){
                                val previous=localHits.size
                                localHits=visible
                                searchDetail=count.toString()+" matches · "+visited+" files checked · "+skipped+" skipped · searching"
                                status.text=searchDetail
                                if(page=="Search" && visible.size!=previous && (previous<limit||searchSort!=Recovery.SortOrder.RELEVANCE))render(false)
                            }
                        }
                    }
                    nameDetail=result.matched.toString()+" live name matches · "+result.visited+" checked · "+result.skipped+" skipped"
                }
                val names=accumulated.values.toList()
                ui {
                    if(generation==searchGeneration&&granted()){
                        localHits=names;searchDetail=nameDetail+(if(pattern.wildcard)"" else " · checking indexed content")
                        if(page=="Search")render(false)
                    }
                }
                var contentDetail=""
                if(!pattern.wildcard) {
                    try {
                        val indexed=searchIndex.sharedSearch(storageRoot(),term,80,scope)
                        val ranked=linkedMapOf<String,Match>()
                        val base=storageRoot().canonicalFile
                        for(hit in indexed.first) {
                            if(Thread.currentThread().isInterrupted)throw InterruptedException()
                            val file=File(base,hit.path)
                            val item=Recovery.Item(file,hit.path,file.length(),file.lastModified())
                            if(Recovery.unchanged(item))ranked[hit.path]=Match(item,hit.text,hit.part)
                        }
                        accumulated.forEach{(path,match)->ranked.putIfAbsent(path,match)}
                        accumulated.clear();accumulated.putAll(ranked)
                        contentDetail=" · "+indexed.first.size+" indexed candidates (partial coverage)"
                    }catch(e:InterruptedException){throw e}
                    catch(e:Exception){contentDetail=" · content search unavailable: "+(e.message ?: e.javaClass.simpleName)}
                }
                check(granted()){"Storage access revoked"}
                val matches=accumulated.values.toList()
                val detail=nameDetail+contentDetail+" · "+(System.nanoTime()-started)/1_000_000+" ms"+if(matches.size>=5000)" · showing first "+matches.size+"; refine pattern" else ""
                ui {
                    if(generation==searchGeneration && granted()){
                        localHits=matches;searchDetail=detail;status.text=detail;searching=false;refreshWork()
                        if(page=="Search")render(false)
                    }
                }
            }catch(e:Exception){ui {
                if(generation==searchGeneration){
                    searching=false;searchDetail="Search incomplete: "+(e.message ?: e.javaClass.simpleName);status.text=searchDetail
                    refreshWork();if(page=="Search")render(false)
                }
            }}
        }
    }
    private fun group(folderScope:Boolean=false) {
        if(busy)return
        if(!allowed())return
        if(!keys.configured()){preferences();return}
        val term=query.text.toString().trim()
        val explicit=selected.values.toList()
        val targetFolder=folder
        val s=snapshot
        val searchResults=if(term==searchTerm)orderedHits().map{it.item} else emptyList()
        if(explicit.isEmpty()&&!folderScope&&term.isNotEmpty()&&(searching||term!=searchTerm)){
            if(!searching)find()
            else status.text="Finish or stop the search before grouping."
            return
        }
        if(explicit.isEmpty()&&!folderScope&&term.isEmpty()&&s==null){status.text="Analyze storage on Home or select files to organize";return}
        runTask {
            val candidates=when {
                explicit.isNotEmpty()->explicit
                folderScope->if(s!=null)s.items.filter{targetFolder.isEmpty()||it.path.startsWith(targetFolder+"/")}.sortedByDescending{it.bytes}
                    else Recovery.list(storageRoot(),targetFolder).items.sortedByDescending{it.bytes}
                term.isNotEmpty()->searchResults
                else->s!!.items.sortedByDescending{it.bytes}
            }
            val items=candidates.filter(Recovery::unchanged).distinctBy{it.path}.take(80)
            require(items.isNotEmpty()){"No candidates; select files or refine the search"}
            val modelCandidates=items.mapIndexed{i,item->
                if(Thread.currentThread().isInterrupted)throw InterruptedException()
                update("Preparing AI evidence "+(i+1)+"/"+items.size)
                val excerpt=try {index.localExcerpt(item.file)} catch(e:InterruptedException){throw e} catch(e:Exception){""}
                check(Recovery.unchanged(item)){"A file changed; refresh"}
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
                    ui{aiGroups=groups;openedGroup=null;focusedFile=null;groupDetail=items.size.toString()+" of "+available+" candidates · AI suggestions, not deletion decisions";page="Groups";limit=80;status.text="Haiku · "+response.elapsedMs+" ms · "+response.usage;render()}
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
        if(!granted()||items.isEmpty())return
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
        busy=true;refreshWork();status.text="Working…"
        worker.execute{
            running=Thread.currentThread()
            try{action()}catch(e:InterruptedException){update("Stopped; committed index entries are retained")}
            catch(e:Exception){update("Error: "+(e.message ?: e.javaClass.simpleName))}
            finally{running=null;Thread.interrupted();ui{busy=false;refreshWork()}}
        }
    }
    @Deprecated("Use platform back dispatch")
    override fun onBackPressed() {
        if(focusedFile!=null){focusedFile=null;render(false);return}
        if(openedGroup!=null){openedGroup=null;render();return}
        if(page=="Files"&&folder.isNotEmpty()){folder=folder.substringBeforeLast('/',"");limit=80;render();return}
        if(page!="Home"){switch("Home");return}
        super.onBackPressed()
    }
    override fun onConfigurationChanged(newConfig:android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val current=focusedFile
        if(expanded())fileDialog?.dismiss()
        render(false)
        if(!expanded() && current!=null && fileDialog==null && granted())showFile(current.item,current.evidence,current.part)
    }
    override fun onDestroy(){
        stopAll();browseWorker.shutdownNow();censusWorker.shutdownNow()
        searchWorker.execute{searchIndex.dispose()};searchWorker.shutdown()
        worker.execute{index.dispose()};worker.shutdown();super.onDestroy()
    }
}
