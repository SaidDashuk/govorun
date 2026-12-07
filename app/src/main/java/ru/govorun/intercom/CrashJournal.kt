package ru.govorun.intercom

import java.io.File
import java.io.FileOutputStream
import java.time.Instant

// Callers supply only fixed stage labels, platform metadata, counts and booleans.
// In particular, never persist exception messages, thread names or signalling data.
internal class CrashJournal(private val dir:File, private val limit:Int=96*1024) {
    private val current=File(dir,"events")
    private val previous=File(dir,"previous")
    private val marker=File(dir,"crash")

    @Synchronized fun event(stage:String, cause:Throwable?=null, fatal:Boolean=false) {
        runCatching {
            dir.mkdirs()
            if(fatal) marker.createNewFile()
            val line=buildString {
                append(Instant.now()).append(' ').appendLine(stage.take(240))
                var error=cause
                repeat(5) {
                    val ex=error ?: return@buildString
                    append("  ").appendLine(ex.javaClass.name)
                    ex.stackTrace.take(28).forEach { frame ->
                        append("    ").append(frame.className).append('.').append(frame.methodName)
                            .append(':').appendLine(frame.lineNumber)
                    }
                    error=ex.cause
                }
            }.take(16000).toByteArray()
            if(current.length()+line.size>limit) {
                previous.delete()
                if(!current.renameTo(previous)) current.delete()
            }
            FileOutputStream(current,true).use { stream ->
                stream.write(line)
                if(fatal) stream.fd.sync()
            }
        }
    }
    fun handler(next:Thread.UncaughtExceptionHandler) = Thread.UncaughtExceptionHandler { thread, error ->
        try { event("process.uncaught",error,true) }
        finally { next.uncaughtException(thread,error) }
    }
    @Synchronized fun read():String = listOf(previous,current).joinToString("") {
        runCatching { if(it.isFile) it.readText() else "" }.getOrDefault("")
    }
    fun hasCrash()=runCatching { marker.exists() }.getOrDefault(false)
    fun acknowledge() { runCatching { marker.delete() } }
    @Synchronized fun clear():Boolean = runCatching {
        listOf(previous,current,marker).all { !it.exists() || it.delete() }
    }.getOrDefault(false)
}
