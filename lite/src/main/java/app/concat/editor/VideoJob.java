package app.concat.editor;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class VideoJob {
    interface Progress { void update(int percent, int shots); }

    private static final long WAIT_US = 10_000;
    private static final long STALL_MS = 15_000;
    private static final String AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final String AAC = MediaFormat.MIMETYPE_AUDIO_AAC;

    private final Context context;
    private final Uri input;
    private final boolean split;
    private final boolean mute;
    private final float[] mask;
    private final String accelerator;
    private final double threshold;
    private final File directory;
    private final AtomicBoolean cancelled;
    private final Progress progress;
    private final JSONObject report;
    private final JSONArray clips = new JSONArray();
    private final ArrayList<Long> inputPts = new ArrayList<>();
    private final ArrayList<Long> decodedPts = new ArrayList<>();
    private final MediaExtractor source = new MediaExtractor();
    private final MediaExtractor audio = new MediaExtractor();
    private MediaFormat audioFormat;
    private VideoGl gl;
    private SubtitleRepair subtitleRepair;
    private MediaCodec decoder;
    private Shot shot;
    private int width;
    private int height;
    private int rate;
    private int colorStandard;
    private int colorRange;
    private int colorTransfer;
    private int audioTracks;
    private int totalAudioPackets;
    private int subtitleTracks;
    private long durationUs;
    private int declaredFrames;
    private long firstUs;
    private long lastUs;
    private long lastStepUs;
    private long sampleNs;
    private long drawNs;
    private long finishNs;
    private long decodeNs;

    VideoJob(Context context, Uri input, boolean split, boolean mute, float[] mask, String accelerator,
             double threshold,
             File directory, AtomicBoolean cancelled, Progress progress, JSONObject report) {
        this.context = context;
        this.input = input;
        this.split = split;
        this.mute = mute;
        this.mask = mask;
        this.accelerator = accelerator;
        this.threshold = threshold;
        this.directory = directory;
        this.cancelled = cancelled;
        this.progress = progress;
        this.report = report;
    }

    File run() throws Exception {
        try {
            report.put("segments", clips);
            prepare();
            decode();
            checkCancelled();
            Collections.sort(inputPts);
            if (decodedPts.isEmpty() || !inputPts.equals(decodedPts)) {
                throw new IOException("解码后帧时间戳与输入不一致");
            }
            if (declaredFrames > 0 && declaredFrames != decodedPts.size()) {
                throw new IOException("视频容器声明 " + declaredFrames + " 帧，实际读取 " + decodedPts.size()
                        + " 帧。请检查输入是否完整。");
            }
            long endUs = Math.max(lastUs + 1, firstUs + durationUs);
            if (endUs <= lastUs + 1) endUs = lastUs + Math.max(1, lastStepUs);
            finishShot(endUs);
            File output = split ? packageShots() : new File(directory, "cleaned.mp4");
            report.put("validation", new JSONObject().put("source_coverage", "all_frame_pts")
                    .put("output_coverage", "all_frame_pts_within_2_us")
                    .put("frame_count", decodedPts.size()).put("audio", mute ? "explicit_mute" :
                            audioFormat == null ? "source_has_no_audio" :
                            totalAudioPackets == 0 ? "no_audio_packets_in_video_interval" : "first_aac_track_packet_copy")
                    .put("audio_packets", totalAudioPackets));
            report.put("output", new JSONObject().put("name", output.getName()).put("bytes", output.length())
                    .put("width", width).put("height", height).put("segment_count", clips.length()));
            progress.update(100, clips.length());
            return output;
        } finally {
            try {
                if (shot != null) shot.close();
            } finally {
                if (decoder != null) decoder.release();
                if (gl != null) gl.close();
                audio.release();
                source.release();
                if (subtitleRepair != null) {
                    try (SubtitleRepair repair = subtitleRepair) {
                        report.put("subtitle_repair", repair.statistics());
                    }
                }
                report.put("stages_ms", new JSONObject().put("decode_and_frame_wait", decodeNs / 1e6)
                        .put("scene_analysis", sampleNs / 1e6).put("draw_and_encode_queue", drawNs / 1e6)
                        .put("finish_mux_and_verify", finishNs / 1e6));
            }
        }
    }

    private void prepare() throws Exception {
        source.setDataSource(context, input, null);
        int videoTrack = track(source, "video/");
        if (videoTrack < 0) throw new IOException("没有可读取的视频轨");
        MediaFormat format = source.getTrackFormat(videoTrack);
        int rotation = integer(format, MediaFormat.KEY_ROTATION, 0);
        width = format.getInteger(MediaFormat.KEY_WIDTH);
        height = format.getInteger(MediaFormat.KEY_HEIGHT);
        int transfer = integer(format, MediaFormat.KEY_COLOR_TRANSFER, 0);
        if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
            throw new IOException("当前版本支持 SDR 视频，暂不处理 HDR");
        }
        colorStandard = integer(format, MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC);
        colorRange = integer(format, MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        colorTransfer = transfer == 0 ? MediaFormat.COLOR_TRANSFER_SDR_VIDEO : transfer;
        applyColor(format);
        if (rotation == 90 || rotation == 270) {
            int swap = width;
            width = height;
            height = swap;
        }
        if (width < 2 || height < 2 || ((width | height) & 1) != 0) {
            throw new IOException("AVC 输出需要偶数宽高");
        }
        rate = Math.max(1, Math.min(120, integer(format, MediaFormat.KEY_FRAME_RATE, 30)));
        durationUs = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0;
        declaredFrames = declaredFrameCount();
        lastStepUs = 1_000_000 / rate;
        format.setInteger(MediaFormat.KEY_ROTATION, 0);
        // Release only one renderable decoder buffer at a time and wait for it to reach GL.
        if (Build.VERSION.SDK_INT >= 31) format.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0);
        source.selectTrack(videoTrack);

        for (int index = 0; index < source.getTrackCount(); index++) {
            String mime = source.getTrackFormat(index).getString(MediaFormat.KEY_MIME);
            if (mime.startsWith("audio/")) audioTracks++;
            if (mime.startsWith("text/") || mime.startsWith("application/")) subtitleTracks++;
        }
        report.put("input", new JSONObject().put("width", width).put("height", height)
                .put("rotation_degrees", rotation).put("duration_us", durationUs)
                .put("declared_frame_count", declaredFrames > 0 ? declaredFrames : JSONObject.NULL)
                .put("audio_tracks", audioTracks).put("text_or_metadata_tracks", subtitleTracks));
        if (!mute && audioTracks > 0) {
            audio.setDataSource(context, input, null);
            int index = track(audio, "audio/");
            audioFormat = audio.getTrackFormat(index);
            if (!AAC.equals(audioFormat.getString(MediaFormat.KEY_MIME))) {
                throw new IOException("保留音频目前支持 AAC。可勾选静音后重新处理。");
            }
            audio.selectTrack(index);
            report.put("audio_first_source_pts_us", audio.getSampleTrackIndex() >= 0
                    ? audio.getSampleTime() : JSONObject.NULL);
        }
        gl = new VideoGl(rotation);
        if (accelerator != null && mask != null) {
            report.put("backend_requested", "MI-GAN LiteRT " + accelerator);
            subtitleRepair = new SubtitleRepair(context, width, height, mask, accelerator);
        }
        report.put("driver", gl.renderer()).put("backend_actual", split ?
                "MediaCodec + GLES downsample + CPU scene score" :
                subtitleRepair != null ? "MediaCodec + GLES + OCR CPU + MI-GAN LiteRT " + accelerator :
                mask != null ? "MediaCodec + GLES line interpolation" : "MediaCodec");
        decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
        report.put("decoder", decoder.getName());
        if (Build.VERSION.SDK_INT >= 29) {
            report.put("decoder_hardware", decoder.getCodecInfo().isHardwareAccelerated());
        }
        decoder.configure(format, gl.decoderSurface(), null, 0);
        decoder.start();
    }

    private int declaredFrameCount() {
        if (Build.VERSION.SDK_INT < 28) return 0;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, input);
            String count = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT);
            return count == null ? 0 : Integer.parseInt(count);
        } catch (RuntimeException unavailable) {
            return 0;
        } finally {
            try { retriever.release(); } catch (IOException | RuntimeException ignored) {}
        }
    }

    private void decode() throws Exception {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        boolean outputDone = false;
        long lastWork = SystemClock.elapsedRealtime();
        while (!outputDone) {
            checkCancelled();
            long start = System.nanoTime();
            boolean fed = false;
            if (!inputDone) {
                int index = decoder.dequeueInputBuffer(0);
                if (index >= 0) {
                    ByteBuffer buffer = decoder.getInputBuffer(index);
                    buffer.clear();
                    int size = source.readSampleData(buffer, 0);
                    if (size < 0) {
                        decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        long pts = source.getSampleTime();
                        decoder.queueInputBuffer(index, 0, size, pts, 0);
                        inputPts.add(pts);
                        source.advance();
                    }
                    fed = true;
                }
            }
            int index = decoder.dequeueOutputBuffer(info, WAIT_US);
            boolean frame = index >= 0 && info.size > 0
                    && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
            if (index >= 0) {
                outputDone = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                decoder.releaseOutputBuffer(index, frame);
                if (frame) gl.latch();
            }
            decodeNs += System.nanoTime() - start;
            if (frame) processFrame(info.presentationTimeUs);
            if (fed || index >= 0) lastWork = SystemClock.elapsedRealtime();
            if (SystemClock.elapsedRealtime() - lastWork > STALL_MS) throw new IOException("视频解码超时");
        }
    }

    private void processFrame(long pts) throws Exception {
        if (decodedPts.isEmpty()) {
            firstUs = pts;
        } else {
            if (lastUs >= pts) throw new IOException("视频帧时间戳重复或倒序");
            lastStepUs = pts - lastUs;
        }
        lastUs = pts;
        decodedPts.add(pts);
        double score = 0;
        if (split) {
            long start = System.nanoTime();
            score = gl.difference();
            sampleNs += System.nanoTime() - start;
        }
        if (shot != null && score >= threshold && pts - shot.startUs >= 100_000) finishShot(pts);
        if (shot == null) {
            String name = split ? String.format(java.util.Locale.ROOT, "shot_%03d.mp4", clips.length() + 1)
                    : "cleaned.mp4";
            shot = new Shot(new File(directory, name), pts, score);
        }
        if (subtitleRepair != null) {
            checkCancelled();
            subtitleRepair.drawRepair(gl);
            checkCancelled();
        }
        long start = System.nanoTime();
        shot.submit(pts);
        drawNs += System.nanoTime() - start;
        int progressInterval = subtitleRepair == null ? 12 : 4;
        if (decodedPts.size() % progressInterval == 1) {
            progress.update(durationUs > 0 ? (int) Math.min(95, 95 * (pts - firstUs) / durationUs) : 0,
                    clips.length());
        }
    }

    private void finishShot(long endUs) throws Exception {
        long start = System.nanoTime();
        try (Shot current = shot) {
            shot = null;
            current.finish(endUs);
        } finally {
            finishNs += System.nanoTime() - start;
        }
    }

    private File packageShots() throws Exception {
        File output = new File(directory, "shots.zip");
        byte[] buffer = new byte[128 * 1024];
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(output))) {
            zip.setLevel(0);
            for (int index = 0; index < clips.length(); index++) {
                checkCancelled();
                String name = clips.getJSONObject(index).getString("file");
                zip.putNextEntry(new ZipEntry(name));
                try (java.io.InputStream stream = Files.newInputStream(new File(directory, name).toPath())) {
                    int size;
                    while ((size = stream.read(buffer)) != -1) {
                        checkCancelled();
                        zip.write(buffer, 0, size);
                    }
                }
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(new JSONObject().put("schema_version", 1).put("segments", clips)
                    .put("total_frames", decodedPts.size()).toString(2).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return output;
    }

    private void checkCancelled() {
        if (cancelled.get()) throw new CancellationException();
    }

    private static int track(MediaExtractor extractor, String prefix) {
        for (int index = 0; index < extractor.getTrackCount(); index++) {
            if (extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME).startsWith(prefix)) return index;
        }
        return -1;
    }

    private static int integer(MediaFormat format, String key, int fallback) {
        return format.containsKey(key) ? format.getInteger(key) : fallback;
    }

    private void applyColor(MediaFormat format) {
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, colorStandard);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, colorRange);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, colorTransfer);
    }

    private final class Shot implements AutoCloseable {
        private final File file;
        private final File videoOnly;
        private final long startUs;
        private final double cutScore;
        private final ArrayList<Long> expected = new ArrayList<>();
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private MediaCodec encoder;
        private Surface surface;
        private MediaMuxer muxer;
        private boolean muxing;
        private int videoIndex;
        private int outputCount;
        private int audioPackets;
        private String codecName;
        private boolean finished;

        Shot(File file, long startUs, double cutScore) throws Exception {
            this.file = file;
            this.videoOnly = audioFormat == null ? file : new File(file.getPath() + ".video");
            this.startUs = startUs;
            this.cutScore = cutScore;
            try {
                MediaFormat format = MediaFormat.createVideoFormat(AVC, width, height);
                applyColor(format);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                format.setInteger(MediaFormat.KEY_BIT_RATE,
                        (int) Math.min(60_000_000, Math.max(1_000_000, (long) width * height * rate / 7)));
                format.setInteger(MediaFormat.KEY_FRAME_RATE, rate);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                if (Build.VERSION.SDK_INT >= 29) format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
                if (name == null) throw new IOException("设备没有支持此尺寸的 AVC 编码器");
                encoder = MediaCodec.createByCodecName(name);
                codecName = encoder.getName();
                report.put("encoder", codecName);
                if (Build.VERSION.SDK_INT >= 29) {
                    report.put("encoder_hardware", encoder.getCodecInfo().isHardwareAccelerated());
                }
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                surface = encoder.createInputSurface();
                encoder.start();
                gl.attachEncoder(surface);
                muxer = new MediaMuxer(videoOnly.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            } catch (Exception failure) {
                close();
                throw failure;
            }
        }

        void submit(long pts) throws Exception {
            drain(false);
            long relative = pts - startUs;
            gl.encode(width, height, subtitleRepair == null ? mask : null, relative);
            expected.add(relative);
            drain(false);
        }

        private void drain(boolean ending) throws Exception {
            long lastWork = SystemClock.elapsedRealtime();
            while (true) {
                checkCancelled();
                int index = encoder.dequeueOutputBuffer(info, ending ? WAIT_US : 0);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!ending) return;
                    if (SystemClock.elapsedRealtime() - lastWork > STALL_MS) throw new IOException("编码收尾超时");
                    continue;
                }
                lastWork = SystemClock.elapsedRealtime();
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    videoIndex = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxing = true;
                } else if (index >= 0) {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (!muxing) throw new IOException("编码器未提供容器格式");
                        muxer.writeSampleData(videoIndex, encoder.getOutputBuffer(index), info);
                        outputCount++;
                    }
                    encoder.releaseOutputBuffer(index, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                }
            }
        }

        void finish(long endUs) throws Exception {
            encoder.signalEndOfInputStream();
            drain(true);
            if (!muxing || outputCount != expected.size() || outputCount == 0) {
                throw new IOException("编码器输出帧数与送入帧数不一致");
            }
            info.set(0, 0, endUs - startUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            muxer.writeSampleData(videoIndex, ByteBuffer.allocateDirect(1), info);
            muxing = false;
            muxer.stop();
            muxer.release();
            muxer = null;
            if (audioFormat != null) addAudio(endUs);
            verify();
            totalAudioPackets += audioPackets;
            clips.put(new JSONObject().put("file", file.getName()).put("start_us", startUs)
                    .put("end_us_exclusive", endUs).put("frame_count", outputCount)
                    .put("last_frame_us", startUs + expected.get(expected.size() - 1))
                    .put("audio_packets", audioPackets).put("encoder", codecName)
                    .put("cut_score", cutScore).put("status", "success"));
            finished = true;
        }

        private void addAudio(long endUs) throws IOException {
            while (audio.getSampleTrackIndex() >= 0 && audio.getSampleTime() < startUs) {
                checkCancelled();
                audio.advance();
            }
            if (audio.getSampleTrackIndex() < 0 || audio.getSampleTime() >= endUs) {
                Files.move(videoOnly.toPath(), file.toPath());
                return;
            }
            MediaExtractor video = new MediaExtractor();
            MediaMuxer combined = null;
            try {
                video.setDataSource(videoOnly.getAbsolutePath());
                int sourceIndex = track(video, "video/");
                MediaFormat videoFormat = video.getTrackFormat(sourceIndex);
                video.selectTrack(sourceIndex);
                combined = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                int destination = combined.addTrack(videoFormat);
                int audioIndex = combined.addTrack(audioFormat);
                combined.start();
                copyTrack(video, combined, destination, 0, endUs - startUs,
                        Math.max(2 * 1024 * 1024, integer(videoFormat, MediaFormat.KEY_MAX_INPUT_SIZE, 0)));
                info.set(0, 0, endUs - startUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                combined.writeSampleData(destination, ByteBuffer.allocateDirect(1), info);
                audioPackets = copyTrack(audio, combined, audioIndex, startUs, endUs, 64 * 1024);
                combined.stop();
            } finally {
                video.release();
                if (combined != null) combined.release();
                videoOnly.delete();
            }
        }

        private int copyTrack(MediaExtractor extractor, MediaMuxer destination, int index,
                              long originUs, long endUs, int bufferSize) throws IOException {
            ByteBuffer buffer = ByteBuffer.allocateDirect(bufferSize);
            int packets = 0;
            while (extractor.getSampleTrackIndex() >= 0 && extractor.getSampleTime() < endUs) {
                checkCancelled();
                if (Build.VERSION.SDK_INT >= 28 && extractor.getSampleSize() > buffer.capacity()) {
                    buffer = ByteBuffer.allocateDirect(Math.toIntExact(extractor.getSampleSize()));
                }
                buffer.clear();
                int count = extractor.readSampleData(buffer, 0);
                if (count <= 0 || count > buffer.capacity()) throw new IOException("读取封装采样失败");
                int flags = (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                info.set(0, count, extractor.getSampleTime() - originUs, flags);
                destination.writeSampleData(index, buffer, info);
                packets++;
                extractor.advance();
            }
            return packets;
        }

        private void verify() throws Exception {
            MediaExtractor output = new MediaExtractor();
            try {
                output.setDataSource(file.getAbsolutePath());
                int index = track(output, "video/");
                int outputAudio = track(output, "audio/");
                if (index < 0 || (audioPackets > 0 && outputAudio < 0)) {
                    throw new IOException("导出片段缺少媒体轨");
                }
                MediaFormat format = output.getTrackFormat(index);
                if (format.getInteger(MediaFormat.KEY_WIDTH) != width ||
                        format.getInteger(MediaFormat.KEY_HEIGHT) != height) {
                    throw new IOException("导出片段尺寸变化");
                }
                output.selectTrack(index);
                if ((output.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) == 0) {
                    throw new IOException("导出片段缺少起始关键帧");
                }
                for (long pts : expected) {
                    checkCancelled();
                    long actual = output.getSampleTime();
                    if (actual < 0 || Math.abs(actual - pts) > 2) {
                        throw new IOException("导出片段帧时间戳不完整: " + actual + " / " + pts);
                    }
                    output.advance();
                }
                if (output.getSampleTime() >= 0) throw new IOException("导出片段出现重复帧");
                if (audioPackets > 0) {
                    output.unselectTrack(index);
                    output.selectTrack(outputAudio);
                    output.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    int count = 0;
                    while (output.getSampleTrackIndex() >= 0) {
                        checkCancelled();
                        count++;
                        output.advance();
                    }
                    if (count != audioPackets) throw new IOException("导出片段音频包数量与输入不一致");
                }
            } finally {
                output.release();
            }
        }

        @Override
        public void close() {
            try {
                gl.detachEncoder();
            } finally {
                if (encoder != null) encoder.release();
                if (surface != null) surface.release();
                if (muxer != null) {
                    if (muxing) {
                        try { muxer.stop(); } catch (RuntimeException ignored) {}
                    }
                    muxer.release();
                }
                if (!finished) {
                    if (!videoOnly.equals(file)) videoOnly.delete();
                    file.delete();
                }
            }
        }
    }
}
