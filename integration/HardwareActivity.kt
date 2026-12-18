// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor
import android.app.ActivityManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import java.io.File

class HardwareActivity: ComponentActivity() {
    private var report by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var status by mutableStateOf("")
    private fun scan():String {
        val am=getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val mem=ActivityManager.MemoryInfo();am.getMemoryInfo(mem)
        val out=JSONObject().put("schema",1).put("model",Build.MODEL).put("manufacturer",Build.MANUFACTURER).put("hardware",Build.HARDWARE).put("android",Build.VERSION.RELEASE).put("sdk",Build.VERSION.SDK_INT).put("abis",JSONArray(Build.SUPPORTED_ABIS.toList())).put("ram_bytes",mem.totalMem).put("available_bytes",mem.availMem).put("storage_free_bytes",filesDir.usableSpace).put("cpu_threads",Runtime.getRuntime().availableProcessors())
        if(Build.VERSION.SDK_INT>=31)out.put("soc",Build.SOC_MODEL)
        val dirs=JSONArray()
        val keys=listOf("neuron","neuropilot","apu","mdla","nnapi","vulkan","mali","aiengine","neural")
        for(path in listOf("/vendor/lib64","/vendor/lib64/hw","/vendor/etc","/system/lib64","/system_ext/lib64","/odm/lib64")){
            val files=runCatching{File(path).list()}.getOrNull()
            dirs.put(JSONObject().put("path",path).put("listable",files!=null).put("matches",JSONArray(files.orEmpty().filter{n->keys.any{n.contains(it,true)}}.sorted().take(200))))
        }
        out.put("library_inventory",dirs)
        val features=packageManager.systemAvailableFeatures.mapNotNull{it.name}.filter{it.contains("vulkan",true)||it.contains("neural",true)}
        out.put("features",JSONArray(features))
        val codecs=android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos.map{c->JSONObject().put("name",c.name).put("encoder",c.isEncoder).put("types",JSONArray(c.supportedTypes.toList())).put("hardware",if(Build.VERSION.SDK_INT>=29)c.isHardwareAccelerated else JSONObject.NULL)}
        out.put("codecs",JSONArray(codecs))
        val publicLists=JSONArray()
        for(path in listOf("/vendor/etc/public.libraries.txt","/system/etc/public.libraries.txt","/system_ext/etc/public.libraries.txt")){
            val lines=runCatching{File(path).readLines().filter{n->keys.any{n.contains(it,true)}}}.getOrNull()
            publicLists.put(JSONObject().put("path",path).put("readable",lines!=null).put("matches",JSONArray(lines.orEmpty())))
        }
        out.put("public_library_lists",publicLists)
        val probes=JSONArray()
        for(lib in listOf("neuronusdk_adapter.mtk","neuronusdk_adapter.9.mtk","vulkan")){
            val result=runCatching{System.loadLibrary(lib)}
            probes.put(JSONObject().put("library",lib).put("loaded",result.isSuccess).put("error",result.exceptionOrNull()?.message.orEmpty()))
        }
        out.put("load_probes",probes)
        val codecTests=JSONArray()
        for(name in listOf("c2.mtk.avc.encoder","c2.mtk.hevc.encoder","c2.mtk.avc.decoder","c2.mtk.hevc.decoder")){
            val result=runCatching{val c=android.media.MediaCodec.createByCodecName(name);try{c.name}finally{c.release()}}
            codecTests.put(JSONObject().put("name",name).put("created",result.isSuccess).put("error",result.exceptionOrNull()?.message.orEmpty()))
        }
        out.put("codec_creation_probes",codecTests)
        out.put("npu_status","load_probe_only_not_inference_verified")
        out.put("shizuku_status","not_integrated")
        out.put("scope","App-visible files only; no root, identifiers or automatic upload")
        return out.toString(2)
    }
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        setContent{MaterialTheme{
            val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){uri->
                if(uri!=null) lifecycleScope.launch{
                    status=try{withContext(Dispatchers.IO){val stream=contentResolver.openOutputStream(uri)?:error("无法写入");stream.use{it.write(report.toByteArray(Charsets.UTF_8))}};"已导出"}catch(e:Exception){"导出失败："+e.message}
                }
            }
            Surface{Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                TextButton(onClick={finish()}){Text("返回")}
                Text("Hardware Hub",style=MaterialTheme.typography.headlineLarge)
                Text("扫描应用可见的系统库与硬件能力。文件存在不代表 NPU 可调用。")
                Button(enabled=!busy,onClick={busy=true;lifecycleScope.launch{try{report=withContext(Dispatchers.IO){scan()};status="扫描完成"}catch(e:Exception){status="扫描失败："+e.message}finally{busy=false}}}){Text("开始深度扫描")}
                if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(status)
                OutlinedButton(enabled=report.isNotEmpty()&&!busy,onClick={export.launch("device_profile.json")}){Text("导出设备 JSON")}
                Text("Shizuku：此版本尚未接入 Shell 服务。")
                if(report.isNotEmpty())Text(report,style=MaterialTheme.typography.bodySmall)
            }}
        }}
    }
}
