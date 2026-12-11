package com.issisx.filemanager

import java.util.Locale

/** Each accessible file contributes to exactly one extension-based category. */
enum class StorageKind(val label:String,val color:Int,val extensions:Set<String>) {
    VIDEO("Video",0xffa18aa8.toInt(),setOf("mp4","mkv","webm","mov","avi","m4v","3gp","mpeg","mpg","ts","flv")),
    ARCHIVES("Archives",0xffc4a66c.toInt(),setOf("zip","rar","7z","tar","gz","bz2","xz","tgz","zst","iso")),
    PHOTOS("Photos",0xff8499bd.toInt(),setOf("jpg","jpeg","png","webp","gif","heic","heif","bmp","tif","tiff","dng","avif","svg")),
    AUDIO("Audio",0xff83a59d.toInt(),setOf("mp3","m4a","aac","flac","wav","ogg","opus","amr","wma")),
    DOCUMENTS("Documents",0xff9b9c83.toInt(),setOf("pdf","doc","docx","xls","xlsx","ppt","pptx","txt","md","rtf","csv","epub","odt","ods","odp")),
    APPS("App packages",0xffa88472.toInt(),setOf("apk","apks","xapk","aab")),
    OTHER("Other",0xff777a83.toInt(),emptySet());
    companion object {
        fun classify(item:Recovery.Item):StorageKind {
            val ext=item.file.extension.lowercase(Locale.ROOT)
            return entries.firstOrNull{ext in it.extensions} ?: OTHER
        }
    }
}
data class StorageBreakdown(val categories:List<Category>,val largeArchives:List<Recovery.Item>,val largest:List<Recovery.Item>) {
    data class Category(val kind:StorageKind,val items:List<Recovery.Item>,val bytes:Long)
    companion object {
        const val LARGE_ARCHIVE_BYTES=100L*1024*1024
        fun build(items:List<Recovery.Item>):StorageBreakdown {
            val ordered=Recovery.SortOrder.SIZE_DESC.sorted(items){it}
            val grouped=ordered.groupBy(StorageKind::classify)
            val categories=StorageKind.entries.map { kind->
                val members=grouped[kind].orEmpty()
                Category(kind,members,members.sumOf{it.bytes})
            }.sortedByDescending{it.bytes}
            return StorageBreakdown(categories,grouped[StorageKind.ARCHIVES].orEmpty().filter{it.bytes>=LARGE_ARCHIVE_BYTES},ordered)
        }
    }
}
