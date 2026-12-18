package app.concat.editor;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.VideoView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class VideoActivity extends Activity {
    private static final int PICK_VIDEO = 100;
    private static final int SAVE_OUTPUT = 101;
    private static final int SAVE_LOG = 102;

    private final AtomicBoolean cancelled = new AtomicBoolean();
    private Uri input;
    private final java.util.ArrayList<Uri> queue = new java.util.ArrayList<>();
    private Button combined, folderPick;
    private TextView queueLabel;
    private boolean combining;
    private int batchIndex, batchTotal;
    private File batchFolder;
    private JSONArray batchReports;
    private int batchFailures;
    private static final int PICK_FOLDER=103;
    private File result;
    private File log;
    private boolean busy;
    private int previewRequest;
    private TextView status;
    private ProgressBar progress;
    private CheckBox burnedIn;
    private android.widget.Spinner accelerator;
    private CheckBox mute;
    private SeekBar sensitivity;
    private MaskView mask;
    private Button choose;
    private Button remove;
    private Button split;
    private Button cancel;
    private Button preview;
    private Button export;
    private Button exportLog;
    private Button diagnostics;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setBackgroundColor(0xfff2f2f7);
        getWindow().setStatusBarColor(0xfff2f2f7);
        getWindow().setNavigationBarColor(0xfff2f2f7);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(content);
        setContentView(scroll);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(dp(20) + insets.getSystemWindowInsetLeft(), dp(12) + insets.getSystemWindowInsetTop(),
                    dp(20) + insets.getSystemWindowInsetRight(), dp(18) + insets.getSystemWindowInsetBottom());
            return insets;
        });

        TextView title = label(content, "视频工作室", 34);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        label(content, "AI STUDIO  ·  本地批量处理", 13);
        title.setTextColor(Color.rgb(27, 41, 68));
        choose = button(content, "＋ 多选视频", this::pick);
        folderPick=button(content,"选择素材文件夹",()->startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),PICK_FOLDER));
        queueLabel=label(content,"尚未导入素材",15);
        mask = new MaskView();
        mask.setContentDescription("视频预览，拖动框选字幕区域");
        mask.setVisibility(View.GONE);
        content.addView(mask, new LinearLayout.LayoutParams(-1, dp(220)));

        burnedIn = new CheckBox(this);
        burnedIn.setText("离线 AI 去画面字幕 · 拖框限定搜索区域");
        burnedIn.setChecked(true);
        burnedIn.setOnCheckedChangeListener((view, checked) -> {
            mask.invalidate();
            refresh();
        });
        content.addView(burnedIn);
        accelerator = new android.widget.Spinner(this);
        accelerator.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"去字幕 · GPU", "去字幕 · 联发科 Neuron", "去字幕 · 联发科 MDLA"}));
        content.addView(accelerator);
        remove = button(content, "批量去字幕", () -> startBatch(false,false));

        TextView sensitivityLabel = label(content, "分镜灵敏度 50%", 14);
        sensitivity = new SeekBar(this);
        sensitivity.setContentDescription("分镜灵敏度");
        sensitivity.setMax(100);
        sensitivity.setProgress(50);
        sensitivity.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                sensitivityLabel.setText("分镜灵敏度 " + value + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        content.addView(sensitivity);
        split = button(content, "批量自动分镜", () -> startBatch(true,false));
        combined=button(content,"组合处理 · 去字幕 → 分镜",()->startBatch(false,true));
        mute = new CheckBox(this);
        mute.setText("静音导出");
        content.addView(mute);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        content.addView(progress, new LinearLayout.LayoutParams(-1, dp(12)));
        status = label(content, "请选择要处理的视频", 16);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        cancel = button(content, "取消任务", () -> {
            cancelled.set(true);
            cancel.setEnabled(false);
            status.setText("正在取消");
        });
        preview = button(content, "预览结果", this::preview);
        export = button(content, "导出处理结果", () -> save(result, SAVE_OUTPUT));
        exportLog = button(content, "导出最近任务日志", () -> save(log, SAVE_LOG));
        diagnostics = button(content, "图片修复与算力诊断",
                () -> startActivity(new Intent(this, MainActivity.class)));
        if (state != null && state.getString("input") != null) select(Uri.parse(state.getString("input")));
        result = remembered("output");
        log = remembered("log");
        refresh();
    }

    private File remembered(String key) {
        String path = getPreferences(MODE_PRIVATE).getString(key, null);
        File file = path == null ? null : new File(path);
        return file != null && file.isFile() ? file : null;
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (input != null) out.putString("input", input.toString());
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private TextView label(LinearLayout parent, String text, int size) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setPadding(0, dp(7), 0, dp(7));
        parent.addView(view);
        return view;
    }

    private Button button(LinearLayout parent, String text, Runnable action) {
        Button view = new Button(this);
        view.setText(text);
        view.setAllCaps(false);
        view.setTextColor(0xff007aff);
        view.setTextSize(16);
        android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable();bg.setColor(Color.WHITE);bg.setCornerRadius(dp(14));
        view.setBackground(bg);view.setMinHeight(dp(50));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,dp(52));lp.setMargins(0,dp(4),0,dp(4));view.setLayoutParams(lp);
        view.setOnClickListener(ignored -> action.run());
        parent.addView(view);
        return view;
    }

    private void refresh() {
        choose.setEnabled(!busy);
        folderPick.setEnabled(!busy);
        combined.setEnabled(!busy && input!=null && (!burnedIn.isChecked() || mask.frame!=null));
        queueLabel.setText("待处理素材："+queue.size()+" 个 · 字幕框统一应用");
        remove.setEnabled(!busy && input != null && (!burnedIn.isChecked() || mask.frame != null));
        split.setEnabled(!busy && input != null);
        burnedIn.setEnabled(!busy);
        accelerator.setEnabled(!busy && burnedIn.isChecked());
        sensitivity.setEnabled(!busy);
        mute.setEnabled(!busy);
        cancel.setVisibility(busy ? View.VISIBLE : View.GONE);
        cancel.setEnabled(!cancelled.get());
        preview.setEnabled(!busy && result != null);
        export.setEnabled(!busy && result != null);
        exportLog.setEnabled(!busy && log != null);
        diagnostics.setEnabled(!busy);
    }

    private void pick() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("video/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(intent, PICK_VIDEO);
    }

    private void select(Uri uri) {
        input = uri;
        mask.frame = null;
        mask.region.set(.03f, .76f, .97f, .93f);
        mask.setVisibility(View.GONE);
        refresh();
        status.setText("正在读取视频预览");
        int request = ++previewRequest;
        new Thread(() -> {
            Bitmap bitmap = null;
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(getApplicationContext(), uri);
                if (Build.VERSION.SDK_INT >= 27) {
                    int width = metadataInt(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                    int height = metadataInt(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                    if (width > 0 && height > 0) {
                        double scale = Math.min(1, 720.0 / Math.max(width, height));
                        bitmap = retriever.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                Math.max(1, (int) (width * scale)), Math.max(1, (int) (height * scale)));
                    }
                } else {
                    bitmap = retriever.getFrameAtTime();
                }
            } catch (Exception ignored) {
                // Automatic scene splitting does not require a preview frame.
            } finally {
                try { retriever.release(); } catch (Exception ignored) {}
            }
            Bitmap frame = bitmap;
            runOnUiThread(() -> {
                if (request != previewRequest || isDestroyed()) return;
                mask.frame = frame;
                mask.setVisibility(frame == null ? View.GONE : View.VISIBLE);
                mask.invalidate();
                if (!busy) status.setText(frame == null ? "预览读取失败，可使用自动分镜或仅移除字幕轨" : "视频已选定");
                refresh();
            });
        }, "Video preview").start();
    }

    private static int metadataInt(MediaMetadataRetriever retriever, int key) {
        String value = retriever.extractMetadata(key);
        return value == null ? 0 : Integer.parseInt(value);
    }

    private void startBatch(boolean sceneSplit,boolean combine){
        if(busy||input==null)return;
        java.util.ArrayList<Uri> items=new java.util.ArrayList<>(queue);
        if(items.isEmpty())items.add(input);
        float[] region=sceneSplit||!burnedIn.isChecked()?null:new float[]{mask.region.left,mask.region.top,mask.region.right,mask.region.bottom};
        boolean silent=mute.isChecked(); double threshold=.40-.36*sensitivity.getProgress()/100.0;
        String backend=region==null?null:new String[]{"gpu","mtk-neuron_shim","mtk-mdla_shim"}[accelerator.getSelectedItemPosition()];
        cancelled.set(false);busy=true;refresh();getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        new Thread(()->{
            File dir=new File(getFilesDir(),"batch-"+UUID.randomUUID());dir.mkdirs();
            JSONArray reports=new JSONArray();int failures=0,success=0;
            for(int i=0;i<items.size()&&!cancelled.get();i++){
                final int index=i; JSONObject record=new JSONObject();File item=new File(dir,String.format(java.util.Locale.US,"%03d",i+1));item.mkdirs();
                long began=SystemClock.elapsedRealtime();
                try{
                    record.put("index",i+1).put("mode",combine?"combined":sceneSplit?"split":"subtitle");
                    JSONObject first=new JSONObject();record.put("first",first);
                    File out=new VideoJob(getApplicationContext(),items.get(i),sceneSplit,silent,region,backend,threshold,item,cancelled,(p,n)->runOnUiThread(()->{progress.setProgress((index*100+(combine?p/2:p))/items.size());status.setText("任务 "+(index+1)+"/"+items.size()+" · "+p+"%");}),first).run();
                    if(combine){File next=new File(item,"split");next.mkdirs();JSONObject second=new JSONObject();record.put("second",second);
                        out=new VideoJob(getApplicationContext(),Uri.fromFile(out),true,silent,null,null,threshold,next,cancelled,(p,n)->runOnUiThread(()->{progress.setProgress((index*100+50+p/2)/items.size());status.setText("分镜 "+(index+1)+"/"+items.size()+" · "+p+"%");}),second).run();}
                    record.put("status","success").put("output",out.getAbsolutePath());success++;
                }catch(Exception e){failures++;try{record.put("status",cancelled.get()?"cancelled":"failed").put("error",android.util.Log.getStackTraceString(e));}catch(Exception ignored){}}
                try{record.put("elapsed_ms",SystemClock.elapsedRealtime()-began);reports.put(record);Files.write(new File(item,"report.json").toPath(),record.toString(2).getBytes(StandardCharsets.UTF_8));}catch(Exception ignored){}
            }
            File summary=new File(dir,"batch-report.json"),zip=new File(dir,"batch-output.zip");File packaged=null;
            try{Files.write(summary.toPath(),new JSONObject().put("app_version",BuildConfig.VERSION_NAME).put("git_commit",BuildConfig.GIT_REVISION).put("total",items.size()).put("success",success).put("failed",failures).put("cancelled",cancelled.get()).put("runs",reports).toString(2).getBytes(StandardCharsets.UTF_8));
                try(java.util.zip.ZipOutputStream z=new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(zip))){zipTree(dir,dir,z,zip);}packaged=zip;
            }catch(Exception e){android.util.Log.e("Batch","export",e);}
            final File produced=packaged;final int ok=success,bad=failures;
            runOnUiThread(()->{if(isDestroyed())return;result=produced;log=summary.isFile()?summary:null;getPreferences(MODE_PRIVATE).edit().putString("output",result==null?null:result.getAbsolutePath()).putString("log",log==null?null:log.getAbsolutePath()).apply();busy=false;getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);status.setText("批处理结束 · 成功 "+ok+" / 失败 "+bad+" / 总计 "+items.size());refresh();});
        },"Batch queue").start();
    }
    private void zipTree(File base,File dir,java.util.zip.ZipOutputStream z,File skip)throws IOException{
        File[] files=dir.listFiles();if(files==null)return;
        for(File f:files){if(f.equals(skip))continue;if(f.isDirectory())zipTree(base,f,z,skip);else{z.putNextEntry(new java.util.zip.ZipEntry(base.toURI().relativize(f.toURI()).getPath()));Files.copy(f.toPath(),z);z.closeEntry();}}
    }
    private void addUri(Uri uri){if(!queue.contains(uri))queue.add(uri);try{getContentResolver().takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);}catch(Exception ignored){}}
    private void start(boolean sceneSplit) {
        if (busy || input == null) return;
        float[] region = sceneSplit || !burnedIn.isChecked() ? null :
                new float[]{mask.region.left, mask.region.top, mask.region.right, mask.region.bottom};
        boolean silent = mute.isChecked();
        double threshold = .40 - .36 * sensitivity.getProgress() / 100.0;
        Uri uri = input;
        cancelled.set(false);
        busy = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        refresh();
        progress.setProgress(0);
        status.setText("正在处理视频");
        String[] backends = {"gpu", "mtk-neuron_shim", "mtk-mdla_shim"};
        String backend = region == null ? null : backends[accelerator.getSelectedItemPosition()];
        new Thread(() -> runJob(sceneSplit, silent, region, threshold, uri, backend), "Video processing").start();
    }

    private void runJob(boolean sceneSplit, boolean silent, float[] region, double threshold, Uri uri, String backend) {
        long startMs = SystemClock.elapsedRealtime();
        String id = UUID.randomUUID().toString();
        File folder = new File(getCacheDir(), id);
        File reports = new File(getFilesDir(), "video-reports");
        File reportFile = new File(reports, id + ".json");
        JSONObject report = new JSONObject();
        File completed = null;
        String message;
        try {
            report.put("schema_version", 1).put("run_id", id)
                    .put("tier", sceneSplit ? "video_scene_split" : "video_subtitle_removal")
                    .put("app_version", BuildConfig.VERSION_NAME).put("git_commit", BuildConfig.GIT_REVISION)
                    .put("device", Build.MODEL).put("android", Build.VERSION.SDK_INT)
                    .put("backend_requested", "MediaCodec + GLES").put("backend_actual", JSONObject.NULL)
                    .put("driver", JSONObject.NULL).put("codec", "video/avc")
                    .put("input", JSONObject.NULL).put("output", JSONObject.NULL)
                    .put("validation", JSONObject.NULL).put("thermal", JSONObject.NULL)
                    .put("thermal_reason", "not_measured")
                    .put("errors", new JSONArray()).put("muted", silent);
            if (!folder.mkdir()) throw new IOException("无法创建任务工作目录");
            if (sceneSplit) report.put("scene_threshold", threshold);
            else if (region != null) {
                JSONArray values = new JSONArray();
                for (float value : region) values.put(value);
                report.put("burned_in_mask_xyxy", values);
            }
            long availableBefore = availableMemory();
            completed = new VideoJob(getApplicationContext(), uri, sceneSplit, silent, region, backend, threshold,
                    folder, cancelled, (value, count) -> runOnUiThread(() -> {
                        if (isDestroyed() || cancelled.get()) return;
                        progress.setProgress(value);
                        status.setText(sceneSplit ? "自动分镜 " + value + "%，已验证 " + count + " 段"
                                : "去字幕 " + value + "%");
                    }), report).run();
            report.put("memory", new JSONObject().put("available_before_bytes", availableBefore)
                    .put("available_after_bytes", availableMemory()));
            report.put("status", "success");
            if (sceneSplit) {
                message = "分镜完成，共 " + report.getJSONArray("segments").length() + " 段";
            } else if (region != null) {
                int frames = report.getJSONObject("subtitle_repair").getInt("frames_repaired");
                message = frames == 0 ? "选框内未检测到字幕" : "离线去字幕完成，已修复 " + frames + " 帧";
            } else {
                message = "视频处理完成";
            }
        } catch (Exception error) {
            boolean stopped = error instanceof CancellationException;
            try {
                report.put("status", stopped ? "cancelled" : "failed");
                if (!stopped) report.getJSONArray("errors").put(new JSONObject()
                        .put("message", error.toString()).put("stack", android.util.Log.getStackTraceString(error)));
            } catch (Exception ignored) {}
            message = stopped ? "任务已取消" : "处理失败：" + error.getLocalizedMessage();
        }
        File savedReport = null;
        try {
            report.put("elapsed_ms", SystemClock.elapsedRealtime() - startMs);
            if (!reports.isDirectory() && !reports.mkdir()) throw new IOException("无法创建日志目录");
            Files.write(reportFile.toPath(), report.toString(2).getBytes(StandardCharsets.UTF_8));
            savedReport = reportFile;
        } catch (Exception error) {
            message += "。日志保存失败";
        }
        if (completed == null) deleteResultFolder(folder);
        File produced = completed;
        File recorded = savedReport;
        String finalMessage = message;
        runOnUiThread(() -> {
            if (produced != null) {
                File previous = remembered("output");
                getPreferences(MODE_PRIVATE).edit().putString("output", produced.getAbsolutePath()).apply();
                if (previous != null && !previous.equals(produced)) deleteResultFolder(previous.getParentFile());
                result = produced;
            }
            if (recorded != null) {
                getPreferences(MODE_PRIVATE).edit().putString("log", recorded.getAbsolutePath()).apply();
                log = recorded;
            }
            if (isDestroyed()) return;
            busy = false;
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            status.setText(finalMessage);
            refresh();
        });
    }

    private long availableMemory() {
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        getSystemService(ActivityManager.class).getMemoryInfo(info);
        return info.availMem;
    }

    private void deleteResultFolder(File folder) {
        if (!getCacheDir().equals(folder.getParentFile())) return;
        File[] files = folder.listFiles();
        if (files != null) for (File file : files) file.delete();
        folder.delete();
    }

    private void preview() {
        if (result == null) return;
        if (result.getName().endsWith(".mp4")) {
            play(result);
            return;
        }
        File[] clips = result.getParentFile().listFiles((dir, name) -> name.endsWith(".mp4"));
        if (clips == null || clips.length == 0) return;
        java.util.Arrays.sort(clips);
        String[] labels = new String[clips.length];
        for (int index = 0; index < clips.length; index++) labels[index] = clips[index].getName();
        new AlertDialog.Builder(this).setTitle("选择片段").setItems(labels, (dialog, index) -> play(clips[index])).show();
    }

    private void play(File file) {
        VideoView player = new VideoView(this);
        player.setMinimumHeight(dp(260));
        MediaController controls = new MediaController(this);
        player.setMediaController(controls);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(file.getName()).setView(player)
                .setPositiveButton("关闭", null).create();
        dialog.setOnDismissListener(ignored -> player.stopPlayback());
        dialog.show();
        player.setVideoPath(file.getAbsolutePath());
        player.start();
    }

    private void save(File file, int request) {
        if (file == null) return;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        String name = file.getName();
        intent.setType(name.endsWith(".zip") ? "application/zip" :
                name.endsWith(".mp4") ? "video/mp4" : "application/json");
        intent.putExtra(Intent.EXTRA_TITLE, request == SAVE_LOG ? "video-report.json" : name);
        startActivityForResult(intent, request);
    }

    @Override
    protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (code != RESULT_OK || data == null) return;
        if(request==PICK_VIDEO && data.getClipData()!=null){queue.clear();for(int i=0;i<data.getClipData().getItemCount();i++)addUri(data.getClipData().getItemAt(i).getUri());if(!queue.isEmpty())select(queue.get(0));return;}
        if(data.getData()==null)return;
        Uri uri = data.getData();
        if(request==PICK_FOLDER){queue.clear();try{getContentResolver().takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);String id=android.provider.DocumentsContract.getTreeDocumentId(uri);Uri children=android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(uri,id);try(android.database.Cursor c=getContentResolver().query(children,new String[]{"document_id","mime_type"},null,null,null)){while(c!=null&&c.moveToNext()){if(c.getString(1).startsWith("video/"))queue.add(android.provider.DocumentsContract.buildDocumentUriUsingTree(uri,c.getString(0)));}}if(!queue.isEmpty())select(queue.get(0));else{input=null;refresh();status.setText("文件夹无视频");}}catch(Exception e){status.setText(e.toString());}return;}
        if (request == PICK_VIDEO) {
            queue.clear();addUri(uri);
            if ((data.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            select(uri);
        } else if (request == SAVE_OUTPUT || request == SAVE_LOG) {
            File file = request == SAVE_OUTPUT ? result : log;
            if (file == null) return;
            busy = true;
            refresh();
            cancel.setVisibility(View.GONE);
            status.setText("正在导出");
            new Thread(() -> {
                String message = "导出成功";
                try (OutputStream stream = getContentResolver().openOutputStream(uri)) {
                    if (stream == null) throw new IOException("无法打开导出位置");
                    Files.copy(file.toPath(), stream);
                } catch (Exception error) {
                    message = "导出失败：" + error.getLocalizedMessage();
                }
                String finalMessage = message;
                runOnUiThread(() -> {
                    busy = false;
                    status.setText(finalMessage);
                    refresh();
                });
            }, "Video export").start();
        }
    }

    @Override
    protected void onDestroy() {
        cancelled.set(true);
        super.onDestroy();
    }

    private final class MaskView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF image = new RectF();
        private final RectF region = new RectF();
        private Bitmap frame;
        private float startX;
        private float startY;
        private final RectF beforeTouch = new RectF();

        MaskView() { super(VideoActivity.this); }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (frame == null) return;
            float scale = Math.min(getWidth() / (float) frame.getWidth(), getHeight() / (float) frame.getHeight());
            float w = frame.getWidth() * scale;
            float h = frame.getHeight() * scale;
            image.set((getWidth() - w) / 2, (getHeight() - h) / 2,
                    (getWidth() + w) / 2, (getHeight() + h) / 2);
            paint.setColor(Color.WHITE);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawBitmap(frame, null, image, paint);
            if (!burnedIn.isChecked()) return;
            float left = image.left + region.left * w;
            float top = image.top + region.top * h;
            float right = image.left + region.right * w;
            float bottom = image.top + region.bottom * h;
            paint.setColor(0x443BBEF8);
            canvas.drawRect(left, top, right, bottom, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            paint.setColor(0xff62d2ff);
            canvas.drawRect(left, top, right, bottom, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (busy || frame == null || image.isEmpty() || !burnedIn.isChecked()) return false;
            float x = Math.max(0, Math.min(1, (event.getX() - image.left) / image.width()));
            float y = Math.max(.01f, Math.min(.99f, (event.getY() - image.top) / image.height()));
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (!image.contains(event.getX(), event.getY())) return false;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    startX = x;
                    startY = y;
                    beforeTouch.set(region);
                    return true;
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_UP:
                    if (Math.abs(x - startX) >= .01 && Math.abs(y - startY) >= .01) {
                        region.set(Math.min(x, startX), Math.min(y, startY), Math.max(x, startX), Math.max(y, startY));
                        invalidate();
                    }
                    if (event.getActionMasked() == MotionEvent.ACTION_UP) performClick();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    region.set(beforeTouch);
                    invalidate();
                    return true;
                default:
                    return false;
            }
        }

        @Override public boolean performClick() { return super.performClick(); }
    }
}
