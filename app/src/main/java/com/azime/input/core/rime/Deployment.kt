package com.azime.input.core.rime

import android.app.Service
import android.content.*
import android.os.*
import com.kingzcheung.xime.rime.RimeEngine
import com.azime.input.core.diag.Diag
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

/** Separate process: its session, plugins, and data directory never point at the live group. */
class OimeCompiler : Service() {
    private val executor=Executors.newSingleThreadExecutor()
    private val endpoint=Messenger(Handler(Looper.getMainLooper()) { m ->
        val target=m.replyTo
        val job=m.data.getString("job").orEmpty()
        executor.execute {
            val result=runCatching {
                require(job.matches(Regex("job-[a-f0-9-]{36}")))
                val user=File(cacheDir,"compiler/$job")
                val probe=File(user,".oime-js-test").isFile
                val shared=if(probe) File(user,"probe-shared").apply{mkdirs()} else File(filesDir,"rime/shared")
                if(probe){
                    android.system.Os.setenv("RIME_JS_TIMEOUT_MS","150",true)
                    android.system.Os.setenv("RIME_JS_MEMORY_MB","32",true)
                }
                val engine=RimeEngine.getInstance()
                check(RimeEngine.libLoaded && engine.engineVersion()=="1.19.2") {"engine"}
                try {
                    engine.initialize(user.absolutePath,shared.absolutePath)
                    check(engine.deploy()) {"workspace"}
                    val ids=engine.getAvailableSchemas()
                    check(ids.isNotEmpty() && File(user,"build/default.yaml").isFile){"default"}
                    check(engine.ensureSession(5000)) {"session"}
                    for(id in ids){
                        check(id.isNotBlank() && !id.contains('/') && File(user,"build/$id.schema.yaml").isFile){"schema"}
                        check(engine.getSchemaString(id,"schema/schema_id")==id && engine.switchSchema(id) && engine.getCurrentSchema()==id){"verify"}
                    }
                    if(probe) JsSmoke.verify(engine)
                } finally { engine.destroy() }
                true
            }
            val answer=Message.obtain(null,if(result.isSuccess)1 else 0)
            answer.data=Bundle().apply{putString("stage",result.exceptionOrNull()?.message?.take(80))}
            runCatching{target.send(answer)}
        }
        true
    })
    override fun onBind(intent:Intent):IBinder=endpoint.binder
    override fun onDestroy(){executor.shutdown();super.onDestroy()}
}

