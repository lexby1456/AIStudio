package app.concat.editor;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Rect;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/** Detects subtitle lines within the selected region and composites an offline MI-GAN repair. */
final class SubtitleRepair implements AutoCloseable {
    private static final int DETECTION_LONG_SIDE = 960;
    private static final float[] BGR_MEAN = {.485f, .456f, .406f};
    private static final float[] BGR_STD = {.229f, .224f, .225f};
    private static final float TEXT_THRESHOLD = .30f;
    private static final float COMPONENT_CONFIDENCE = .55f;
    private static final int INFERENCE_THREADS = 4;

    private final OrtEnvironment environment = OrtEnvironment.getEnvironment();
    private final int width;
    private final int height;
    private final int area;
    private final int detectorWidth;
    private final int detectorHeight;
    private final float[] crop;
    private final byte[] image;
    private final byte[] mask;
    private final ByteBuffer repairedRgba;
    private final byte[] rgba;
    private final byte[] patch;
    private final byte[] reference;
    private int reusedDetections;
    private int age;
    private int propagated, sinceKey;
    private boolean history;
    private final byte[] warped;
    private boolean glyphOnly;
    private final FloatBuffer detectionInput;
    private final byte[] previousRgb;
    private final byte[] lastMask;
    private final int[] brightPixels;
    private final ArrayList<Double> ocrTimes = new ArrayList<>();
    private final ArrayList<Double> repairTimes = new ArrayList<>();
    private OrtSession detector;
    private MobileInpaint inpainter;
    private final String accelerator;
    private final byte[] prediction;
    private List<Rect> previousBoxes = Collections.emptyList();
    private long loadNs;
    private long readbackNs;
    private long compositeNs;
    private int maskedFrames;
    private int skippedFrames;
    private int smoothedFrames;
    private int glyphMasks;
    private int rectangleMasks;

