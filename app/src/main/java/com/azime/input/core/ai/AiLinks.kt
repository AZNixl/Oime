package com.azime.input.core.ai

import android.content.Context
import com.azime.input.core.speech.WebAsrProviders as Voice
import org.json.*
import java.net.*

internal class Link(val id:String,val name:String,val url:String,val key:String,val model:String,val models:List<String> = emptyList()) {
    fun ready() = key.isNotBlank() && model.isNotBlank() && runCatching { AiLinks.root(url) }.isSuccess
}
internal object AiLinks {
    const val DEFAULT="default"
    const val STUDIO="studio"
    val roles=linkedMapOf(DEFAULT to "默认对话连接",STUDIO to "AI 工坊",AiManager.F_TRANSLATE to "翻译",AiManager.F_REWRITE to "润色",AiManager.F_CONTINUE to "续写",AiManager.F_CHAT to "对话",AiManager.F_COMMAND to "语音口头指令")
    private fun prefs(c:Context)=c.getSharedPreferences("oime_ai_connections",Context.MODE_PRIVATE)
    fun root(raw:String):String {
        val u=URI(raw.trim());require(u.scheme.equals("https",true) && u.host!=null && u.userInfo==null && u.query==null && u.fragment==null){"请使用 HTTPS Base URL，不含查询参数"}
        var path=u.rawPath.orEmpty().trimEnd('/')
        val full=path.endsWith("/chat/completions") || path.endsWith("/models")
        path=path.removeSuffix("/chat/completions").removeSuffix("/models").trimEnd('/')
        if(!full && !Regex(".*/v[0-9]+(?:beta)?$").matches(path)) path+="/v1"
        return "https://${u.rawAuthority}$path"
    }
    fun legacy(c:Context):List<Link> = AiManager.providers(c).map { p->
        val cfg=Voice.cfgOf(c,p)
        Link(p.id,p.name,cfg.url,cfg.key,if(p.id==AiManager.provider(c)?.id) AiManager.model(c) else AiManager.DEFAULT_CHAT_MODEL[p.id].orEmpty())
    }
    private fun saved(c:Context):List<Link> {
        val sp=prefs(c)
        return sp.getStringSet("ids",emptySet()).orEmpty().sorted().map {id->
            fun read(field:String)=sp.getString("$id:$field","").orEmpty()
            Link(id,read("name"),read("url"),read("key"),read("model"),read("list").lines().filter{it.isNotBlank()})
        }
    }
    fun all(c:Context):List<Link>{val stored=saved(c);return stored+legacy(c).filter{old->stored.none{it.id==old.id}}}
    fun own(c:Context,id:String)=prefs(c).contains("$id:name")
    fun assigned(c:Context,role:String)=prefs(c).getString("role:$role","").orEmpty()
    fun resolve(c:Context,role:String=DEFAULT):Link? {
        val specific=assigned(c,role)
        val id=specific.ifBlank{assigned(c,DEFAULT)}.ifBlank{AiManager.provider(c)?.id.orEmpty()}
        val sp=prefs(c)
        fun read(k:String)=sp.getString("$id:$k","").orEmpty()
        val custom=if(specific.isNotEmpty() && role!=DEFAULT)sp.getString("model:$role","").orEmpty() else ""
        if(own(c,id))return Link(id,read("name"),read("url"),read("key"),custom.ifBlank{read("model")})
        val p=AiManager.providers(c).firstOrNull{it.id==id}?:return null
        val cfg=Voice.cfgOf(c,p)
        return Link(id,p.name,cfg.url,cfg.key,custom.ifBlank{if(p.id==AiManager.provider(c)?.id)AiManager.model(c) else AiManager.DEFAULT_CHAT_MODEL[id].orEmpty()})
    }
    fun save(c:Context,l:Link,role:String?){
        val sp=prefs(c);val id=l.id
        val old=all(c).firstOrNull{it.id==id}
        val keep=role!=null && role!=DEFAULT && old!=null && old.key.isNotBlank() && old.model.isNotBlank()
        val e=sp.edit().putStringSet("ids",sp.getStringSet("ids",emptySet()).orEmpty()+id)
            .putString("$id:name",l.name).putString("$id:url",l.url).putString("$id:key",l.key)
            .putString("$id:model",if(keep)old!!.model else l.model).putString("$id:list",(listOf(l.model)+l.models).filter{it.isNotBlank()}.distinct().joinToString("\n"))
        if(role!=null){e.putString("role:$role",id);if(role!=DEFAULT)e.putString("model:$role",l.model)}
        e.apply()
    }
    fun follow(c:Context,role:String){if(role!=DEFAULT)prefs(c).edit().remove("role:$role").remove("model:$role").apply()}
    fun remove(c:Context,id:String){
        val sp=prefs(c);require(roles.keys.none{assigned(c,it)==id} && resolve(c)?.id!=id)
        val e=sp.edit().putStringSet("ids",sp.getStringSet("ids",emptySet()).orEmpty()-id)
        listOf("name","url","key","model","list").forEach{e.remove("$id:$it")};e.apply()
    }
    fun http(code:Int)="HTTP $code · "+when(code){401->"Key 无效或未授权";403->"无权限，请核对分组和模型";404->"路径或模型不存在，请核对 Base URL";429->"限流或额度不足";in 300..399->"地址重定向，请填写最终地址";in 500..599->"上游服务异常";else->"请检查接口协议及请求参数"}
    fun error(e:Throwable)=when(e){is SocketTimeoutException->"连接或读取超时";is UnknownHostException->"域名解析失败";is javax.net.ssl.SSLException->"TLS 连接失败";is JSONException->"返回格式不是兼容 JSON";is IllegalArgumentException,is URISyntaxException->"请检查 HTTPS Base URL";else->"网络请求失败：${e.javaClass.simpleName}"}
    fun models(l:Link):List<String> {
        val conn=URL(root(l.url)+"/models").openConnection() as HttpURLConnection
        try{
            conn.instanceFollowRedirects=false;conn.connectTimeout=12000;conn.readTimeout=25000
            conn.setRequestProperty("Authorization","Bearer ${l.key.trim()}");conn.setRequestProperty("Accept","application/json")
            val code=conn.responseCode;if(code !in 200..299)throw ModelError(http(code))
            val body=conn.inputStream.bufferedReader().use{it.readText()};val j=JSONTokener(body).nextValue()
            val a=when(j){is JSONArray->j;is JSONObject->j.optJSONArray("data")?:j.optJSONArray("models")?:j.optJSONObject("data")?.optJSONArray("models");else->null}?:throw ModelError("未发现 data 或 models 列表，可手填模型 ID")
            return (0 until a.length()).mapNotNull{i->when(val x=a.opt(i)){is String->x;is JSONObject->listOf("id","model","name").mapNotNull{ x.opt(it) as? String }.firstOrNull{it.isNotBlank()};else->null}}
                .map{it.trim()}.filter{it.length in 1..256 && it.none{ch->ch.isISOControl()}}.distinct().sorted()
        }finally{conn.disconnect()}
    }
    class ModelError(msg:String):Exception(msg)
}