internal object Deployment {
    fun verifyJs(ctx:Context):String {
        val dir=File(ctx.cacheDir,"compiler/job-${java.util.UUID.randomUUID()}")
        val result=runCatching {
            JsSmoke.prepare(dir)
            compile(ctx.applicationContext,dir,35L)
            "通过 · RIME 1.19.2 · JS / Lua 已注册\njsabc → Oime-ABC-6\njsxyz → Oime-XYZ-75\n非触发码 abc 未误触发"
        }.getOrElse { "未通过 · ${it.message?.take(120)}" }
        dir.deleteRecursively()
        Diag.info("JsProbe",result.replace('\n',' '))
        return result
    }
    private fun compile(ctx:Context, dir:File, timeout:Long=300L){
        val latch=CountDownLatch(1)
        var success=false
        var stage="connection"
        val reply=Messenger(Handler(Looper.getMainLooper()){m->
            success=m.what==1;stage=m.data.getString("stage")?:"done";latch.countDown();true
        })
        val link=object:ServiceConnection{
            override fun onServiceConnected(name:ComponentName,binder:IBinder){
                val m=Message.obtain(null,1);m.replyTo=reply;m.data=Bundle().apply{putString("job",dir.name)}
                try{Messenger(binder).send(m)}catch(e:RemoteException){latch.countDown()}
            }
            override fun onServiceDisconnected(name:ComponentName){latch.countDown()}
        }
        check(ctx.bindService(Intent(ctx,OimeCompiler::class.java),link,Context.BIND_AUTO_CREATE)){"bind"}
        try{check(latch.await(timeout,TimeUnit.SECONDS)){"compiler timeout"};check(success){"compiler: $stage"}}
        finally{ctx.unbindService(link)}
    }
    private fun stamp(root:File,to:File?):ByteArray {
        val hash=MessageDigest.getInstance("SHA-256")
        val buffer=ByteArray(65536)
        fun walk(dir:File){
            val files=dir.listFiles()?:error("read directory")
            for(f in files.sortedBy{it.name}){
                val n=f.name
                if(n.startsWith('.') || n in setOf("build","logs","sync","trash","user.yaml","installation.yaml") || n.contains(".userdb") || n.endsWith(".bak") || n.endsWith(".tmp") || n.endsWith(".log") || n.endsWith('~'))continue
                require(f.canonicalFile.parentFile==dir.canonicalFile)
                if(f.isDirectory){walk(f);continue}
                if(!f.isFile)continue
                val rel=f.relativeTo(root).path
                val dest=to?.let{File(it,rel)}
                dest?.parentFile?.mkdirs()
                hash.update((rel+"\u0000"+f.length()+"\u0000").toByteArray())
                f.inputStream().use{input->dest?.outputStream().use{out->while(true){val nread=input.read(buffer);if(nread<0)break;hash.update(buffer,0,nread);out?.write(buffer,0,nread)}}}
            }
        }
        walk(root);return hash.digest()
    }
    private fun old(root:File)=File(root,".oime-previous-build")
    private fun marker(root:File)=File(root,".oime-build-handoff")
    fun recover(root:File){
        val prev=old(root);val live=File(root,"build")
        if(marker(root).exists() && marker(root).readText()=="pending" && prev.isDirectory){
            if(live.exists())check(live.renameTo(File(root,".oime-rejected-"+java.util.UUID.randomUUID())))
            check(prev.renameTo(live)){"recover"}
        }
        if(marker(root).exists())check(marker(root).delete())
    }
    fun prepare(ctx:Context,root:File):File {
        val id=java.util.UUID.randomUUID().toString()
        val job=File(ctx.cacheDir,"compiler/job-$id");check(job.mkdirs())
        val next=File(root,".oime-next-$id")
        try{
            Diag.info("Deploy","snapshot")
            val start=stamp(root,job)
            // Keep opaque assets only. Never reuse tables or prisms when their source is available.
            val live=File(root,"build")
            live.listFiles()?.filter{it.isFile && it.name.endsWith(".bin")}?.forEach{f->
                val dict=f.name.replace(Regex("\\.(table|reverse|prism)\\.bin$"),"")
                if(!File(job,"$dict.dict.yaml").exists() && !File(job,"$dict.schema.yaml").exists() && !File(ctx.filesDir,"rime/shared/$dict.dict.yaml").exists()) f.copyTo(File(job,"build/${f.name}"))
            }
            Diag.info("Deploy","compile isolated librime 1.19.2")
            compile(ctx,job)
            check(File(job,"build").copyRecursively(next,overwrite=false)){"stage build"}
            check(File(next,"default.yaml").length()>0 && stamp(root,null).contentEquals(start)){"source changed"}
            return next
        }catch(e:Throwable){next.deleteRecursively();throw e}finally{job.deleteRecursively()}
    }
    fun publish(root:File,next:File,load:()->Boolean):Boolean {
        val live=File(root,"build");val prev=old(root)
        if(prev.exists()){check(File(prev,".oime-owned-backup").isFile){"unknown backup"};check(prev.deleteRecursively()){"retire backup"}}
        val had=live.exists()
        if(had){
            marker(root).writeText("pending")
            check(live.renameTo(prev)){"backup build"}
        }
        try {
            check(next.renameTo(live)){"publish build"}
            if(load()){
                if(had){File(prev,".oime-owned-backup").writeText("previous");check(marker(root).delete())}
                return true
            }
            error("session verification")
        }catch(e:Throwable){
            if(!next.exists() && live.exists())check(live.renameTo(next)){"retire failed build"}
            if(had)check(prev.renameTo(live)){"restore build"}
            marker(root).delete()
            throw e
        }
    }
}
