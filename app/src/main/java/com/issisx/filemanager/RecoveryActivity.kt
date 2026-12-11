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
    @Volatile private var analyzing=false
    private lateinit var files:FileCatalog
    private var initializedCatalog=false
    private var catalogSummary:FileCatalog.Summary?=null
    private var largestItems=emptyList<Recovery.Item>()
    private var homeFolders=emptyList<FileCatalog.FolderTotal>()
    private var browseFolders=emptyMap<String,FileCatalog.FolderTotal>()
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
    private lateinit var query:EditText
    private lateinit var searchBar:LinearLayout
    private lateinit var selectionBar:LinearLayout
    private lateinit var selectionLabel:TextView
    private lateinit var cancel:Button
    private lateinit var engineStatus:TextView
    private lateinit var engineIcon:ImageView
    private var searchEngine="Local · file names"
    private var searchUsesAi=false
    private var taskEngine:String?=null
    private var taskUsesAi=false
    private lateinit var offloadJournal:OffloadJournal
    private var driveContinuation:((String)->Unit)?=null
    private var cleanupGroups=emptyList<Cleanup.Group>()
    private var cleanupCoverage=""
    private data class CleanupReview(val reviewed:Set<Triple<String,Long,Long>>,val groups:List<ReviewGroup>)
    private val cleanupReviews=mutableMapOf<String,CleanupReview>()
    private fun reviewKey(item:Recovery.Item)=Triple(item.path,item.bytes,item.modified)
    private var receipts=emptyList<OffloadJournal.Entry>()
    private val tabs=linkedMapOf<String,Button>()
    private var busy=false
    @Volatile private var running:Thread?=null
    @Volatile private var page="Files"
    @Volatile private var folder=""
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
    private val bg=Color.rgb(17,19,23)
    private val surface=Color.rgb(23,26,31)
    private val raised=Color.rgb(32,37,44)
    private val line=Color.rgb(43,48,56)
    private val ink=Color.rgb(229,233,239)
    private val muted=Color.rgb(157,165,177)
    private val accent=Color.rgb(151,181,220)
    private val darkInk=Color.rgb(20,28,40)

    private data class Match(val item:Recovery.Item,val evidence:String="",val part:String="",val semantic:Boolean=false)
    private data class ReviewGroup(val name:String,val reason:String,val members:List<Recovery.Item>,val ai:Boolean=false,val cleanup:Boolean=false)
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        index=Index(applicationContext); searchIndex=Index(applicationContext); keys=ApiKeyStore(this); files=FileCatalog.get(applicationContext); offloadJournal=OffloadJournal(applicationContext)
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
        title=label("Files",18,ink,true)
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
        val engineRow=horizontal().apply{gravity=Gravity.CENTER_VERTICAL;setPadding(dp(14),0,dp(14),dp(4))}
        engineIcon=ImageView(this).apply{setImageResource(R.drawable.ic_ai_outline);visibility=View.GONE;contentDescription="AI"}
        engineRow.addView(engineIcon,LinearLayout.LayoutParams(dp(16),dp(16)).apply{marginEnd=dp(5)})
        engineStatus=label("",11,muted);engineRow.addView(engineStatus);root.addView(engineRow)
        scroll=ScrollView(this).apply { isFillViewport=true; clipToPadding=false }
        content=vertical().apply { setPadding(dp(12),0,dp(12),dp(8)) }
        scroll.addView(content);root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        selectionBar=horizontal().apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(12),dp(4),dp(12),dp(4)); setBackgroundColor(raised) }
        selectionLabel=label("",13,ink,true)
        selectionBar.addView(selectionLabel,LinearLayout.LayoutParams(0,-2,1f))
        selectionBar.addView(button("Clear",false){ selected.clear(); render() })
        selectionBar.addView(button("Actions",true){ selectionActions() })
        root.addView(selectionBar)
        val nav=horizontal().apply { setPadding(dp(4),0,dp(4),0); setBackgroundColor(surface) }
        for(name in listOf("Home","Files","Search","Groups")) {
            val b=button(name,false){ switch(name) }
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
            stopAll()
            catalogSummary=null;largestItems=emptyList();homeFolders=emptyList();browseFolders=emptyMap();cleanupGroups=emptyList();cleanupReviews.clear();receipts=emptyList();driveContinuation=null;initializedCatalog=false;selected.clear();localHits=emptyList();aiGroups=emptyList();duplicates=null;openedGroup=null;indexStats=null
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
            if(!initializedCatalog){initializedCatalog=true;scan(false)}
        }
    }
    private fun switch(name:String) {
        page=name;limit=80;openedGroup=null;render()
        if(name=="Largest")refreshCatalogView()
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
                analysisMessage="Discovery paused · saved catalog retained"
                refreshCatalogView()
            }
        }
        refreshWork()
    }
    private fun refreshWork() {
        cancel.visibility=if(busy||searching||analyzing)View.VISIBLE else View.GONE
        cancel.text=when{busy->"Stop task";searching->"Stop search";else->"Stop scan"}
        analysisStatus.text=analysisMessage
        analysisStatus.visibility=if(analysisMessage.isBlank())View.GONE else View.VISIBLE
        if(::engineStatus.isInitialized){
            val text=taskEngine ?: when(page){"Search"->searchEngine;"Groups"->if(openedGroup?.ai ?: aiGroups.isNotEmpty())"Claude · AI suggestions" else "Local · review";else->"Local · files & storage"}
            val ai=if(taskEngine!=null)taskUsesAi else (page=="Search"&&searchUsesAi)||(page=="Groups"&&(openedGroup?.ai ?: aiGroups.isNotEmpty()))
            engineStatus.text=text;engineIcon.visibility=if(ai)View.VISIBLE else View.GONE
        }
    }
    private fun invalidateBrowse() {
        browseGeneration++;browseJob?.cancel(true)
        listingPath=null;listing=null;loadingPath=null;listingError=null;browseFolders=emptyMap()
    }
    private fun loadDirectory(path:String) {
        if(loadingPath==path)return
        browseJob?.cancel(true)
        val generation=++browseGeneration
        loadingPath=path
        browseJob=browseWorker.submit {
            val result=try { Result.success(Recovery.list(storageRoot(),path)) }
                catch(e:Exception){Result.failure(e)}
            val totals=try {files.folderTotals(path).associateBy{it.path}} catch(e:Exception){emptyMap()}
            ui {
                if(generation==browseGeneration && granted()) {
                    loadingPath=null;listingPath=path;listing=result.getOrNull();browseFolders=totals
                    listingError=result.exceptionOrNull()?.message
                    if(page=="Files"&&folder==path)render(false)
                }
            }
        }
    }
    private fun render(resetScroll:Boolean=true) {
        title.text=when(page){"Files"->"Files";"Search"->"Search";"Groups"->"Review groups";"Largest"->"Largest files";"Copies"->"Duplicate files";"Cleanup"->"Cleanup recommendations";"Drive"->"Drive transfers";else->"Storage"}
        searchBar.visibility=if(page=="Home"||page=="Files"||page=="Search"||page=="Groups")View.VISIBLE else View.GONE
        query.hint=if(page=="Files"&&folder.isNotEmpty())"Search "+folder.substringAfterLast('/') else "Search files · *.zip"
        tabs.forEach{(name,b)->val active=name==page || (name=="Home" && page in setOf("Largest","Copies","Cleanup","Drive")); b.background=round(if(active)raised else surface,0);b.setTextColor(if(active)accent else muted);b.setTypeface(b.typeface,if(active)Typeface.BOLD else Typeface.NORMAL)}
        selectionBar.visibility=if(selected.isEmpty())View.GONE else View.VISIBLE
        selectionLabel.text=selected.size.toString()+" selected · "+bytes(selected.values.sumOf{it.bytes})
        refreshWork()
        content.removeAllViews()
        when(page) {
            "Files"->browse()
            "Search"->searchPage()
            "Groups"->groupsPage()
            "Largest"->largestPage()
            "Copies"->copiesPage()
            "Cleanup"->cleanupPage()
            "Drive"->drivePage()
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
        row((if(analyzing)"Analyzing…" else "Analyze storage") to {scan()},"Browse files" to {switch("Files")},primary=true)
        val s=catalogSummary
        if(s==null)message("File catalog","Loading saved discoveries. Browse and search are available immediately.")
        else section("Cataloged files",s.count.toString()+" files · "+bytes(s.bytes)+" logical size · "+s.pending+" directories pending · "+s.skipped+" skipped · "+s.provisional+" provisional")
        homeFolders.take(5).forEach{folderRow(it.path)}
        row("Largest files" to {switch("Largest")},"Exact duplicates" to {scanCopies()})
        row("Cleanup recommendations" to {analyzeCleanup()},"Drive transfers" to {showDriveReceipts()},primary=true)
        section("Intelligence")
        val ai=card()
        ai.addView(label("Claude Haiku 5.5",17,ink,true))
        ai.addView(label(if(keys.configured())"API key saved · ready for approved requests" else "Connect your Anthropic API key once.",12,muted))
        ai.addView(button(if(keys.configured())"Find & group files" else "Set up AI",true){if(keys.configured())switch("Groups") else preferences()})
        val local=card()
        local.addView(label("Content index",15,ink,true))
        val st=indexStats
        local.addView(label(if(st==null)"Build the local content index for meaning-based search. Encoder installs automatically on first use." else st.files.toString()+" cached file rows · "+st.chunks+" chunks · "+st.embedded+" current vectors\n"+st.states,12,muted))
        local.addView(button("Index next batch",false){indexBatch()})
        content.addView(label("Each batch processes up to 250 files. Scan and index status are separate.",11,muted))
    }
    private fun folderRow(path:String) {
        val c=fileLine()
        val r=horizontal().apply{gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(46)}
        r.addView(fileIcon(R.drawable.ic_folder_outline),LinearLayout.LayoutParams(dp(28),dp(24)).apply{marginEnd=dp(8)})
        val details=vertical()
        details.addView(label(path.substringAfterLast('/'),14,ink).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.END})
        val total=if(page=="Home")homeFolders.firstOrNull{it.path==path} else browseFolders[path]
        if(total!=null)details.addView(label(total.count.toString()+" cataloged · "+bytes(total.bytes),11,muted))
        else details.addView(label("Size not yet cataloged",11,muted))

        r.addView(details,LinearLayout.LayoutParams(0,-2,1f));r.addView(label("›",18,muted))
        c.addView(r)
        c.setOnClickListener{folder=path;page="Files";limit=80;render()}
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
    private fun fileRow(item:Recovery.Item,evidence:String="",part:String="",showPath:Boolean=true,semantic:Boolean=false) {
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
        r.setOnClickListener{open(item)};r.isClickable=true
        r.setOnLongClickListener{checkbox.isChecked=!checkbox.isChecked;true}
        c.addView(r)
        if(evidence.isNotBlank()) {
            c.addView(label((if(semantic)"AI · " else "Text · ")+part.ifBlank{"Indexed content"},11,accent).apply{setPadding(dp(6),dp(8),0,0)})
            c.addView(label(evidence.take(300),12,muted).apply{setPadding(dp(6),dp(2),dp(6),0);maxLines=5;ellipsize=TextUtils.TruncateAt.END})
        }
    }
    private fun browse() {
        if(!granted()) {
            message("Storage access required","Allow access to browse and search the files on this device.")
            row("Allow file access" to {allowed()},primary=true);return
        }
        val bar=horizontal().apply{gravity=Gravity.CENTER_VERTICAL}
        if(folder.isNotEmpty())bar.addView(button("Up",false){folder=folder.substringBeforeLast('/',"");limit=80;render()})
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
        val directories=data.folders.let{paths->if(sizeSort)paths.sortedWith(compareByDescending<String>{browseFolders[it]?.bytes?:-1}.thenBy{it.lowercase(Locale.ROOT)}) else paths.sortedBy{it.lowercase(Locale.ROOT)}}
        val files=data.items.let{if(sizeSort)it.sortedByDescending{f->f.bytes} else it.sortedBy{f->f.file.name.lowercase(Locale.ROOT)}}
        section(directories.size.toString()+" folders · "+files.size+" files"+if(data.skipped>0)" · "+data.skipped+" unavailable" else "")
        directories.take(limit).forEach{folderRow(it)}
        files.take((limit-directories.size).coerceAtLeast(0)).forEach{fileRow(it,showPath=false)}
        if(directories.size+files.size>limit)row("Show more" to {limit+=80;render(false)})
        if(directories.isEmpty()&&files.isEmpty())message("Empty folder","No accessible entries.")
    }
    private fun largestPage() {
        row("Overview" to {switch("Home")},"Organize largest" to {group()})
        val s=catalogSummary
        section("Largest cataloged files",if(s==null)"Loading saved entries…" else s.count.toString()+" cataloged · "+s.pending+" directories pending · provisional until verified")
        largestItems.take(limit).forEach{fileRow(it)}
        if(largestItems.size>limit)row("Show more" to {limit+=80;refreshCatalogView()})
        if(largestItems.isEmpty())message("Discovering files","Largest files appear as discoveries are committed. No full scan is required.")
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
    private fun pickScope(path:String,dialogTitle:String="Search location",onPicked:(String)->Unit={setScope(it)}) {
        browseWorker.submit {
            try {
                val dirs=Recovery.list(storageRoot(),path).folders.sorted()
                ui {
                    if(!granted())return@ui
                    val options=listOf("Use this folder")+(if(path.isNotEmpty())listOf("Up one level") else emptyList())+dirs.map{it.substringAfterLast('/')}
                    AlertDialog.Builder(this).setTitle(dialogTitle+"\n"+(if(path.isEmpty())"Internal storage" else "/"+path))
                        .setItems(options.toTypedArray()){_,i->
                            if(i==0)onPicked(path)
                            else if(path.isNotEmpty()&&i==1)pickScope(path.substringBeforeLast('/',""),dialogTitle,onPicked)
                            else pickScope(dirs[i-(if(path.isEmpty())1 else 2)],dialogTitle,onPicked)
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
                searchSort=options[i];dialog.dismiss();if(searchTerm.isNotEmpty())find() else render()
            }.setNegativeButton("Cancel",null).show()
    }
    private fun searchPage() {
        row("Location: "+(if(searchScope.folder.isEmpty())"Storage" else searchScope.folder.substringAfterLast('/')) to {chooseScope()},
            (if(searchScope.recursive)"Subfolders: on" else "Subfolders: off") to {
                searchScope=searchScope.copy(recursive=!searchScope.recursive)
                if(query.text.isNotBlank())find() else render()
            })
        section(scopeLabel(searchScope))
        row("Sort ▾" to {chooseSort()},"Select ▾" to {selectResults()})
        section("Order: "+searchSort.label)
        row("AI group results" to {group()},"Refresh location" to {find(true)},primary=true)
        if(searchTerm.isEmpty()) {message("Search by name or content","Wildcards: *.zip, report-??.pdf, Download/**/*.apk. * matches any number of characters; ? matches one. ** crosses folders. Plain text also searches indexed contents.");return}
        section("Results for "+searchTerm,scopeLabel(resultScope)+"\n"+searchDetail)
        if(localHits.isEmpty())message(if(searching)"Searching…" else "No catalog matches",if(searching)"Results appear as discoveries are committed." else "Catalog coverage may be incomplete. Try another pattern or refresh the location.")
        orderedHits().take(limit).forEach{fileRow(it.item,it.evidence,it.part,semantic=it.semantic)}
        if(localHits.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun groupsPage() {
        val g=openedGroup
        if(g!=null) {
            row("All groups" to {openedGroup=null;if(g.cleanup)page="Cleanup";render()},"Select all" to {g.members.forEach{selected[it.path]=it};render()})
            if(g.cleanup){
                val review=cleanupReviews[g.name]
                val examined=review?.reviewed?.size ?: 0
                section("Claude review: "+examined+" / "+g.members.size+" files")
                row("Analyze next batch" to {analyzeGroup(g)},"Offload group" to {startOffload(g.members)})
                review?.groups?.sortedByDescending{it.members.sumOf{f->f.bytes}}?.take(limit)?.forEach{groupCard(it)}
            }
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
        if(g.ai)c.addView(label("✧ Claude · suggested group",11,muted))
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
    private fun refreshCatalogView() {
        if(!granted())return
        val count=maxOf(160,limit+80)
        browseWorker.submit {
            try {
                val summary=files.summary()
                val largest=files.largest(count)
                val folders=files.folderTotals("")
                ui {
                    if(granted()){
                        catalogSummary=summary;largestItems=largest;homeFolders=folders
                        if(page=="Home"||page=="Largest")render(false)
                    }
                }
            }catch(e:Exception){update("Catalog read failed: "+e.message)}
        }
    }
    private fun scan(refresh:Boolean=true) {
        if(!allowed())return
        if(analyzing)return
        analyzing=true
        val generation=++censusGeneration
        analysisMessage="Loading saved catalog · browse and search remain available"
        refreshWork()
        censusJob=censusWorker.submit {
            var lastPublish=0L
            fun publish(force:Boolean=false){
                val now=System.nanoTime()
                if(!force && now-lastPublish<1_500_000_000L)return
                lastPublish=now
                val summary=files.summary()
                val largest=files.largest(160)
                val folders=files.folderTotals("")
                val visibleFolder=if(page=="Files")folder else null
                val visibleTotals=visibleFolder?.let{p->if(p.isEmpty())folders.associateBy{it.path} else files.folderTotals(p).associateBy{it.path}}
                ui {
                    if(generation==censusGeneration&&granted()){
                        catalogSummary=summary;homeFolders=folders
                        if(limit<=160)largestItems=largest
                        analysisMessage=summary.count.toString()+" cataloged · "+summary.pending+" directories pending · "+summary.skipped+" skipped · "+summary.provisional+" provisional"
                        refreshWork()
                        if(page=="Home"||page=="Largest")render(false)
                        else if(page=="Files"&&visibleFolder==folder&&listingPath==folder&&visibleTotals!=null&&visibleTotals!=browseFolders){
                            browseFolders=visibleTotals;render(false)
                        }
                    }
                }
            }
            try {
                publish(true)
                if(refresh)files.requestRefresh()
                if(files.summary().pending>0)files.populate({line->ui{
                    if(generation==censusGeneration){analysisMessage=line;refreshWork()}
                }},{publish()})
                publish(true)
                val final=files.summary()
                ui {
                    if(generation==censusGeneration&&granted()){
                        catalogSummary=final;analyzing=false
                        analysisMessage=final.count.toString()+" cataloged · "+final.skipped+" skipped · "+final.provisional+" provisional"
                        refreshWork()
                        if(page=="Home"||page=="Largest")render(false)
                        if(page=="Largest"&&limit>160)refreshCatalogView()
                        if(final.pending>0)scan(false)
                    }
                }
            }catch(e:Exception){ui{
                if(generation==censusGeneration){
                    analyzing=false;analysisMessage="Discovery stopped: "+(e.message ?: e.javaClass.simpleName);refreshWork()
                    if(page=="Home"||page=="Largest")render(false)
                }
            }}
        }
    }
    private fun indexBatch() {
        if(!allowed())return
        runTask("Local · content indexing") {
            val s=files.snapshot()
            require(s.items.isNotEmpty()){"No cataloged files yet"}
            val report=index.scanShared(s,{ui{taskEngine="Local AI · embedding content";taskUsesAi=true;refreshWork()}}){update(it)}
            val stats=index.sharedStats(s)
            ui{indexStats=stats;status.text=report;render(false)}
        }
    }
    private fun scanCopies() {
        if(!allowed())return
        page="Copies";limit=80;duplicates=null;render()
        runTask {
            val s=files.snapshot()
            require(s.items.isNotEmpty()){"No cataloged files yet"}
            val result=Recovery.duplicates(s){update(it)}
            check(granted())
            ui{duplicates=result;status.text="Duplicate scan · "+result.elapsedMs+" ms · catalog candidates only";render()}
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
        val sort=searchSort
        resultScope=scope
        val pattern=Recovery.NamePattern(term)
        searchEngine="Local · file names";searchUsesAi=false
        page="Search";searchTerm=term;localHits=emptyList();searchDetail="Searching saved catalog…";limit=80;searching=true;render()
        searchJob=searchWorker.submit {
            try {
                val semantic=linkedMapOf<String,Match>()
                var contentDetail=""
                fun publish(){
                    val queryStart=System.nanoTime()
                    val result=files.search(term,scope,sort)
                    val queryMs=(System.nanoTime()-queryStart)/1_000_000
                    val pending=files.pending(scope)
                    val ranked=linkedMapOf<String,Match>()
                    semantic.forEach{(p,m)->ranked[p]=m}
                    result.items.forEach{ranked.putIfAbsent(it.path,Match(it))}
                    val matches=ranked.values.toList()
                    val detail=result.matched.toString()+" catalog name matches"+contentDetail+" · "+pending+" directories pending in scope · "+queryMs+" ms catalog query"+
                        if(result.matched>5000)" · showing up to 5,000; refine pattern" else ""
                    ui{
                        if(generation==searchGeneration&&granted()){
                            localHits=matches;searchDetail=detail;status.text=detail
                            if(page=="Search")render(false)
                        }
                    }
                }
                publish()
                if(forceLive)files.requestRefresh(scope) else if(files.pending(scope)>0 || scope.folder.isNotEmpty())files.prioritize(scope)
                if(forceLive||files.pending(scope)>0)ui{if(generation==searchGeneration&&!analyzing)scan(false)}
                if(!pattern.wildcard){
                    try{
                        val indexed=searchIndex.sharedSearch(storageRoot(),term,80,scope)
                        val base=storageRoot().canonicalFile
                        indexed.first.forEach{hit->
                            val f=File(base,hit.path);val item=Recovery.Item(f,hit.path,f.length(),f.lastModified())
                            if(Recovery.unchanged(item))semantic[hit.path]=Match(item,hit.text,hit.part,(hit.semantic ?: 0.0)>0.0)
                        }
                        val neural=indexed.second.startsWith("Neural model:")
                        contentDetail=" · "+semantic.size+" indexed candidates"
                        ui{if(generation==searchGeneration){searchUsesAi=neural;searchEngine=if(neural) {if(semantic.values.any{it.semantic})"Local AI · semantic + text search" else "Local AI · query encoded; no semantic matches"} else "Local · text + file names";refreshWork()}}
                    }catch(e:InterruptedException){throw e}
                    catch(e:Exception){contentDetail=" · content retrieval unavailable"}
                    publish()
                }
                // Scope completion is independent of unrelated discovery. Re-read only after actual commits.
                var revision=files.revision()
                while(files.pending(scope)>0 && !Thread.currentThread().isInterrupted){
                    Thread.sleep(750)
                    val next=files.revision()
                    if(next!=revision){publish();revision=next}
                    if(!analyzing && files.pending(scope)>0)break
                }
                publish()
                ui{if(generation==searchGeneration){searching=false;refreshWork();if(page=="Search")render(false)}}
            }catch(e:Exception){ui{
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
        val searchResults=if(term==searchTerm)orderedHits().map{it.item} else emptyList()
        if(explicit.isEmpty()&&!folderScope&&term.isNotEmpty()&&term!=searchTerm){
            find()
            return
        }
        runTask("Local · preparing file evidence") {
            val scoped=if(explicit.isEmpty()&&folderScope)files.search("*",Recovery.SearchScope(targetFolder,true),Recovery.SortOrder.SIZE_DESC,80) else null
            val candidates=when {
                explicit.isNotEmpty()->explicit
                scoped!=null->scoped.items
                term.isNotEmpty()->searchResults
                else->files.largest(80)
            }
            val available=when {scoped!=null->scoped.matched;explicit.isEmpty()&&term.isBlank()->files.summary().count;else->candidates.size.toLong()}
            val items=candidates.filter(Recovery::unchanged).distinctBy{it.path}.take(80)
            require(items.isNotEmpty()){"No candidates; select files or refine the search"}
            val modelCandidates=items.mapIndexed{i,item->
                if(Thread.currentThread().isInterrupted)throw InterruptedException()
                update("Preparing AI evidence "+(i+1)+"/"+items.size)
                val excerpt=try {index.localExcerpt(item.file)} catch(e:InterruptedException){throw e} catch(e:Exception){""}
                check(Recovery.unchanged(item)){"A file changed; refresh"}
                Haiku.Candidate(item.path,excerpt,item.bytes,item.modified)
            }
            val goal=if(term.isBlank()||folderScope||explicit.isNotEmpty())"Group related files to recover storage" else term
            val plan=Haiku.prepare(goal,modelCandidates)
            ui{approve(plan,items,available.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())}
        }
    }
    private fun approve(plan:Haiku.Plan,items:List<Recovery.Item>,available:Int,onGroups:((List<ReviewGroup>)->Unit)?=null) {
        val body=vertical().apply{setPadding(dp(16),dp(8),dp(16),dp(8))}
        body.addView(label(items.size.toString()+" of "+available+" candidates · "+bytes(items.sumOf{it.bytes}),14,ink,true))
        body.addView(label("Sends paths, sizes and extracted excerpts to Anthropic. Your API account is billed for this request. No files will be changed.",13,muted))
        val detail=TextView(this).apply{text=plan.payload;setTextIsSelectable(true);textSize=11f;visibility=View.GONE}
        body.addView(button("Inspect exact request",false){detail.visibility=if(detail.visibility==View.GONE)View.VISIBLE else View.GONE})
        body.addView(detail)
        val sc=ScrollView(this).apply{addView(body)}
        AlertDialog.Builder(this).setTitle("Organize with Haiku").setView(sc).setNegativeButton("Cancel",null)
            .setPositiveButton("Run AI"){_,_->
                runTask("Claude · preparing request") {
                    check(granted()&&items.all(Recovery::unchanged)){"Files changed; rescan"}
                    val key=keys.read() ?: error("Set up your API key")
                    ui{taskEngine="Claude · AI request in progress";taskUsesAi=true;refreshWork()}
                    val response=Haiku.execute(plan,key)
                    check(granted())
                    val groups=response.groups.map{g->ReviewGroup(g.title,g.reason,g.refs.map{items[it-1]},ai=true)}.sortedByDescending{g->g.members.sumOf{it.bytes}}
                    ui{
                        status.text="Haiku · "+response.elapsedMs+" ms · "+response.usage
                        if(onGroups!=null)onGroups(groups) else {
                            aiGroups=groups;openedGroup=null;groupDetail=items.size.toString()+" of "+available+" candidates · ranked by logical bytes · AI suggestions, not deletion decisions";page="Groups";limit=80;render()
                        }
                    }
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
                if(input.text.isNotBlank()){val key=input.text.toString().trim();keys.save(key);check(keys.read()==key){"Saved key could not be read"}}
                else require(keys.configured()){"Enter an API key"}
                input.text.clear();dialog.dismiss();status.text="API key saved · not yet tested against Anthropic";render()
            }catch(e:Exception){input.error=e.message ?: "Could not save key"}
        }
    }
    private fun selectResults() {
        if(localHits.isEmpty())return
        val shown=orderedHits().take(limit)
        val all=localHits.toList()
        AlertDialog.Builder(this).setTitle("Select search results")
            .setItems(arrayOf("Select visible ("+shown.size+")","Select loaded ("+all.size+")","Clear selection")){_,i->
                when(i){
                    0->shown.forEach{selected[it.item.path]=it.item}
                    1->all.forEach{selected[it.item.path]=it.item}
                    else->selected.clear()
                }
                render(false)
            }.show()
    }
    private fun analyzeCleanup(){
        if(busy||!allowed())return
        page="Cleanup";openedGroup=null;limit=80;render()
        runTask("Local · ranking storage opportunities"){
            val snapshot=files.snapshot()
            val ranked=Cleanup.rank(snapshot.items)
            val summary=files.summary()
            ui{
                cleanupGroups=ranked
                // A fresh catalog may replace files. Retain only still-matching evidence.
                val groupsByName=ranked.associateBy{it.title}
                cleanupReviews.entries.removeAll{(name,review)->
                    val current=groupsByName[name]?.members?.mapTo(HashSet(),::reviewKey)
                    current==null||!current.containsAll(review.reviewed)
                }
                cleanupCoverage=snapshot.items.size.toString()+" cataloged files evaluated · "+summary.pending+" directories pending · "+summary.provisional+" provisional · "+summary.skipped+" skipped"
                if(page=="Cleanup")render(false)
                status.text="Cleanup analysis complete for current catalog"
            }
        }
    }
    private fun cleanupPage(){
        row("Refresh analysis" to {analyzeCleanup()},"Exact duplicates" to {scanCopies()})
        section("Potential offload opportunities",cleanupCoverage)
        content.addView(label("Ranked by logical file size. These are review candidates, not proven disposable files or guaranteed free space. Exact duplicates are separate and may overlap.",12,muted))
        if(duplicates!=null)content.addView(label(bytes(duplicates!!.groups.sumOf{it.potentialBytes})+" duplicate-copy potential (not added to totals)",13,ink,true))
        if(cleanupGroups.isEmpty())message("No recommendations yet","Analyze the current catalog. Discovery can continue independently.")
        cleanupGroups.take(limit).forEach{g->groupCard(ReviewGroup(g.title,g.reason,g.members,cleanup=true))}
        if(cleanupGroups.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun analyzeGroup(g:ReviewGroup){
        if(busy||!granted())return
        if(!keys.configured()){preferences();return}
        val previous=cleanupReviews[g.name]
        runTask("Local · preparing cleanup evidence"){
            val items=g.members.asSequence().filter{reviewKey(it) !in previous?.reviewed.orEmpty()}.filter(Recovery::unchanged).take(80).toList()
            require(items.isNotEmpty()){"No unreviewed current candidates; refresh cleanup analysis if files changed"}
            val candidates=items.mapIndexed{i,item->
                update("Preparing cleanup evidence "+(i+1)+"/"+items.size)
                val excerpt=try{index.localExcerpt(item.file)}catch(e:InterruptedException){throw e}catch(e:Exception){""}
                check(Recovery.unchanged(item)){"File changed; refresh"}
                Haiku.Candidate(item.path,excerpt,item.bytes,item.modified)
            }
            val plan=Haiku.prepare("Analyze cleanup group "+g.name+". Identify related projects, likely archival candidates and files needing review. Distinguish evidence from uncertainty. Never assume backup, non-use or safe deletion.",candidates)
            ui{approve(plan,items,g.members.size){groups->
                val prior=cleanupReviews[g.name]
                cleanupReviews[g.name]=CleanupReview(prior?.reviewed.orEmpty()+items.map(::reviewKey),prior?.groups.orEmpty()+groups)
                page="Groups";openedGroup=g;limit=80;render(false)
            }}
        }
    }
    private fun driveAuthorize(next:(String)->Unit){
        if(busy||driveContinuation!=null||!granted())return
        driveContinuation=next
        val request=com.google.android.gms.auth.api.identity.AuthorizationRequest.builder()
            .setRequestedScopes(listOf(com.google.android.gms.common.api.Scope(DriveOffload.SCOPE))).build()
        try{
            com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).authorize(request)
                .addOnSuccessListener(this){result->
                    if(result.hasResolution()){
                        try{startIntentSenderForResult(result.pendingIntent!!.intentSender,971,null,0,0,0)}
                        catch(e:Exception){driveContinuation=null;status.text="Google authorization could not open"}
                    }else acceptDrive(result.accessToken)
                }.addOnFailureListener(this){driveContinuation=null;status.text="Google authorization failed. Check app OAuth registration and account access."}
        }catch(e:Exception){driveContinuation=null;status.text="Google authorization unavailable"}
    }
    private fun acceptDrive(token:String?){
        val next=driveContinuation;driveContinuation=null
        if(token.isNullOrBlank()||next==null){status.text="Drive authorization cancelled or unavailable";return}
        next(token)
    }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode!=971)return
        if(resultCode!=RESULT_OK){driveContinuation=null;status.text="Drive authorization cancelled";return}
        try{acceptDrive(com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data).accessToken)}
        catch(e:Exception){driveContinuation=null;status.text="Drive authorization unavailable"}
    }
    private fun startOffload(items:List<Recovery.Item>){
        if(busy||!granted()||items.isEmpty())return
        val unique=items.distinctBy{it.path}
        AlertDialog.Builder(this).setTitle("Copy to Google Drive")
            .setMessage(unique.size.toString()+" files · "+bytes(unique.sumOf{it.bytes})+". Files are uploaded to your selected Google account's My Drive. Original paths are recorded in each remote file description. Drive quota and network usage apply. Nothing is deleted until a separate review and fresh verification.")
            .setNegativeButton("Cancel",null).setPositiveButton("Connect Google Drive"){_,_->driveAuthorize{token->confirmDriveAccount(token,unique)}}.show()
    }
    private fun confirmDriveAccount(token:String,items:List<Recovery.Item>){
        runTask("Google Drive · checking account"){
            val account=DriveOffload(token,offloadJournal).account()
            ui{
                AlertDialog.Builder(this).setTitle("Upload to "+account.email)
                    .setMessage(items.size.toString()+" files · "+bytes(items.sumOf{it.bytes})+". Upload can be resumed by selecting the same unchanged files again. Originals remain local.")
                    .setNegativeButton("Cancel",null).setPositiveButton("Upload"){_,_->uploadDrive(token,account,items)}.show()
            }
        }
    }
    private fun uploadDrive(token:String,account:DriveOffload.Account,items:List<Recovery.Item>){
        runTask("Google Drive · uploading and verifying"){
            val client=DriveOffload(token,offloadJournal)
            var verified=0;var attempted=0;val failures=ArrayList<String>()
            for((i,item) in items.withIndex()){
                if(Thread.currentThread().isInterrupted||!granted())break
                attempted++
                update("Drive "+(i+1)+"/"+items.size+" · hashing "+item.file.name)
                try{
                    client.upload(storageRoot(),item,account){sent,total->update("Drive "+(i+1)+"/"+items.size+" · "+bytes(sent)+" / "+bytes(total))}
                    verified++
                }catch(e:InterruptedException){break}
                catch(e:Exception){
                    val message=e.message.orEmpty()
                    failures.add(item.path+" · "+(if(message.startsWith("Drive ")||message.startsWith("Local ")||message.startsWith("File changed"))message.take(220) else "Upload or verification failed; retry safely"))
                    if(message.contains("HTTP 401")||message.contains("HTTP 403")||message.contains("HTTP 429"))break
                }
            }
            Thread.interrupted()
            val saved=offloadJournal.receipts(account.id)
            ui{
                receipts=saved;page="Drive";limit=80;render()
                status.text=verified.toString()+" of "+items.size+" verified · originals retained"
                val details=TextView(this).apply{text=status.text.toString()+"\nNot attempted: "+(items.size-attempted)+"\n"+failures.take(100).joinToString("\n")+(if(failures.size>100)"\nAdditional failures: "+(failures.size-100) else "");setTextIsSelectable(true);setPadding(dp(16),dp(8),dp(16),dp(8))}
                AlertDialog.Builder(this).setTitle("Drive upload results").setView(ScrollView(this).apply{addView(details)}).setPositiveButton("Done",null).show()
            }
        }
    }
    private fun showDriveReceipts(){
        driveAuthorize{token->
            runTask("Google Drive · loading receipts"){
                val account=DriveOffload(token,offloadJournal).account()
                val saved=offloadJournal.receipts(account.id)
                ui{receipts=saved;page="Drive";limit=80;render();status.text="Saved receipts for "+account.email}
            }
        }
    }
    private fun drivePage(){
        row("Refresh transfers" to {showDriveReceipts()},"Review visible removals" to {confirmDriveRemoval(receipts.take(limit).filter{it.verified&&!it.removed})})
        val ready=receipts.filter{it.verified&&!it.removed}
        section("Drive transfer history",ready.size.toString()+" verified receipts awaiting removal · "+bytes(ready.sumOf{it.bytes})+" logical bytes")
        content.addView(label("Receipt means verified at upload time. Remote copy and local content are checked again before any removal.",12,muted))
        receipts.take(limit).forEach{entry->
            val c=card();c.addView(label(entry.path,14,ink,true))
            c.addView(label(bytes(entry.bytes)+" · "+when{entry.removed->"Local original removed";entry.verified->"SHA-256 verified at upload";else->"Upload pending or not verified"},12,muted))
            if(entry.verified)c.addView(button("Open Drive copy",false){try{startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://drive.google.com/open?id="+Uri.encode(entry.remote))))}catch(e:Exception){status.text="Unable to open Drive copy"}})
            if(entry.verified&&!entry.removed)c.addView(button("Review removal",false){confirmDriveRemoval(listOf(entry))})
            if(!entry.verified)c.addView(button("Resume upload",false){startOffload(listOf(Recovery.Item(File(storageRoot().canonicalFile,entry.path),entry.path,entry.bytes,entry.modified)))})
        }
        if(receipts.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun confirmDriveRemoval(entries:List<OffloadJournal.Entry>){
        if(busy||entries.isEmpty()||!granted()||entries.any{!it.verified||it.removed})return
        val body=TextView(this).apply{text="Permanently remove the following local originals only after Google Drive and local SHA-256 checks pass again.\n\n"+entries.joinToString("\n"){it.path+" · "+bytes(it.bytes)};setTextIsSelectable(true);setPadding(dp(16),dp(12),dp(16),dp(12))}
        AlertDialog.Builder(this).setTitle("Review "+entries.size+" local removals · "+bytes(entries.sumOf{it.bytes}))
            .setView(ScrollView(this).apply{addView(body)}).setNegativeButton("Cancel",null)
            .setPositiveButton("Verify & delete local"){_,_->driveAuthorize{token->removeDrive(token,entries)}}.show()
    }
    private fun removeDrive(token:String,entries:List<OffloadJournal.Entry>){
        runTask("Google Drive · reverifying before local removal"){
            val client=DriveOffload(token,offloadJournal)
            val account=client.account()
            require(entries.all{it.account==account.id}){"Different Google account; no originals removed"}
            val removed=HashSet<String>();val errors=ArrayList<String>();var logical=0L;var attempted=0
            for(entry in entries){
                if(Thread.currentThread().isInterrupted||!granted())break
                attempted++
                update("Rechecking "+entry.path)
                try{
                    val base=storageRoot().canonicalFile
                    val item=Recovery.Item(File(base,entry.path),entry.path,entry.bytes,entry.modified)
                    val change=client.removeVerified(base,account,item,entry)
                    removed.add(entry.path);logical+=entry.bytes
                    val interrupted=Thread.interrupted()
                    try{
                        try{offloadJournal.save(entry.copy(removed=true))}finally{files.recordChange(change)}
                    }finally{if(interrupted)Thread.currentThread().interrupt()}
                    android.media.MediaScannerConnection.scanFile(this,arrayOf(item.file.absolutePath),null,null)
                }catch(e:InterruptedException){break}
                catch(e:Exception){errors.add(entry.path+" · "+(if(entry.path in removed)"Removed locally; receipt or catalog reconciliation failed" else "Verification failed; original retained"))
                    if(e.message.orEmpty().contains("HTTP 401")||e.message.orEmpty().contains("HTTP 403")||e.message.orEmpty().contains("HTTP 429"))break
                }
            }
            Thread.interrupted()
            val saved=offloadJournal.receipts(account.id)
            ui{
                searchGeneration++;searchJob?.cancel(true);searching=false
                removed.forEach{selected.remove(it)}
                localHits=localHits.filterNot{it.item.path in removed}
                aiGroups=emptyList();cleanupGroups=emptyList();cleanupReviews.clear();openedGroup=null;duplicates=null
                receipts=saved
                invalidateBrowse();refreshCatalogView()
                if(removed.isNotEmpty()&&!analyzing)scan(errors.isNotEmpty())
                status.text=removed.size.toString()+" local files removed · "+bytes(logical)+" logical bytes"
                render(false)
                val body=TextView(this).apply{text=status.text.toString()+"\nNot attempted: "+(entries.size-attempted)+"\n"+errors.joinToString("\n");setTextIsSelectable(true);setPadding(dp(16),dp(8),dp(16),dp(8))}
                AlertDialog.Builder(this).setTitle("Verified offload result").setView(ScrollView(this).apply{addView(body)}).setPositiveButton("Done",null).show()
            }
        }
    }
    private fun selectionActions() {
        if(busy||!granted()||selected.isEmpty())return
        val items=selected.values.toList()
        AlertDialog.Builder(this).setTitle(items.size.toString()+" files · "+bytes(items.sumOf{it.bytes}))
            .setItems(arrayOf("Move to folder…","Verified Google Drive offload…","Share copies","Delete permanently…")){_,i->
                when(i){
                    0->pickScope(folder,"Move to"){destination->confirmMutation(items,destination)}
                    1->startOffload(items)
                    2->share(items)
                    3->confirmMutation(items,null)
                }
            }.show()
    }
    private fun confirmMutation(items:List<Recovery.Item>,destination:String?) {
        if(busy||!granted()||items.isEmpty())return
        val deleting=destination==null
        val body=vertical().apply{setPadding(dp(16),dp(8),dp(16),dp(8))}
        body.addView(label(items.size.toString()+" files · "+bytes(items.sumOf{it.bytes})+" logical size",15,ink,true))
        body.addView(label(if(deleting)"Permanent deletion cannot be undone. Only the selected files will be removed. Check that you have any needed backups." else "Move to "+(if(destination!!.isEmpty())"Internal storage" else "/"+destination)+". Existing files will never intentionally be replaced. Moving within this device does not free storage.",13,muted))
        val paths=items.joinToString("\n"){it.path+" · "+bytes(it.bytes)}
        body.addView(label(paths,12,ink).apply{setTextIsSelectable(true);setPadding(0,dp(8),0,dp(8))})
        val sc=ScrollView(this).apply{addView(body)}
        val dialog=AlertDialog.Builder(this).setTitle(if(deleting)"Review permanent deletion" else "Review move")
            .setView(sc).setNegativeButton("Cancel",null).setPositiveButton(if(deleting)"Delete files" else "Move files",null).create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener{
            dialog.dismiss()
            if(deleting)AlertDialog.Builder(this).setTitle("Permanently delete "+items.size+" files?")
                .setMessage("This cannot be undone. The app cannot verify whether these files are backed up.")
                .setNegativeButton("Cancel",null).setPositiveButton("Delete permanently"){_,_->mutate(items,null)}.show()
            else mutate(items,destination)
        }
    }
    private fun mutate(items:List<Recovery.Item>,destination:String?) {
        if(busy||!granted())return
        searchGeneration++;searchJob?.cancel(true);searching=false
        runTask(if(destination==null)"Local · deleting selected files" else "Local · moving selected files") {
            val done=ArrayList<FileActions.Change>()
            val errors=ArrayList<String>()
            val catalogErrors=ArrayList<String>()
            var stopped=false
            for((i,item) in items.withIndex()){
                if(Thread.currentThread().isInterrupted||!granted()){stopped=true;break}
                update((if(destination==null)"Deleting " else "Moving ")+(i+1)+"/"+items.size)
                val change=try {
                    if(destination==null)FileActions.delete(storageRoot(),item) else FileActions.move(storageRoot(),item,destination)
                }catch(e:InterruptedException){stopped=true;break}
                catch(e:Exception){errors.add(item.path+" · "+(e.message ?: e.javaClass.simpleName));continue}
                done.add(change)
                // A cancellation after a successful filesystem mutation must not suppress reconciliation.
                val interrupted=Thread.interrupted()
                try{files.recordChange(change)}catch(e:Exception){catalogErrors.add(item.path+" · "+(e.message ?: e.javaClass.simpleName))}
                finally{if(interrupted)Thread.currentThread().interrupt()}
                try {
                    android.media.MediaScannerConnection.scanFile(this,
                        listOfNotNull(item.file.absolutePath,change.destination?.file?.absolutePath).toTypedArray(),null,null)
                }catch(e:Exception){/* Direct catalog reconciliation remains authoritative. */}
            }
            val removed=done.mapTo(HashSet()){it.source.path}
            val logical=done.sumOf{it.source.bytes}
            val report=(if(destination==null)"Deleted " else "Moved ")+done.size+" of "+items.size+" files · "+bytes(logical)+" logical bytes"+
                if(stopped)" · stopped" else ""
            ui{
                if(done.isNotEmpty()){
                    searchGeneration++;searchJob?.cancel(true);searching=false
                }
                removed.forEach{selected.remove(it)}
                localHits=localHits.filterNot{it.item.path in removed}
                aiGroups=aiGroups.map{it.copy(members=it.members.filterNot{f->f.path in removed})}.filter{it.members.isNotEmpty()}
                openedGroup=null;duplicates=null;cleanupGroups=emptyList();cleanupReviews.clear();invalidateBrowse()
                status.text=report
                if(removed.isNotEmpty()&&searchTerm.isNotEmpty())searchDetail="Files changed · refresh results to re-evaluate this search"
                render(false)
                refreshCatalogView()
                if(done.isNotEmpty()&&!analyzing)scan(catalogErrors.isNotEmpty())
                val details=buildString{
                    append(report)
                    if(destination==null)append("\nActual free-space change is determined by the filesystem.")
                    if(errors.isNotEmpty())append("\n\nFailed ("+errors.size+"):\n"+errors.joinToString("\n"))
                    if(catalogErrors.isNotEmpty())append("\n\nCatalog refresh required ("+catalogErrors.size+"):\n"+catalogErrors.joinToString("\n"))
                    val remaining=items.size-done.size-errors.size
                    if(remaining>0)append("\n\nNot attempted: "+remaining)
                }
                val view=TextView(this).apply{text=details;setTextIsSelectable(true);setPadding(dp(16),dp(8),dp(16),dp(8))}
                AlertDialog.Builder(this).setTitle("File operation result").setView(ScrollView(this).apply{addView(view)}).setPositiveButton("Done",null).show()
            }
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
    private fun runTask(engine:String="Local · file operation",action:()->Unit) {
        if(busy)return
        busy=true;taskEngine=engine;taskUsesAi=false;refreshWork();status.text="Working…"
        worker.execute{
            running=Thread.currentThread()
            try{action()}catch(e:InterruptedException){update("Stopped; committed index entries are retained")}
            catch(e:Exception){update("Error: "+(e.message ?: e.javaClass.simpleName))}
            finally{running=null;Thread.interrupted();ui{busy=false;taskEngine=null;taskUsesAi=false;refreshWork()}}
        }
    }
    @Deprecated("Use platform back dispatch")
    override fun onBackPressed() {
        if(openedGroup!=null){val g=openedGroup;openedGroup=null;if(g?.cleanup==true)page="Cleanup";render();return}
        if(page=="Files"&&folder.isNotEmpty()){folder=folder.substringBeforeLast('/',"");limit=80;render();return}
        if(page!="Home"){switch("Home");return}
        super.onBackPressed()
    }
    override fun onDestroy(){
        stopAll();browseWorker.shutdownNow();censusWorker.shutdownNow()
        searchWorker.execute{searchIndex.dispose()};searchWorker.shutdown()
        worker.execute{index.dispose();offloadJournal.close()};worker.shutdown();super.onDestroy()
    }
}
