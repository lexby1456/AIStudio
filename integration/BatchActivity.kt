// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.media.MediaMetadataRetriever
import android.graphics.Bitmap
import android.graphics.Color
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.concat.editor.api.Commands
import app.concat.editor.api.ClipKind
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.round

class BatchActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var split: CheckBox
    private var running = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32,64,32,32) }
        val title = TextView(this).apply { text = "AI Studio · 批量剪辑"; textSize = 24f }
        root.addView(title)
        status = TextView(this).apply { text = "选择多个视频，按选择顺序建立可编辑时间轴。" }
        root.addView(status)
        split = CheckBox(this).apply { text = "自动检测镜头并在时间轴分割"; isChecked = true }
        root.addView(split)
        root.addView(Button(this).apply {
            text = "批量选择视频"
            setOnClickListener {
                if (!running) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "video/*"; addCategory(Intent.CATEGORY_OPENABLE); putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }, 41)
            }
        })
        root.addView(Button(this).apply { text = "返回"; setOnClickListener { if (!running) finish() } })
        setContentView(root)
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode != 41 || resultCode != Activity.RESULT_OK || data == null || running) return
        val uris = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
        if(uris.isEmpty()) return
        running = true
        val detect = split.isChecked
        status.text = "正在创建工程…"
        lifecycleScope.launch {
            try {
                val path = withContext(Dispatchers.IO) {
                    val api = concat.api
                    check(!api.engine.isFake) { "真实引擎未加载" }
                    val files = uris.map { uri ->
                        val file = File(concat.mediaDir, UUID.randomUUID().toString()+".mp4")
                        try { contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }; file }
                        catch(e: Exception) { file.delete(); throw e }
                    }
                    val first = MediaMetadataRetriever()
                    val shape = try {
                        first.setDataSource(files.first().absolutePath)
                        val w = first.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1080
                        val h = first.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1920
                        val rot = first.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                        if(rot % 180 != 0) Pair(h,w) else Pair(w,h)
                    } finally { runCatching { first.release() } }
                    val project = api.createProject(concat.projectsDir.absolutePath,"Batch-"+System.currentTimeMillis(),shape.first.coerceAtLeast(2)/2*2,shape.second.coerceAtLeast(2)/2*2,30)
                    val ids = files.map { file ->
                        val view = api.import(project,file.absolutePath)
                        view.media.lastOrNull { it.path == file.absolutePath }?.id ?: view.createdId ?: error("素材导入未返回 ID")
                    }
                    var view = api.apply(project,Commands.addClipsInSequence(ids,0.0))
                    if(detect) for((idx,file) in files.withIndex()) {
                        val original = view.clips.firstOrNull { it.mediaId == ids[idx] && it.kind == ClipKind.Video } ?: continue
                        val boundaries = cuts(file,view.fps)
                        for(t in boundaries) {
                            val at = original.start+t
                            val clip = view.clips.firstOrNull { it.mediaId == ids[idx] && it.kind == ClipKind.Video && at > it.start+0.04 && at < it.end-0.04 } ?: continue
                            view = api.apply(project,Commands.splitClips(listOf(clip.id),at))
                        }
                    }
                    api.save(project)
                    project
                }
                status.text = "工程创建成功"
                startActivity(Intent(this@BatchActivity, MainActivity::class.java).putExtra("open",path).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
                finish()
            } catch(e: Exception) { status.text = "失败："+(e.message ?: e.javaClass.simpleName) }
            finally { running = false }
        }
    }
    private fun cuts(file: File, fps: Double): List<Double> {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.absolutePath)
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return emptyList()
            val step = maxOf(80L,dur/12000)
            val found = mutableListOf<Double>()
            var prev: IntArray? = null
            var t = 0L
            var last = 0L
            while(t < dur) {
                val frame = if(android.os.Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(t*1000,MediaMetadataRetriever.OPTION_CLOSEST,96,96) else r.getFrameAtTime(t*1000,MediaMetadataRetriever.OPTION_CLOSEST)
                if(frame != null) {
                    val b = Bitmap.createScaledBitmap(frame,96,96,true)
                    val p = IntArray(9216); b.getPixels(p,0,96,0,0,96,96)
                    if(b !== frame) b.recycle()
                    frame.recycle()
                    prev?.let { q ->
                        var diff = 0.0
                        val ha = IntArray(64); val hb = IntArray(64)
                        for(i in p.indices) {
                            val a=p[i]; val c=q[i]
                            diff += abs(Color.red(a)-Color.red(c))+abs(Color.green(a)-Color.green(c))+abs(Color.blue(a)-Color.blue(c))
                            fun bin(v:Int)= (Color.red(v) shr 6)*16+(Color.green(v) shr 6)*4+(Color.blue(v) shr 6)
                            ha[bin(a)]++; hb[bin(c)]++
                        }
                        val pd=diff/(p.size*765.0)
                        val hd=ha.indices.sumOf { abs(ha[it]-hb[it]) }/(2.0*p.size)
                        if((pd>0.12 && hd>0.16 || pd>0.24) && t-last>=240 && dur-t>=120) {
                            found.add(round(t/1000.0*fps)/fps); last=t
                        }
                    }
                    prev=p
                }
                t+=step
            }
            return found.distinct()
        } finally { runCatching { r.release() } }
    }
}
