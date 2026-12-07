package dev.chessvision.app.storage

import android.content.Context
import java.io.File

object StoragePolicy {
    const val MIB=1024L*1024
    const val GIB=1024L*MIB
    const val RESERVE=512L*MIB
    const val CACHE_LIMIT=128L*MIB
    data class Limits(val imagesGiB:Int=4,val videoGiB:Int=0) {
        init { require(imagesGiB in listOf(1,2,4,8) && videoGiB in listOf(0,2,4,8,16)) }
        val imagesBytes get()=imagesGiB*GIB
        val videoBytes get()=videoGiB*GIB
    }
    fun read(context:Context):Limits {
        val p=context.getSharedPreferences("storage-limits",0)
        return runCatching { Limits(p.getInt("images",4),p.getInt("video",0)) }.getOrDefault(Limits())
    }
    fun save(context:Context,limits:Limits) {
        check(context.getSharedPreferences("storage-limits",0).edit()
            .putInt("images",limits.imagesGiB).putInt("video",limits.videoGiB).commit())
    }
    /** Only managed, reproducible cache and expired export copies; never recordings/evidence. */
    fun cleanTemporary(context:Context,now:Long=System.currentTimeMillis()) {
        val roots=listOf(File(context.cacheDir,"working-export-cache"),File(context.filesDir,"working-export-cache"))
        val files=roots.flatMap { root -> root.listFiles()?.filter { it.isFile } ?: emptyList() }.sortedBy { it.lastModified() }
        var bytes=files.sumOf { it.length() }
        for(file in files) if(bytes>CACHE_LIMIT || now-file.lastModified()>7*86_400_000L) {
            val length=file.length();if(file.delete()) bytes-=length
        }
        File(context.filesDir,"pending-exports").listFiles()?.filter { it.isFile && now-it.lastModified()>86_400_000L }
            ?.forEach { it.delete() }
    }
}
