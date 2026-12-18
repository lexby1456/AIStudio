package app.concat.editor;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.WindowManager;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs the same media pipeline as VideoActivity with a fixture staged using adb run-as. */
public final class VideoRegressionRunner extends Instrumentation {
    private Bundle arguments;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        this.arguments = arguments;
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        JSONObject report = new JSONObject();
        long time = 0;
        int exitCode = Activity.RESULT_CANCELED;
        File directory = null;
        Activity foreground = null;
        try {
            Context context = getTargetContext();
            // OriginOS can suspend media and inference work when the instrumentation is headless.
            foreground = startActivitySync(new Intent(context, VideoActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Activity active = foreground;
            runOnMainSync(() -> active.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
            time = SystemClock.elapsedRealtime();
            String fixture = arguments.getString("fixture", "");
            String mode = arguments.getString("mode", "");
            if ("probe".equals(mode)) {
                for (String chip : new String[]{"mtk-neuron_shim", "mtk-dsp_shim", "mtk-mdla_shim"}) {
                    android.util.Log.i("InpaintProbe", chip);
                    try (MobileInpaint model = new MobileInpaint(context, chip)) {
                        java.nio.ByteBuffer image = java.nio.ByteBuffer.allocate(3*65536);
                        java.nio.ByteBuffer mask = java.nio.ByteBuffer.allocate(65536);
                        java.util.Arrays.fill(image.array(), (byte)140);
                        java.util.Arrays.fill(mask.array(), (byte)255);
                        for (int y=100; y<150; y++) java.util.Arrays.fill(mask.array(),y*256+100,y*256+150,(byte)0);
                        model.repair(image.array(), mask.array(), 256, 256, java.util.Collections.singletonList(
                                new android.graphics.Rect(100,100,150,150)), image.array());
                        result.putString(chip, "center=" + (image.get(128*256+128)&255));
                    } catch (Exception failure) {
                        result.putString(chip, failure.toString());
                    }
                }
                exitCode = Activity.RESULT_OK;
                return;
            }
            if (!fixture.matches("[a-zA-Z0-9_-]+\\.mp4")) throw new IOException("Invalid fixture name");
            String accelerator = "gpu";
            if (mode.equals("neuron") || mode.equals("mdla")) {
                accelerator = "mtk-" + mode + "_shim";
                mode = "ai";
            }
            if (!mode.equals("split") && !mode.equals("mask") && !mode.equals("ai") && !mode.equals("subtitles")) {
                throw new IOException("Expected mode split, mask, ai, or subtitles");
            }
            File source = new File(context.getFilesDir(), fixture);
            if (!source.isFile()) throw new IOException("Fixture is missing in files directory");
            directory = new File(context.getCacheDir(), "regression-" + UUID.randomUUID());
            if (!directory.mkdir()) throw new IOException("Could not create output directory");
            result.putString("directory", directory.getName());
            report.put("schema_version", 1).put("mode", mode).put("status", "running")
                    .put("app_version", BuildConfig.VERSION_NAME).put("git_commit", BuildConfig.GIT_REVISION)
                    .put("test_execution", "foreground_activity")
                    .put("android", android.os.Build.VERSION.SDK_INT).put("device", android.os.Build.MODEL);
            boolean ai = mode.equals("ai");
            float[] region = (ai || mode.equals("mask")) ? new float[]{.03f, .76f, .97f, .93f} : null;
            File output = new VideoJob(context, Uri.fromFile(source), mode.equals("split"), false, region,
                    ai ? accelerator : null, .22, directory, new AtomicBoolean(), (value, shots) -> {}, report).run();
            report.put("status", "success");
            result.putString("output", output.getName());
            exitCode = Activity.RESULT_OK;
        } catch (Exception failure) {
            result.putString("error", android.util.Log.getStackTraceString(failure));
        } finally {
            if (foreground != null) {
                Activity active = foreground;
                runOnMainSync(active::finish);
            }
            if (directory != null) {
                try {
                    report.put("status", exitCode == Activity.RESULT_OK ? "success" : "failed")
                            .put("elapsed_ms", SystemClock.elapsedRealtime() - time);
                    if (exitCode != Activity.RESULT_OK) report.put("error", result.getString("error"));
                    Files.write(new File(directory, "report.json").toPath(),
                            report.toString(2).getBytes(StandardCharsets.UTF_8));
                } catch (Exception failure) {
                    result.putString("report_error", failure.toString());
                    exitCode = Activity.RESULT_CANCELED;
                }
            }
            finish(exitCode, result);
        }
    }
}
