package app.concat.editor;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Rect;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.gpu.GpuDelegate;
import org.tensorflow.lite.nnapi.NnApiDelegate;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.channels.FileChannel;
import java.util.List;

final class MobileInpaint implements AutoCloseable {
    private static final int SIZE = 512;
    private static final int PLANE = SIZE * SIZE;
    private final FloatBuffer input = floats(4 * PLANE);
    private final FloatBuffer output = floats(3 * PLANE);
    private final float[] planar = new float[4 * PLANE];
    private final float[] generated = new float[3 * PLANE];
    private GpuDelegate gpu;
    private NnApiDelegate nnapi;
    private Interpreter interpreter;

    private static FloatBuffer floats(int count) {
        return ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    MobileInpaint(Context context, String accelerator) throws IOException {
        try (AssetFileDescriptor asset = context.getAssets().openFd("migan_fp16.tflite");
             FileInputStream stream = asset.createInputStream()) {
            Interpreter.Options options = new Interpreter.Options().setUseXNNPACK(false);
            if (accelerator.equals("gpu")) {
                gpu = new GpuDelegate();
                options.addDelegate(gpu);
            } else {
                nnapi = new NnApiDelegate(new NnApiDelegate.Options().setAcceleratorName(accelerator)
                        .setUseNnapiCpu(false).setAllowFp16(true));
                options.addDelegate(nnapi);
            }
            interpreter = new Interpreter(stream.getChannel().map(FileChannel.MapMode.READ_ONLY,
                    asset.getStartOffset(), asset.getLength()), options);
        } catch (IOException | RuntimeException | LinkageError error) {
            close();
            throw new IOException("MI-GAN " + accelerator + " 初始化失败", error);
        }
    }

    void repair(byte[] rgb, byte[] mask, int width, int height, List<Rect> boxes,
                byte[] prediction) throws IOException {
        Rect bounds = new Rect();
        for (Rect box : boxes) bounds.union(box);
        int span = Math.max(bounds.width(), bounds.height());
        int side = Math.max(64, ((span + 63) / 32) * 32);
        int left = bounds.centerX() - side / 2;
        int top = bounds.centerY() - side / 2;
        int area = width * height;
        for (int y = 0; y < SIZE; y++) {
            int row = Math.min(height - 1, Math.max(0, top + (2*y+1)*side/(2*SIZE)));
            for (int x = 0; x < SIZE; x++) {
                int col = Math.min(width - 1, Math.max(0, left + (2*x+1)*side/(2*SIZE)));
                int index = row * width + col;
                int dst = y * SIZE + x;
                boolean known = mask[index] != 0;
                planar[dst] = known ? .5f : -.5f;
                for (int c = 0; c < 3; c++) {
                    float value = (rgb[index + c * area] & 255) / 127.5f - 1;
                    planar[dst + (c+1)*PLANE] = known ? value : 0;
                }
            }
        }
        input.clear();
        input.put(planar);
        input.rewind();
        output.rewind();
        interpreter.run(input, output);
        output.rewind();
        output.get(generated);
        for (int y = bounds.top; y < bounds.bottom; y++) {
            for (int x = bounds.left; x < bounds.right; x++) {
                int index = y * width + x;
                if (mask[index] != 0) continue;
                int sample = ((y-top)*SIZE/side)*SIZE + (x-left)*SIZE/side;
                for (int c = 0; c < 3; c++) {
                    float value = generated[sample + c*PLANE];
                    if (!Float.isFinite(value)) throw new IOException("MI-GAN 输出异常");
                    prediction[index + c*area] = (byte)Math.max(0, Math.min(255, Math.round((value+1)*127.5f)));
                }
            }
        }
    }

    @Override public void close() {
        if (interpreter != null) interpreter.close();
        if (gpu != null) gpu.close();
        if (nnapi != null) nnapi.close();
    }
}
