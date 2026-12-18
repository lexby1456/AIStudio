// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor

import android.app.ActivityManager
import android.content.Intent
import android.os.Bundle
import android.os.Build
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.json.JSONArray
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.util.UUID
import java.security.MessageDigest

private val actions = mapOf("text.template" to "文本模板", "text.count" to "文本统计", "device.profile" to "设备检测", "editor.open" to "打开原生剪辑器", "video.batch" to "打开批量剪辑", "system.tools" to "打开系统工具")
private val protectedActions = setOf("device.profile","editor.open","video.batch","system.tools")
private val externalActions = setOf("editor.open","video.batch","system.tools")
private fun objects(a: JSONArray): List<JSONObject> = (0 until a.length()).map { a.getJSONObject(it) }
private fun manifest(raw: String): JSONObject {
    require(raw.toByteArray().size <= 262144) { "插件超过 256 KB" }
    val p = JSONObject(raw)
    require(p.getInt("schema") == 1) { "不支持的协议版本" }
    require(p.getString("id").matches(Regex("[a-zA-Z0-9._-]{1,80}"))) { "插件 ID 无效" }
    require(p.getString("name").length in 1..80)
    require(p.getString("version").length in 1..30)
    val fields = objects(p.getJSONArray("fields"))
    require(fields.size <= 20 && fields.map { it.getString("id") }.distinct().size == fields.size)
    fields.forEach { require(it.getString("id").matches(Regex("[a-zA-Z0-9_]{1,40}"))); require(it.getString("type") in setOf("text","multiline","number","select","switch")); if(it.getString("type")=="select") require(it.getJSONArray("options").length() in 1..30) }
    val steps = objects(p.getJSONArray("workflow"))
    require(steps.size in 1..30 && steps.map { it.getString("id") }.distinct().size == steps.size)
    steps.forEachIndexed { i,s -> require(s.getString("id").matches(Regex("[a-zA-Z0-9_]{1,40}"))); require(actions.containsKey(s.getString("action"))) { "未注册能力："+s.getString("action") }; require(s.getString("action") !in externalActions || i==steps.lastIndex) { "交互入口必须位于最后一步" } }
    return p
}
private fun built(id:String,name:String,action:String):JSONObject = JSONObject().put("schema",1).put("id",id).put("name",name).put("version","1.0").put("fields",JSONArray()).put("workflow",JSONArray().put(JSONObject().put("id","open").put("action",action)))
class WorkspaceActivity : ComponentActivity() {
    private val store by lazy { getSharedPreferences("studio_workspace_v1",0) }
    private val plugins = mutableStateListOf<JSONObject>()
    private val runs = mutableStateListOf<JSONObject>()
    private val spaces = mutableStateListOf<String>()
    private var space by mutableStateOf("我的工作台")
    private var themeMode by mutableStateOf("系统")
    private var running by mutableStateOf(false)
    private var message by mutableStateOf("")
    private var profile by mutableStateOf("")
    private var availableGb by mutableStateOf(0.0)
    private var storageGb by mutableStateOf(0.0)
    private var market by mutableStateOf<List<JSONObject>>(emptyList())
    private var loadingMarket by mutableStateOf(false)
    private var active by mutableStateOf<JSONObject?>(null)
    private fun persist() {
        store.edit().putString("plugins",JSONArray(plugins.toList()).toString()).putString("runs",JSONArray(runs.toList()).toString()).putString("spaces",JSONArray(spaces.toList()).toString()).putString("space",space).apply()
    }
    private fun restore() {
        runCatching { plugins.addAll(objects(JSONArray(store.getString("plugins","[]"))).map { manifest(it.toString()) }) }
        runCatching { runs.addAll(objects(JSONArray(store.getString("runs","[]"))).map { if(it.optString("status")=="运行中") it.put("status","已中断") else it }) }
        runCatching { val a=JSONArray(store.getString("spaces","[]")); for(i in 0 until a.length()) spaces.add(a.getString(i)) }
        if(spaces.isEmpty()) spaces.add("我的工作台")
        space=store.getString("space",spaces.first()) ?: spaces.first()
        if(!store.getBoolean("initialized",false)) {
            plugins.add(built("studio.editor","专业剪辑","editor.open"))
            plugins.add(built("studio.batch","批量视频分镜","video.batch"))
            plugins.add(built("studio.tools","素材与 API 工具","system.tools"))
            plugins.add(built("studio.device","设备性能报告","device.profile"))
            store.edit().putBoolean("initialized",true).apply()
        }
        persist()
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        restore()
        themeMode=store.getString("theme","系统") ?: "系统"
        setContent { val dark=themeMode=="深色" || (themeMode=="系统" && androidx.compose.foundation.isSystemInDarkTheme()); MaterialTheme(colorScheme=if(dark) darkColorScheme(primary=Color(0xffb6c2ff),background=Color(0xff121318),surface=Color(0xff1c1e26)) else lightColorScheme(primary=Color(0xff4055a0),background=Color(0xfff6f7fc),surface=Color.White)) { Workspace() } }
    }
    private fun install(p:JSONObject) {
        protectedActions.forEach { grant(p,it,false) }
        val i=plugins.indexOfFirst { it.getString("id")==p.getString("id") }
        if(i>=0) plugins[i]=p else plugins.add(p)
        persist(); message="已安装："+p.getString("name")
    }
    private fun readLimited(url:String):String {
        val u=URL(url)
        require(u.protocol=="https" && u.host=="raw.githubusercontent.com" && u.userInfo==null && u.path.startsWith("/lexby1456/AIStudio/")) { "不可信市场地址" }
        val c=u.openConnection() as HttpsURLConnection
        c.instanceFollowRedirects=false; c.connectTimeout=15000; c.readTimeout=20000
        try {
            require(c.responseCode==200) { "HTTP "+c.responseCode }
            return c.inputStream.bufferedReader().use { r -> val b=CharArray(4096); val out=StringBuilder(); while(true){ val n=r.read(b); if(n<0)break; require(out.length+n<=262144);out.append(b,0,n) };out.toString() }
        } finally { c.disconnect() }
    }
    private fun fetchMarket() {
        if(loadingMarket)return
        loadingMarket=true
        lifecycleScope.launch {
            try { market=withContext(Dispatchers.IO) { objects(JSONArray(readLimited("https://raw.githubusercontent.com/lexby1456/AIStudio/main/market/index.json"))) }; message="市场已刷新" }
            catch(e:Exception){message="市场读取失败："+e.message}
            finally{loadingMarket=false}
        }
    }
    private fun getMarket(p:JSONObject) {
        lifecycleScope.launch {
            try {
                val app=withContext(Dispatchers.IO) {
                    val raw=readLimited(p.getString("url"))
                    val sha=MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
                    require(sha==p.getString("sha256")) { "完整性校验失败" }
                    manifest(raw)
                }
                require(app.getString("id")==p.getString("id"))
                pending=app
            } catch(e:Exception){message="安装失败："+e.message}
        }
    }
    private var permissionRevision by mutableIntStateOf(0)
    private fun allowed(p:JSONObject,a:String):Boolean = a !in protectedActions || store.getBoolean("grant:"+p.getString("id")+":"+a,false)
    private fun grant(p:JSONObject,a:String,v:Boolean){store.edit().putBoolean("grant:"+p.getString("id")+":"+a,v).apply();permissionRevision++}
    private var pending by mutableStateOf<JSONObject?>(null)
    private fun device():String {
        val am=getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val info=ActivityManager.MemoryInfo();am.getMemoryInfo(info)
        val gb=1073741824.0
        val start=System.nanoTime();var sum=0.0
        for(i in 1..2000000)sum+=kotlin.math.sqrt(i.toDouble())
        val ms=(System.nanoTime()-start)/1000000
        val codecs=android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos.count { Build.VERSION.SDK_INT>=29 && it.isHardwareAccelerated }
        return "${Build.MODEL} · ${Build.HARDWARE}\nCPU ${Runtime.getRuntime().availableProcessors()} 线程 · 单线程数学测试 ${ms}ms (${sum.toLong()})\n物理内存 ${"%.1f".format(info.totalMem/gb)} GB · 可用 ${"%.1f".format(info.availMem/gb)} GB\n应用堆 ${am.memoryClass} MB · 存储剩余 ${"%.1f".format(filesDir.usableSpace/gb)} GB\nVulkan: ${packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION)} · 硬件编解码器 $codecs\nGPU/NPU 模型推理尚未实测"
    }
    private fun detect() {
        lifecycleScope.launch {
            profile=withContext(Dispatchers.Default){device()}
            val am=getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val mi=ActivityManager.MemoryInfo();am.getMemoryInfo(mi)
            availableGb=mi.availMem/1073741824.0; storageGb=filesDir.usableSpace/1073741824.0
        }
    }
    private fun resolve(value:String, input:Map<String,String>, result:Map<String,String>):String {
        val pattern=Regex("\\$\\{(input|steps)\\.([a-zA-Z0-9_]+)\\}")
        return pattern.replace(value){ m -> (if(m.groupValues[1]=="input") input[m.groupValues[2]] else result[m.groupValues[2]]) ?: error("未定义变量："+m.value) }.also { require(it.length<=262144) }
    }
    private fun execute(p:JSONObject,input:Map<String,String>) {
        if(running)return
        running=true
        val steps=objects(p.getJSONArray("workflow"))
        val id=UUID.randomUUID().toString()
        val initial=JSONObject().put("id",id).put("name",p.getString("name")).put("space",space).put("time",System.currentTimeMillis()).put("status","运行中").put("done",0).put("total",steps.size).put("detail","准备").put("output","")
        runs.add(0,initial);persist()
        fun update(status:String,done:Int,detail:String,output:String="") {
            val i=runs.indexOfFirst { it.getString("id")==id }
            if(i<0)return
            runs[i]=JSONObject(runs[i].toString()).put("status",status).put("done",done).put("detail",detail).put("output",output);persist()
        }
        lifecycleScope.launch {
            val result=linkedMapOf<String,String>();var done=0;var handedOff=false
            try {
                for(s in steps) {
                    val action=s.getString("action")
                    require(allowed(p,action)) { "权限未授权："+actions[action] }
                    update("运行中",done,actions[action] ?: action)
                    val text=resolve(s.optString("text"),input,result)
                    val output=when(action) {
                        "text.template" -> text
                        "text.count" -> "字符数：${text.codePointCount(0,text.length)}；行数：${text.lines().size}"
                        "device.profile" -> withContext(Dispatchers.Default){device()}
                        "editor.open","video.batch","system.tools" -> {
                            val cls=when(action){"editor.open"->"app.concat.editor.MainActivity";"video.batch"->"app.concat.editor.BatchActivity";else->"com.aistudio.local.StudioActivity"}
                            startActivity(Intent().setClassName(packageName,cls));handedOff=true;"已打开独立工具；其内部执行状态尚未接入此任务"
                        }
                        else -> error("未知能力")
                    }
                    result[s.getString("id")]=output;done++
                    update("运行中",done,actions[action] ?: action,output)
                }
                update(if(handedOff)"已移交" else "已完成",done,"执行结束",result.values.lastOrNull().orEmpty())
            }catch(e:CancellationException){update("已中断",done,"任务中断");throw e}
            catch(e:Exception){update("失败",done,e.message.orEmpty())}
            finally{running=false}
        }
    }
    @Composable private fun Workspace() {
        var tab by remember { mutableIntStateOf(0) }
        var search by remember { mutableStateOf("") }
        var newSpace by remember { mutableStateOf("") }
        var spaceDialog by remember { mutableStateOf(false) }
        val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if(uri!=null) lifecycleScope.launch {
                try { pending=withContext(Dispatchers.IO) {
                    val stream=contentResolver.openInputStream(uri) ?: error("无法读取")
                    val raw=stream.use { val out=java.io.ByteArrayOutputStream();val b=ByteArray(4096);while(true){val n=it.read(b);if(n<0)break;require(out.size()+n<=262144);out.write(b,0,n)};out.toString("UTF-8") };manifest(raw)
                } }catch(e:Exception){message="导入失败："+e.message}
            }
        }
        Scaffold(bottomBar={ NavigationBar { listOf("工作台","市场","任务","模型","设置").forEachIndexed { i,n -> NavigationBarItem(selected=tab==i,onClick={tab=i;active=null},icon={Icon(androidx.compose.ui.res.painterResource(listOf(R.drawable.studio_home,R.drawable.studio_store,R.drawable.studio_activity,R.drawable.studio_cpu,R.drawable.studio_settings)[i]),contentDescription=n)},label={Text(n)}) } } }) { padding ->
            LazyColumn(modifier=Modifier.fillMaxSize().padding(padding).padding(horizontal=18.dp),verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(vertical=20.dp)) {
                item { Text(if(active!=null)active!!.getString("name") else listOf("Studio.","Studio Hub","任务中心","Model Hub","我的空间")[tab],style=MaterialTheme.typography.headlineLarge);Text("AI Studio · 0.4.2",color=MaterialTheme.colorScheme.onSurfaceVariant) }
                if(message.isNotEmpty()) item { Text(message,color=MaterialTheme.colorScheme.primary);TextButton(onClick={message=""}){Text("关闭提示")} }
                val current=active
                if(current!=null) item { AppForm(current) }
                else when(tab) {
                    0 -> {
                        item { ElevatedCard { Column(Modifier.padding(16.dp)){ Text(space,style=MaterialTheme.typography.titleLarge);Row { TextButton(onClick={spaceDialog=true}){Text("新建空间")};TextButton(onClick={space=spaces[(spaces.indexOf(space)+1).coerceAtLeast(0)%spaces.size];persist()}){Text("切换空间")} };Text("从一个 JSON 开始，组合你的创意工具。");HorizontalDivider(Modifier.padding(vertical=12.dp));Text("${plugins.size} 个应用  ·  ${runs.count{it.optString("status")=="运行中"}} 个运行任务");OutlinedButton(onClick={tab=3}){Text("设备算力中心 →")} } } }
                        item { OutlinedTextField(search,{search=it},label={Text("搜索已安装应用")},modifier=Modifier.fillMaxWidth());Button(onClick={picker.launch(arrayOf("*/*"))}){Text("导入 JSON 插件")} }
                        items(plugins.filter{it.getString("name").contains(search,true)}){ p -> ElevatedCard(onClick={active=p}){Row(Modifier.fillMaxWidth().padding(16.dp),horizontalArrangement=Arrangement.SpaceBetween){Column(Modifier.weight(1f)){Text(p.getString("name"),style=MaterialTheme.typography.titleMedium);Text("JSON · "+p.getString("version"),style=MaterialTheme.typography.bodySmall)};Text("打开 ›")} } }
                        item { Text("最近任务",style=MaterialTheme.typography.titleLarge) }
                        items(runs.filter{it.optString("space")==space}.take(3)){TaskCard(it)}
                    }
                    1 -> {
                        item { Text("来自 GitHub 的公开插件索引；安装前检查能力与 SHA-256。");Button(onClick={fetchMarket()},enabled=!loadingMarket){Text(if(loadingMarket)"正在刷新…" else "刷新插件市场")};OutlinedButton(onClick={picker.launch(arrayOf("*/*"))}){Text("离线导入")} }
                        items(market){ p -> ElevatedCard{Column(Modifier.fillMaxWidth().padding(16.dp)){Text(p.getString("name"),style=MaterialTheme.typography.titleMedium);Text(p.optString("description"));Button(onClick={getMarket(p)}){Text("获取插件")} } } }
                    }
                    2 -> { item{Text("共 ${runs.size} 条 · 运行中 ${runs.count{it.optString("status")=="运行中"}}");Text("执行历史保存在设备，独立工具移交不代表处理完成。")} ;items(runs){TaskCard(it)} }
                    3 -> {
                        item { OutlinedButton(onClick={startActivity(Intent(this@WorkspaceActivity,HardwareActivity::class.java))}){Text("深度硬件扫描 / JSON 导出")};Button(onClick={detect()}){Text("实测设备性能")};Text(profile.ifEmpty{"检测可用内存、CPU、存储与硬件支持后推荐候选档位。"}) }
                        if(profile.isNotEmpty()) item {
                            ElevatedCard { Column(Modifier.fillMaxWidth().padding(16.dp)){ Text("候选模型（非兼容认证）",style=MaterialTheme.typography.titleLarge);Text("可用内存 %.1f GB · 存储 %.1f GB".format(availableGb,storageGb));listOf(Triple("1B–2B Q4",2.0,2.0),Triple("3B–4B Q4",4.0,4.0),Triple("7B–8B Q4",7.0,7.0)).forEach{(n,m,s)->Text(n+" · "+if(availableGb>=m+1 && storageGb>=s+1)"可列入测试" else "资源不足，暂不推荐")};Text("LLM 推理后端尚未集成，不能直接运行 GGUF。") } }
                        }
                        item { OutlinedButton(onClick={startActivity(Intent(Intent.ACTION_VIEW,android.net.Uri.parse("https://huggingface.co/models")))}){Text("浏览 Hugging Face 模型")};OutlinedButton(onClick={startActivity(Intent().setClassName(packageName,"com.aistudio.local.StudioActivity"))}){Text("模型登记 / API 配置")} }
                    }
                    4 -> {
                        item { Text("外观主题",style=MaterialTheme.typography.titleLarge);Row { listOf("系统","浅色","深色").forEach{mode->FilterChip(selected=themeMode==mode,onClick={themeMode=mode;store.edit().putString("theme",mode).apply()},label={Text(mode)},modifier=Modifier.padding(end=6.dp))} };Text("工作空间：$space");Text("已注册能力："+actions.keys.joinToString());Text("插件不会获得任意代码执行、文件或网络权限。");OutlinedButton(onClick={startActivity(Intent().setClassName(packageName,"com.aistudio.local.StudioActivity"))}){Text("系统工具 / API 设置")} }
                        items(plugins){p -> Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){Text(p.getString("name"),Modifier.weight(1f));TextButton(onClick={protectedActions.forEach{grant(p,it,false)};plugins.remove(p);persist()}){Text("卸载")} } }
                    }
                }
            }
        }
        if(spaceDialog) AlertDialog(onDismissRequest={spaceDialog=false},title={Text("新建空间")},text={OutlinedTextField(newSpace,{newSpace=it},label={Text("名称")})},confirmButton={TextButton(onClick={val n=newSpace.trim().take(40);if(n.isNotEmpty()){if(n !in spaces)spaces.add(n);space=n;persist();spaceDialog=false;newSpace=""}}){Text("创建")}},dismissButton={TextButton(onClick={spaceDialog=false}){Text("取消")}})
        pending?.let { p -> AlertDialog(onDismissRequest={pending=null},title={Text("安装 "+p.getString("name"))},text={Text("版本："+p.getString("version")+"\n将调用：\n"+objects(p.getJSONArray("workflow")).joinToString("\n"){actions[it.getString("action")].orEmpty()}+"\n同 ID 插件将被替换。")},confirmButton={TextButton(onClick={install(p);pending=null}){Text("确认安装")}},dismissButton={TextButton(onClick={pending=null}){Text("取消")}}) }
    }
    @Composable private fun AppForm(p:JSONObject) {
        val fields=objects(p.getJSONArray("fields"))
        val values=remember(p){mutableStateMapOf<String,String>().apply{fields.forEach{put(it.getString("id"),it.optString("default"))}}}
        Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
            TextButton(onClick={active=null}){Text("‹ 返回应用列表")}
            fields.forEach { f ->
                val id=f.getString("id");val label=f.optString("label",id)
                when(f.getString("type")){
                    "switch" -> Row { Text(label,Modifier.weight(1f));Switch(checked=values[id]=="true",onCheckedChange={values[id]=it.toString()}) }
                    "select" -> {Text(label);val a=f.getJSONArray("options");for(i in 0 until a.length()){val option=a.getString(i);Row{RadioButton(selected=values[id]==option,onClick={values[id]=option});Text(option,Modifier.padding(top=12.dp))}}}
                    else -> OutlinedTextField(values[id].orEmpty(),{values[id]=it.take(65536)},label={Text(label)},singleLine=f.getString("type")!="multiline",modifier=Modifier.fillMaxWidth())
                }
            }
            Text("插件权限",style=MaterialTheme.typography.titleMedium)
            val revision=permissionRevision
            objects(p.getJSONArray("workflow")).map{it.getString("action")}.distinct().filter{it in protectedActions}.forEach{a ->
                Row { Text(actions[a].orEmpty(),Modifier.weight(1f));Switch(checked=revision>=0 && allowed(p,a),onCheckedChange={grant(p,a,it)}) }
            }
            Text("执行步骤",style=MaterialTheme.typography.titleMedium)
            objects(p.getJSONArray("workflow")).forEachIndexed { i,s -> Text("${i+1}. "+actions[s.getString("action")]) }
            Button(onClick={execute(p,values.toMap())},enabled=!running){Text("运行")}
            runs.firstOrNull{it.optString("name")==p.getString("name")&&it.optString("space")==space}?.let{TaskCard(it)}
        }
    }
    @Composable private fun TaskCard(r:JSONObject) {
        ElevatedCard { Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text(r.optString("name"),style=MaterialTheme.typography.titleMedium)
            Text(r.optString("status")+" · "+r.optString("space"))
            LinearProgressIndicator(progress=r.optInt("done").toFloat()/r.optInt("total",1).coerceAtLeast(1),modifier=Modifier.fillMaxWidth())
            Text("${r.optInt("done")}/${r.optInt("total")} 步 · "+r.optString("detail"))
            Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(r.optLong("time"))),style=MaterialTheme.typography.bodySmall)
            if(r.optString("output").isNotEmpty()) { var expanded by remember(r.optString("id")){mutableStateOf(false)};TextButton(onClick={expanded=!expanded}){Text(if(expanded)"收起结果" else "查看结果")};if(expanded)Text(r.optString("output")) }
        } }
    }
}
