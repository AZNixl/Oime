package com.azime.input.ui.settings

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.*
import com.azime.input.core.ai.AiLinks as Links
import com.azime.input.core.ai.AiManager
import com.azime.input.core.ai.Link
import kotlinx.coroutines.*

@Composable internal fun ConnectionSummary(open:()->Unit){
    val c=LocalContext.current
    Card(colors=grayCardColors(),shape=settingsCardShape()){
        Column(Modifier.fillMaxWidth().clickable(onClick=open).padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
            Text("AI 连接管理  ›",color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.titleMedium)
            Links.roles.forEach{(id,title)->val l=Links.resolve(c,id)
                if(id==Links.DEFAULT || id==Links.STUDIO || Links.assigned(c,id).isNotBlank())
                    Text("$title · "+(if(l?.ready()==true)"${l.name} / ${l.model}" else "未配置"),fontSize=14.sp)
            }
            Text("新增中转站、拉取模型、测试连接或为各功能单独选模型。未指定时跟随默认。",style=MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable internal fun AiConnections(padding:PaddingValues){
    val ctx=LocalContext.current
    val scope=rememberCoroutineScope()
    var rev by remember{mutableStateOf(0)}
    var role by remember{mutableStateOf(Links.DEFAULT)}
    val all=remember(rev){Links.all(ctx).sortedByDescending{it.key.isNotBlank()}}
    val current=remember(rev,role){Links.resolve(ctx,role)}
    var pick by remember(role,rev){mutableStateOf(current?.id.orEmpty())}
    var message by remember{mutableStateOf("")}
    var busy by remember{mutableStateOf(false)}
    val cs=MaterialTheme.colorScheme
    val scroll=rememberScrollState()
    Column(Modifier.fillMaxSize().padding(padding).verticalScroll(scroll).padding(14.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
        Text("选择用途",style=MaterialTheme.typography.titleMedium)
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
            Links.roles.forEach{(k,t)->OimeChip(role==k,{role=k;message=""},{Text(t)},enabled=!busy)}
        }
        Text("${Links.roles[role]}："+(if(current?.ready()==true)"${current.name} / ${current.model}" else "未配置")+if(role!=Links.DEFAULT && Links.assigned(ctx,role).isBlank())"（跟随默认）" else "")
        if(role!=Links.DEFAULT && Links.assigned(ctx,role).isNotBlank())TextButton(enabled=!busy,onClick={Links.follow(ctx,role);rev++;message="已恢复跟随默认"}){Text("恢复跟随默认")}
        var menu by remember{mutableStateOf(false)}
        val original=all.firstOrNull{it.id==pick}
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)){
            Box(Modifier.weight(1f)){
                OutlinedButton(enabled=!busy,onClick={menu=true},modifier=Modifier.fillMaxWidth()){Text((original?.name?:"新连接")+" ▾",maxLines=1)}
                DropdownMenu(menu,{menu=false}){all.forEach{l->DropdownMenuItem(text={Text(l.name+if(l.key.isNotBlank())" · 已配置" else "")},onClick={menu=false;pick=l.id;message=""})}}
            }
            TextButton(enabled=!busy,onClick={pick="ai_"+System.currentTimeMillis();message=""}){Text("＋ 新增 API")}
        }
        key(pick,role,rev){
            var label by remember{mutableStateOf(original?.name.orEmpty())}
            var url by remember{mutableStateOf(original?.url.orEmpty())}
            var token by remember{mutableStateOf(original?.key.orEmpty())}
            var model by remember{mutableStateOf(if(current?.id==pick)current.model else original?.model.orEmpty())}
            var models by remember{mutableStateOf(original?.models.orEmpty())}
            var search by remember{mutableStateOf("")}
            var dialog by remember{mutableStateOf("")}
            val root=runCatching{Links.root(url)}.getOrNull()
            val valid=root!=null && token.isNotBlank() && label.isNotBlank() && pick.isNotBlank()
            val link=Link(pick,label.trim(),url.trim(),token.trim(),model.trim(),models)
            Card(colors=grayCardColors(),shape=settingsCardShape()){
                Column(Modifier.fillMaxWidth().padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                    Text("OpenAI 兼容 · Chat Completions",style=MaterialTheme.typography.titleSmall)
                    Text("仅修改 AI 副本，不改联网语音。改地址会清空当前编辑框的 Key；切换前请保存。",style=MaterialTheme.typography.bodySmall)
                    OutlinedTextField(label,{label=it.take(60)},label={Text("连接名称")},enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth())
                    OutlinedTextField(url,{if(it!=url){url=it;token="";models=emptyList();message=""}},label={Text("Base URL")},placeholder={Text("https://example.com/v1")},enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth())
                    Text(if(root==null)"请使用 HTTPS，支持域名、/v1 或完整接口地址" else "GET $root/models\nPOST $root/chat/completions",style=MaterialTheme.typography.bodySmall)
                    OutlinedTextField(token,{token=it.trim();models=emptyList();message=""},label={Text("API Key · 不含 Bearer")},visualTransformation=PasswordVisualTransformation(),enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth())
                    OutlinedTextField(model,{model=it.take(256);message=""},label={Text("模型 ID · 可手填")},enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth())
                    Row(Modifier.horizontalScroll(rememberScrollState())){
                        TextButton(enabled=valid && !busy,onClick={dialog="拉取模型"}){Text("拉取模型")}
                        TextButton(enabled=valid && !busy && model.isNotBlank(),onClick={dialog="测试对话"}){Text("测试对话")}
                        if(Links.own(ctx,pick))TextButton(enabled=!busy,onClick={dialog="删除"}){Text("删除")}
                    }
                    if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
                    if(message.isNotBlank())Text(message,color=cs.primary)
                    Button(enabled=valid && !busy && model.isNotBlank(),modifier=Modifier.fillMaxWidth(),onClick={dialog="保存"}){Text("保存并用于${Links.roles[role]}")}
                }
            }
            if(models.isNotEmpty()){
                val matches=remember(models,search){models.filter{it.contains(search.trim(),true)}}
                OutlinedTextField(search,{search=it},label={Text("搜索模型 · ${matches.size}/${models.size}")},singleLine=true,modifier=Modifier.fillMaxWidth())
                Text("显示全部类型。请为对话和工坊选择支持 Chat Completions 的模型。",style=MaterialTheme.typography.bodySmall)
                LazyColumn(Modifier.fillMaxWidth().height(280.dp)){
                    items(matches,key={it}){id->Text(if(model==id)"✓ $id" else id,color=if(model==id)cs.primary else cs.onSurface,modifier=Modifier.fillMaxWidth().clickable(enabled=!busy){model=id;message="已选 $id，请保存"}.padding(vertical=12.dp))}
                }
            }
            if(dialog.isNotBlank()){
                val op=dialog
                AlertDialog(onDismissRequest={dialog=""},title={Text(op)},text={Text(when(op){
                    "删除"->"仅删除 AI 配置副本。旧语音连接仍保留。"
                    "保存"->"${Links.roles[role]} → $label / $model\n$root\n同一连接的地址和 Key 会被所有引用该渠道的 AI 功能共用。"
                    "测试对话"->"向 $root/chat/completions 发送固定测试消息 OK，使用 $model，可能产生少量费用。"
                    else->"向 $root/models 发送模型列表请求，不发送键盘或输入内容。"
                })},dismissButton={TextButton(onClick={dialog=""}){Text("取消")}},confirmButton={TextButton(onClick={dialog="";when(op){
                    "保存"->{Links.save(ctx,link,role);rev++;message="已保存 · ${Links.roles[role]}"}
                    "删除"->runCatching{Links.remove(ctx,pick)}.onSuccess{rev++;message="已删除"}.onFailure{message="连接正在使用，请先切换相关用途"}
                    else->{busy=true;message="请求中…";scope.launch{
                        try{
                            if(op=="拉取模型"){
                                val list=withContext(Dispatchers.IO){Links.models(link)};models=list;search=""
                                message=if(list.isEmpty())"接口返回空列表，可手填模型 ID" else "已获取 ${list.size} 个模型，向下滑动搜索，保存后缓存"
                            }else{
                                val r=withContext(Dispatchers.IO){AiManager.request(link,"Reply with OK only.","OK")};message=if(r.ok)"测试通过 · 已收到模型回复" else r.error
                            }
                        }catch(e:CancellationException){throw e}catch(e:Exception){message=(if(e is Links.ModelError)e.message.orEmpty() else Links.error(e))+if(op=="拉取模型")"；可手填 ID 测试对话" else ""}finally{busy=false}
                    }}
                }}){Text("确认")}})
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}