    SubtitleRepair(Context context, int videoWidth, int videoHeight, float[] region, String accelerator)
            throws IOException, OrtException {
        this.accelerator = accelerator;
        int left = (int) (region[0] * videoWidth);
        int top = (int) (region[1] * videoHeight);
        int right = Math.min(videoWidth, Math.max(left + 2, Math.round(region[2] * videoWidth)));
        int bottom = Math.min(videoHeight, Math.max(top + 2, Math.round(region[3] * videoHeight)));
        width = right - left;
        height = bottom - top;
        if (width < 16 || height < 16) throw new IOException("请扩大字幕搜索区域");
        area = Math.multiplyExact(width, height);
        rgba = new byte[area * 4];
        patch = new byte[area * 4];
        reference = new byte[area * 4];
        prediction = new byte[area * 3];
        warped = new byte[area * 3];
        crop = new float[]{left / (float) videoWidth, top / (float) videoHeight,
                right / (float) videoWidth, bottom / (float) videoHeight};
        image = new byte[area * 3];
        mask = new byte[area];
        repairedRgba = ByteBuffer.allocateDirect(area * 4);
        previousRgb = new byte[area * 3];
        lastMask = new byte[area];
        brightPixels = new int[(width + 1) * (height + 1)];
        double scale = Math.min(1, DETECTION_LONG_SIDE / (double) Math.max(width, height));
        detectorWidth = multipleOf32(width, scale);
        detectorHeight = multipleOf32(height, scale);
        detectionInput = ByteBuffer.allocateDirect(detectorWidth * detectorHeight * 3 * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        long begin = System.nanoTime();
        try {
            detector = load(context, "paddleocr-det.onnx");
            inpainter = new MobileInpaint(context, accelerator);
        } catch (IOException | OrtException error) {
            close();
            throw error;
        }
        loadNs = System.nanoTime() - begin;
    }

    private static int multipleOf32(int dimension, double scale) {
        return Math.max(32, (int) Math.round(dimension * scale / 32) * 32);
    }

    private OrtSession load(Context context, String asset) throws IOException, OrtException {
        try (AssetFileDescriptor descriptor = context.getAssets().openFd(asset);
             FileInputStream stream = descriptor.createInputStream();
             OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(INFERENCE_THREADS);
            options.setInterOpNumThreads(1);
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            ByteBuffer data = stream.getChannel().map(FileChannel.MapMode.READ_ONLY,
                    descriptor.getStartOffset(), descriptor.getLength());
            return environment.createSession(data, options);
        } catch (java.io.FileNotFoundException missing) {
            throw new IOException("此安装包缺少离线去字幕模型，请安装包含模型的 Lite 版本", missing);
        }
    }

    void drawRepair(VideoGl gl) throws OrtException, IOException {
        long begin = System.nanoTime();
        ByteBuffer rgb = gl.readCrop(crop, width, height);
        readbackNs += System.nanoTime() - begin;
        rgb.get(rgba);
        boolean reuse = history && (glyphOnly || previousBoxes.isEmpty())
                && age < (glyphOnly ? 35 : 6) && sameCaption();
        List<Rect> boxes;
        if (reuse) {
            boxes = previousBoxes;
            reusedDetections++;
            age++;
        } else {
            boxes = detect(rgba);
            System.arraycopy(rgba, 0, reference, 0, rgba.length);
            age = 0;
        }
        glyphOnly = !boxes.isEmpty();
        List<Rect> stableBoxes = stabilize(boxes);
        previousBoxes = stableBoxes;
        // The crop is read bottom-up. MI-GAN expects top-down planar uint8 RGB.
        for (int y = 0; y < height; y++) {
            int sourceRow = (height - y - 1) * width;
            for (int x = 0; x < width; x++) {
                int source = (sourceRow + x) * 4;
                int index = y * width + x;
                for (int channel = 0; channel < 3; channel++) {
                    image[index + channel * area] = rgba[source + channel];
                }
                mask[index] = (byte) 255;
            }
        }
        if (stableBoxes.isEmpty()) {
            System.arraycopy(image, 0, previousRgb, 0, image.length);
            Arrays.fill(lastMask, (byte) 0);
            history = true;
            skippedFrames++;
            gl.setPatch(crop, null);
            return;
        }
        for (Rect box : stableBoxes) {
            if (maskBrightGlyphs(box)) {
                glyphMasks++;
            } else {
                glyphOnly = false;
                rectangleMasks++;
                for (int y = box.top; y < box.bottom; y++) {
                    for (int x = box.left; x < box.right; x++) mask[y * width + x] = (byte) 0;
                }
            }
        }

        boolean tracked = history && glyphOnly && warpBackground(stableBoxes);
        boolean key = !tracked || !reuse || sinceKey >= 9;
        if (key) {
            begin = System.nanoTime();
            inpainter.repair(image, mask, width, height, stableBoxes, prediction);
            repairTimes.add((System.nanoTime() - begin) / 1e6);
            sinceKey = 0;
        } else {
            sinceKey++;
            propagated++;
        }
        begin = System.nanoTime();
        composite(key ? prediction : warped, tracked && key);
        history = true;
        gl.setPatch(crop, repairedRgba);
        compositeNs += System.nanoTime() - begin;
        maskedFrames++;
    }

    private boolean maskBrightGlyphs(Rect box) {
        int w = box.width();
        int h = box.height();
        int stride = w + 1;
        int left = w, right = 0, top = h, bottom = 0;
        Arrays.fill(brightPixels, 0, stride, 0);
        for (int y = 0; y < h; y++) {
            int row = (y + 1) * stride;
            int rowSum = 0;
            brightPixels[row] = 0;
            for (int x = 0; x < w; x++) {
                int index = (box.top + y) * width + box.left + x;
                int r = image[index] & 255;
                int g = image[area + index] & 255;
                int b = image[2 * area + index] & 255;
                int min = Math.min(r, Math.min(g, b));
                int max = Math.max(r, Math.max(g, b));
                if (min >= 193 && max - min <= 42) {
                    rowSum++;
                    left = Math.min(left, x);
                    right = Math.max(right, x);
                    top = Math.min(top, y);
                    bottom = Math.max(bottom, y);
                }
                brightPixels[row + x + 1] = brightPixels[row - stride + x + 1] + rowSum;
            }
        }
        int total = brightPixels[h * stride + w];
        if (total < .025 * w * h || total > .52 * w * h || right - left < .60 * w || bottom - top < .16 * h) {
            return false;
        }
        // Dilation includes the antialiased glyph edges and dark subtitle outlines.
        int radius = Math.max(2, (int) Math.ceil(h * .115));
        for (int y = 0; y < h; y++) {
            int upper = Math.max(0, y - radius) * stride;
            int lower = Math.min(h, y + radius + 1) * stride;
            for (int x = 0; x < w; x++) {
                int before = Math.max(0, x - radius);
                int after = Math.min(w, x + radius + 1);
                int neighbors = brightPixels[lower + after] - brightPixels[lower + before]
                        - brightPixels[upper + after] + brightPixels[upper + before];
                if (neighbors > 0) mask[(box.top + y) * width + box.left + x] = (byte) 0;
            }
        }
        return true;
    }

    // Compare against the last OCR frame to limit drift during fades and moving captions.
    private boolean sameCaption() {
        int bright = 0;
        int changed = 0;
        for (int y = 0; y < height; y += 2) {
            for (int x = 0; x < width; x += 2) {
                int offset = (y * width + x) * 4;
                boolean before = brightPixel(reference, offset);
                boolean now = brightPixel(rgba, offset);
                if (before) bright++;
                if (before != now) changed++;
            }
        }
        if (previousBoxes.isEmpty()) return changed < 6;
        return bright >= 12 && changed * 20 < bright;
    }

    private static boolean brightPixel(byte[] data, int offset) {
        return (data[offset] & 255) >= 193 && (data[offset + 1] & 255) >= 193
                && (data[offset + 2] & 255) >= 193;
    }

    private List<Rect> detect(byte[] rgb) throws OrtException, IOException {
        long begin = System.nanoTime();
        int detectorArea = detectorWidth * detectorHeight;
        for (int y = 0; y < detectorHeight; y++) {
            double sourceY = Math.max(0, (y + .5) * height / detectorHeight - .5);
            int y0 = (int) sourceY;
            int y1 = Math.min(y0 + 1, height - 1);
            float dy = (float) sourceY - y0;
            for (int x = 0; x < detectorWidth; x++) {
                double sourceX = Math.max(0, (x + .5) * width / detectorWidth - .5);
                int x0 = (int) sourceX;
                int x1 = Math.min(x0 + 1, width - 1);
                float dx = (float) sourceX - x0;
                int index = y * detectorWidth + x;
                int upper = ((height - 1 - y0) * width) * 4;
                int lower = ((height - 1 - y1) * width) * 4;
                for (int channel = 0; channel < 3; channel++) {
                    int rgbChannel = 2 - channel;
                    float top = (1 - dx) * (rgb[upper + x0 * 4 + rgbChannel] & 255)
                            + dx * (rgb[upper + x1 * 4 + rgbChannel] & 255);
                    float bottom = (1 - dx) * (rgb[lower + x0 * 4 + rgbChannel] & 255)
                            + dx * (rgb[lower + x1 * 4 + rgbChannel] & 255);
                    float value = ((1 - dy) * top + dy * bottom) / 255f;
                    detectionInput.put(index + channel * detectorArea,
                            (value - BGR_MEAN[channel]) / BGR_STD[channel]);
                }
            }
        }
        try (OnnxTensor tensor = OnnxTensor.createTensor(environment, detectionInput,
                     new long[]{1, 3, detectorHeight, detectorWidth});
             OrtSession.Result output = detector.run(Collections.singletonMap("x", tensor))) {
            OnnxTensor prediction = (OnnxTensor) output.get(0);
            TensorInfo information = prediction.getInfo();
            long[] shape = information.getShape();
            if (!Arrays.equals(shape, new long[]{1, 1, detectorHeight, detectorWidth})) {
                throw new IOException("PaddleOCR 返回了无法识别的概率图");
            }
            List<Rect> boxes = components(prediction.getFloatBuffer());
            ocrTimes.add((System.nanoTime() - begin) / 1e6);
            return boxes;
        }
    }

    private List<Rect> components(FloatBuffer probabilities) {
        int w = detectorWidth;
        int h = detectorHeight;
        int[] queue = new int[w * h];
        boolean[] visited = new boolean[w * h];
        List<Rect> boxes = new ArrayList<>();
        for (int index = 0; index < visited.length; index++) {
            if (visited[index] || probabilities.get(index) < TEXT_THRESHOLD) continue;
            visited[index] = true;
            queue[0] = index;
            int length = 1;
            int left = w, right = 0, top = h, bottom = 0;
            float confidence = 0;
            for (int head = 0; head < length; head++) {
                int point = queue[head];
                int x = point % w;
                int y = point / w;
                left = Math.min(left, x);
                right = Math.max(right, x);
                top = Math.min(top, y);
                bottom = Math.max(bottom, y);
                confidence += probabilities.get(point);
                if (x > 0) length = enqueue(point - 1, length, queue, visited, probabilities);
                if (x + 1 < w) length = enqueue(point + 1, length, queue, visited, probabilities);
                if (y > 0) length = enqueue(point - w, length, queue, visited, probabilities);
                if (y + 1 < h) length = enqueue(point + w, length, queue, visited, probabilities);
            }
            if (length >= 18 && bottom - top >= 2 && right - left >= 4
                    && confidence / length >= COMPONENT_CONFIDENCE) {
                boxes.add(new Rect(left, top, right + 1, bottom + 1));
            }
        }
        return subtitleLines(boxes);
    }

    private List<Rect> subtitleLines(List<Rect> components) {
        List<Rect> lines = new ArrayList<>();
        components.sort((first, second) -> Integer.compare(second.width(), first.width()));
        HashSet<Rect> consumed = new HashSet<>();
        for (Rect anchor : components) {
            if (consumed.contains(anchor) || anchor.width() < 2.2f * anchor.height()) continue;
            Rect line = new Rect(anchor);
            consumed.add(anchor);
            for (Rect neighbor : components) {
                if (consumed.contains(neighbor)) continue;
                int gap = Math.max(neighbor.left - line.right, line.left - neighbor.right);
                if (gap <= 5 * anchor.height() && neighbor.height() <= 1.5f * anchor.height()
                        && Math.abs(neighbor.centerY() - anchor.centerY()) <= .55f * anchor.height()) {
                    line.union(neighbor);
                    consumed.add(neighbor);
                }
            }
            // DB marks the shrunken text polygons. Expand around glyph edges and outlines.
            int expandX = Math.max(3, Math.round(anchor.height() * .58f));
            int expandY = Math.max(3, Math.round(anchor.height() * .75f));
            int w = detectorWidth;
            int h = detectorHeight;
            lines.add(new Rect(Math.max(0, (line.left - expandX) * width / w),
                    Math.max(0, (line.top - expandY) * height / h),
                    Math.min(width, ((line.right + expandX) * width + w - 1) / w),
                    Math.min(height, ((line.bottom + expandY) * height + h - 1) / h)));
        }
        return lines;
    }

    private static int enqueue(int point, int length, int[] queue, boolean[] visited, FloatBuffer probabilities) {
        if (!visited[point] && probabilities.get(point) >= TEXT_THRESHOLD) {
            visited[point] = true;
            queue[length++] = point;
        }
        return length;
    }

    private List<Rect> stabilize(List<Rect> boxes) {
        List<Rect> stabilized = new ArrayList<>(boxes.size());
        HashSet<Rect> used = new HashSet<>();
        for (Rect box : boxes) {
            Rect stable = box;
            for (Rect prior : previousBoxes) {
                if (used.contains(prior)) continue;
                if (Math.abs(prior.top - box.top) <= 4 && Math.abs(prior.bottom - box.bottom) <= 4
                        && Math.abs(prior.left - box.left) <= 4 && Math.abs(prior.right - box.right) <= 4) {
                    stable = prior;
                    used.add(prior);
                    break;
                }
            }
            stabilized.add(stable);
        }
        return stabilized;
    }

    // Match visible context on both sides of the lettering. Never score generated pixels.
    private boolean warpBackground(List<Rect> boxes) {
        for (Rect box : boxes) {
            for (int left = box.left; left < box.right; left += 32) {
                int right = Math.min(left + 32, box.right);
                int start = Math.max(20, left - 16), end = Math.min(width - 20, right + 16);
                int top = Math.max(6, box.top - 24), bottom = Math.min(height - 6, box.bottom + 24);
                int best = Integer.MAX_VALUE, shift = 0;
                for (int dy = -6; dy <= 6; dy++) {
                    for (int dx = -20; dx <= 20; dx += 2) {
                        int offset = dy * width + dx;
                        int error = 0, count = 0;
                        for (int y = top; y < bottom; y += 5) {
                            for (int x = start; x < end; x += 6) {
                                int i = y * width + x;
                                if (mask[i] == 0 || lastMask[i + offset] != 0) continue;
                                error += Math.abs((image[i] & 255) - (previousRgb[i + offset] & 255))
                                        + Math.abs((image[i + area] & 255) - (previousRgb[i + area + offset] & 255));
                                count++;
                            }
                        }
                        if (count < 24) continue;
                        int score = error * 16 / count + Math.abs(dx) + Math.abs(dy);
                        if (score < best) {
                            best = score;
                            shift = offset;
                        }
                    }
                }
                if (best > 320 || left < 20 || right > width - 20 || box.top < 6 || box.bottom > height - 6)
                    return false;
                for (int y = box.top; y < box.bottom; y++) {
                    for (int x = left; x < right; x++) {
                        int i = y * width + x;
                        if (mask[i] != 0) continue;
                        for (int c = i; c < image.length; c += area) warped[c] = previousRgb[c + shift];
                    }
                }
            }
        }
        return true;
    }

    private void composite(byte[] prediction, boolean continuing) {
        repairedRgba.clear();
        int position = 0;
        int blendCount = 0;
        for (int index = 0; index < area; index++) {
            boolean replaced = mask[index] == 0;
            boolean smooth = false;
            if (continuing && replaced) {
                int delta = 0;
                for (int channel = 0; channel < 3; channel++) {
                    int offset = channel * area + index;
                    delta += Math.abs((prediction[offset] & 255) - (warped[offset] & 255));
                }
                // Suppress small frame-to-frame variations while letting real motion through.
                smooth = delta <= 95;
            }
            for (int channel = 0; channel < 3; channel++) {
                int offset = channel * area + index;
                int value = (replaced ? prediction[offset] : image[offset]) & 255;
                if (smooth) value = (value + (warped[offset] & 255) + 1) / 2;
                patch[position++] = (byte) value;
                previousRgb[offset] = (byte) value;
            }
            if (smooth) blendCount++;
            patch[position++] = replaced ? (byte) 255 : 0;
            lastMask[index] = replaced ? (byte) 1 : 0;
        }
        if (blendCount > 0) smoothedFrames++;
        repairedRgba.put(patch);
        repairedRgba.flip();
    }

    JSONObject statistics() throws JSONException {
        return new JSONObject()
                .put("models", "PaddleOCR PP-OCRv5 mobile det + MI-GAN 512 Places2")
                .put("inference_provider", "OCR ONNX CPU, MI-GAN LiteRT " + accelerator)
                .put("inference_threads", INFERENCE_THREADS)
                .put("model_load_ms", loadNs / 1e6)
                .put("crop_readback_ms", readbackNs / 1e6)
                .put("composite_ms", compositeNs / 1e6)
                .put("propagated_frames", propagated)
                .put("migan_runs", repairTimes.size())
                .put("ocr_runs", ocrTimes.size())
                .put("ocr_reused", reusedDetections)
                .put("ocr", latency(ocrTimes))
                .put("migan", latency(repairTimes))
                .put("frames_repaired", maskedFrames)
                .put("frames_without_detected_text", skippedFrames)
                .put("frames_temporally_smoothed", smoothedFrames)
                .put("glyph_masks", glyphMasks)
                .put("rectangular_masks", rectangleMasks);
    }

    private static JSONObject latency(ArrayList<Double> values) throws JSONException {
        double[] sorted = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        JSONObject stats = new JSONObject().put("total_ms", Arrays.stream(sorted).sum());
        if (sorted.length != 0) {
            stats.put("p50_ms", sorted[(int) Math.ceil(sorted.length * .50) - 1]);
            stats.put("p95_ms", sorted[(int) Math.ceil(sorted.length * .95) - 1]);
        }
        return stats;
    }

    @Override
    public void close() throws OrtException {
        try {
            if (inpainter != null) inpainter.close();
        } finally {
            if (detector != null) detector.close();
        }
    }
}
