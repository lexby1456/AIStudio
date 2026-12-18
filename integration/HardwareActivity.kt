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
    private external fun npuProbe():String
    private fun gpuProbe():String {
        val egl=android.opengl.EGL14::class.java
        val d=android.opengl.EGL14.eglGetDisplay(android.opengl.EGL14.EGL_DEFAULT_DISPLAY)
        val E=android.opengl.EGL14.EGL_NONE
        check(android.opengl.EGL14.eglInitialize(d,IntArray(1),0,IntArray(1),0))
        var ctx=android.opengl.EGL14.EGL_NO_CONTEXT
        var surf=android.opengl.EGL14.EGL_NO_SURFACE
        try{
            val configs=arrayOfNulls<android.opengl.EGLConfig>(1)
            val n=IntArray(1)
            check(android.opengl.EGL14.eglChooseConfig(d,intArrayOf(0x3040,0x40,0x3033,1,0x3024,8,0x3023,8,0x3022,8,E),0,configs,0,1,n,0)&&n[0]>0)
            ctx=android.opengl.EGL14.eglCreateContext(d,configs[0],android.opengl.EGL14.EGL_NO_CONTEXT,intArrayOf(0x3098,3,E),0)
            surf=android.opengl.EGL14.eglCreatePbufferSurface(d,configs[0],intArrayOf(0x3057,1,0x3056,1,E),0)
            check(android.opengl.EGL14.eglMakeCurrent(d,surf,surf,ctx))
            val shader=android.opengl.GLES31.glCreateShader(0x91B9)
            android.opengl.GLES31.glShaderSource(shader,"#version 310 es\nlayout(local_size_x=4) in; layout(std430,binding=0) buffer B { float v[]; }; void main(){ uint i=gl_GlobalInvocationID.x; v[i]=float(i)*2.0+6.0; }")
            android.opengl.GLES31.glCompileShader(shader)
            val ok=IntArray(1);android.opengl.GLES31.glGetShaderiv(shader,0x8B81,ok,0);check(ok[0]!=0){android.opengl.GLES31.glGetShaderInfoLog(shader)}
            val p=android.opengl.GLES31.glCreateProgram();android.opengl.GLES31.glAttachShader(p,shader);android.opengl.GLES31.glLinkProgram(p);android.opengl.GLES31.glGetProgramiv(p,0x8B82,ok,0);check(ok[0]!=0){android.opengl.GLES31.glGetProgramInfoLog(p)}
            val b=IntArray(1);android.opengl.GLES31.glGenBuffers(1,b,0);android.opengl.GLES31.glBindBuffer(0x90D2,b[0]);android.opengl.GLES31.glBufferData(0x90D2,16,null,0x88E8);android.opengl.GLES31.glBindBufferBase(0x90D2,0,b[0]);android.opengl.GLES31.glUseProgram(p)
            val start=System.nanoTime();android.opengl.GLES31.glDispatchCompute(1,1,1);android.opengl.GLES31.glMemoryBarrier(0x2000 or 0x0200);android.opengl.GLES31.glFinish()
            val ms=(System.nanoTime()-start)/1e6
            check(android.opengl.GLES31.glGetError()==0)
            val mapped=android.opengl.GLES31.glMapBufferRange(0x90D2,0,16,1) as? java.nio.ByteBuffer ?: error("GPU readback failed")
            val v=mapped.order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();val values=List(4){v.get(it)}
            android.opengl.GLES31.glUnmapBuffer(0x90D2)
            check(values==listOf(6f,8f,10f,12f)){"GPU output mismatch: $values"}
            return "PASS "+android.opengl.GLES31.glGetString(0x1F01)+" output="+values+" ms="+ms
        }finally{
            android.opengl.EGL14.eglMakeCurrent(d,android.opengl.EGL14.EGL_NO_SURFACE,android.opengl.EGL14.EGL_NO_SURFACE,android.opengl.EGL14.EGL_NO_CONTEXT)
            if(surf!=android.opengl.EGL14.EGL_NO_SURFACE)android.opengl.EGL14.eglDestroySurface(d,surf)
            if(ctx!=android.opengl.EGL14.EGL_NO_CONTEXT)android.opengl.EGL14.eglDestroyContext(d,ctx)
            android.opengl.EGL14.eglTerminate(d)
        }
    }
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
        out.put("gpu_compute",runCatching{gpuProbe()}.getOrElse{"FAIL: "+it.message})
        out.put("npu_compute",if(Build.VERSION.SDK_INT>=29)runCatching{System.loadLibrary("studio_compute");npuProbe()}.getOrElse{"FAIL: "+it.message} else "Requires Android 10")
        out.put("npu_status","see_explicit_accelerator_ADD_result")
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
                Text("真实 GPU Compute Shader 与 NNAPI 加速器 ADD 运算，校验输出；不使用 CPU 回退。")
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
