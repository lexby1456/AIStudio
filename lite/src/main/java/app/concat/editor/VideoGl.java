package app.concat.editor;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Samples decoded frames on the GPU and draws them directly to the encoder surface. */
final class VideoGl implements AutoCloseable {
    private static final int SAMPLE_SIZE = 48;
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final String VERTEX =
            "attribute vec2 position; varying vec2 uv; void main() {"
            + "gl_Position = vec4(position,0.,1.); uv = vec2(position.x+1.,1.-position.y)*.5; }";
    private static final String FRAGMENT =
            "#extension GL_OES_EGL_image_external : require\n"
            + "precision highp float; varying vec2 uv; uniform samplerExternalOES frame;"
            + "uniform mat4 transform; uniform int rotation; uniform vec4 mask; uniform float dy;"
            + "uniform vec4 viewRect; uniform vec4 patchRect; uniform sampler2D patch;"
            + "vec4 sampleFrame(vec2 p) {"
            + " if(rotation==90) p=vec2(p.y,1.-p.x);"
            + " else if(rotation==180) p=1.-p;"
            + " else if(rotation==270) p=vec2(1.-p.y,p.x);"
            + " return texture2D(frame,(transform*vec4(p.x,1.-p.y,0.,1.)).xy); }"
            + "void main() {"
            + " if(uv.x>=mask.x && uv.x<mask.z && uv.y>=mask.y && uv.y<mask.w) {"
            + "   float top=mask.y-dy*.5; float bottom=mask.w+dy*.5;"
            + "   gl_FragColor=mix(sampleFrame(vec2(uv.x,top)),sampleFrame(vec2(uv.x,bottom)),"
            + "                    clamp((uv.y-top)/(bottom-top),0.,1.));"
            + " } else {"
            + "   vec2 p=mix(viewRect.xy,viewRect.zw,uv);"
            + "   gl_FragColor=sampleFrame(p);"
            + "   if(p.x>=patchRect.x && p.x<patchRect.z && p.y>=patchRect.y && p.y<patchRect.w) {"
            + "     vec4 fixedPixel=texture2D(patch,(p-patchRect.xy)/(patchRect.zw-patchRect.xy));"
            + "     gl_FragColor.rgb=mix(gl_FragColor.rgb,fixedPixel.rgb,fixedPixel.a);"
            + "   }"
            + " } }";

    private final FloatBuffer vertices = ByteBuffer.allocateDirect(8 * Float.BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final ByteBuffer pixels = ByteBuffer.allocateDirect(SAMPLE_SIZE * SAMPLE_SIZE * 4);
    private final int[] previous = new int[SAMPLE_SIZE * SAMPLE_SIZE * 3];
    private final Semaphore available = new Semaphore(0);
    private final float[] transform = new float[16];
    private final EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
    private EGLConfig config;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface preview = EGL14.EGL_NO_SURFACE;
    private EGLSurface window = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture texture;
    private Surface decoderSurface;
    private HandlerThread callbacks;
    private int program;
    private int position;
    private int transformUniform;
    private int maskUniform;
    private int dyUniform;
    private int viewUniform;
    private int patchUniform;
    private int cropFramebuffer;
    private int patchTexture;
    private int cropWidth;
    private int cropHeight;
    private ByteBuffer cropPixels;
    private float[] patchRectangle;
    private boolean hasPrevious;

    VideoGl(int rotation) {
        try {
            initialize(rotation);
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }
    }

    private void initialize(int rotation) {
        require(EGL14.eglInitialize(display, new int[2], 0, new int[2], 0), "initialize EGL");
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        int[] attributes = {
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
        };
        require(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0)
                && count[0] > 0, "choose EGL config");
        config = configs[0];
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        require(context != EGL14.EGL_NO_CONTEXT, "create GL context");
        preview = EGL14.eglCreatePbufferSurface(display, config, new int[]{
                EGL14.EGL_WIDTH, SAMPLE_SIZE, EGL14.EGL_HEIGHT, SAMPLE_SIZE, EGL14.EGL_NONE}, 0);
        require(preview != EGL14.EGL_NO_SURFACE, "create analysis surface");
        current(preview);

        int[] textureId = new int[1];
        GLES20.glGenTextures(1, textureId, 0);
        int target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
        GLES20.glBindTexture(target, textureId[0]);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        texture = new SurfaceTexture(textureId[0]);
        decoderSurface = new Surface(texture);
        callbacks = new HandlerThread("Decoded frame callback");
        callbacks.start();
        texture.setOnFrameAvailableListener(ignored -> available.release(), new Handler(callbacks.getLooper()));

        program = GLES20.glCreateProgram();
        int vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX);
        int fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT);
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) throw new IllegalStateException(GLES20.glGetProgramInfoLog(program));
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        GLES20.glUseProgram(program);
        position = GLES20.glGetAttribLocation(program, "position");
        transformUniform = GLES20.glGetUniformLocation(program, "transform");
        maskUniform = GLES20.glGetUniformLocation(program, "mask");
        dyUniform = GLES20.glGetUniformLocation(program, "dy");
        viewUniform = GLES20.glGetUniformLocation(program, "viewRect");
        patchUniform = GLES20.glGetUniformLocation(program, "patchRect");
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "patch"), 1);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "rotation"), rotation);
        vertices.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).flip();
    }

    String renderer() { return GLES20.glGetString(GLES20.GL_RENDERER); }

    Surface decoderSurface() { return decoderSurface; }

    void attachEncoder(Surface surface) {
        window = EGL14.eglCreateWindowSurface(display, config, surface, new int[]{EGL14.EGL_NONE}, 0);
        require(window != EGL14.EGL_NO_SURFACE, "attach encoder surface");
    }

    void detachEncoder() {
        if (window == EGL14.EGL_NO_SURFACE) return;
        current(preview);
        EGL14.eglDestroySurface(display, window);
        window = EGL14.EGL_NO_SURFACE;
    }

    void latch() throws InterruptedException {
        if (!available.tryAcquire(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Decoder surface frame timeout");
        }
        current(preview);
        texture.updateTexImage();
        texture.getTransformMatrix(transform);
    }

    double difference() {
        draw(SAMPLE_SIZE, SAMPLE_SIZE, null, null, null);
        GLES20.glReadPixels(0, 0, SAMPLE_SIZE, SAMPLE_SIZE, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
        checkGl("read analysis pixels");
        int score = 0;
        for (int index = 0; index < previous.length; index++) {
            int value = pixels.get(index + index / 3) & 255;
            score += Math.abs(value - previous[index]);
            previous[index] = value;
        }
        double difference = hasPrevious ? score / (255.0 * previous.length) : 0;
        hasPrevious = true;
        return difference;
    }

    void encode(int width, int height, float[] mask, long ptsUs) {
        current(window);
        draw(width, height, mask, null, patchRectangle);
        require(EGLExt.eglPresentationTimeANDROID(display, window, ptsUs * 1000), "set frame timestamp");
        require(EGL14.eglSwapBuffers(display, window), "send frame to encoder");
    }

    ByteBuffer readCrop(float[] rectangle, int width, int height) {
        if (cropPixels == null) initializeCrop(width, height);
        if (width != cropWidth || height != cropHeight) throw new IllegalArgumentException("Crop size changed");
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, cropFramebuffer);
        try {
            draw(width, height, null, rectangle, null);
            cropPixels.clear();
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, cropPixels);
            checkGl("read subtitle crop");
            return cropPixels;
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        }
    }

    private void initializeCrop(int width, int height) {
        cropWidth = width;
        cropHeight = height;
        cropPixels = ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(width, height), 4));
        int[] textures = new int[2];
        GLES20.glGenTextures(2, textures, 0);
        patchTexture = textures[1];
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        configureTexture(textures[0], width, height);
        int[] framebuffer = new int[1];
        GLES20.glGenFramebuffers(1, framebuffer, 0);
        cropFramebuffer = framebuffer[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, cropFramebuffer);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, textures[0], 0);
        int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        configureTexture(patchTexture, width, height);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) throw new IllegalStateException("Crop framebuffer: " + status);
        checkGl("allocate subtitle textures");
    }

    private static void configureTexture(int texture, int width, int height) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
    }

    void setPatch(float[] rectangle, ByteBuffer pixels) {
        patchRectangle = pixels == null ? null : rectangle;
        if (pixels == null) return;
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, patchTexture);
        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, cropWidth, cropHeight,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        checkGl("upload subtitle repair");
    }

    private void draw(int width, int height, float[] mask, float[] view, float[] patch) {
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUniformMatrix4fv(transformUniform, 1, false, transform, 0);
        if (mask == null) GLES20.glUniform4f(maskUniform, 0, 0, 0, 0);
        else GLES20.glUniform4fv(maskUniform, 1, mask, 0);
        if (view == null) GLES20.glUniform4f(viewUniform, 0, 0, 1, 1);
        else GLES20.glUniform4fv(viewUniform, 1, view, 0);
        if (patch == null) GLES20.glUniform4f(patchUniform, 0, 0, 0, 0);
        else GLES20.glUniform4fv(patchUniform, 1, patch, 0);
        GLES20.glUniform1f(dyUniform, 1f / height);
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, vertices);
        GLES20.glEnableVertexAttribArray(position);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        checkGl("draw video frame");
    }

    private void current(EGLSurface surface) {
        require(EGL14.eglMakeCurrent(display, surface, surface, context), "make video surface current");
    }

    private static int compile(int type, String code) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, code);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) throw new IllegalStateException(GLES20.glGetShaderInfoLog(shader));
        return shader;
    }

    private static void checkGl(String operation) {
        int code = GLES20.glGetError();
        if (code != GLES20.GL_NO_ERROR) throw new IllegalStateException(operation + ": GL " + code);
    }

    private static void require(boolean valid, String operation) {
        if (!valid) throw new IllegalStateException(operation + ": EGL " + EGL14.eglGetError());
    }

    @Override
    public void close() {
        if (decoderSurface != null) decoderSurface.release();
        if (texture != null) texture.release();
        if (callbacks != null) callbacks.quitSafely();
        if (display == EGL14.EGL_NO_DISPLAY) return;
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
        if (preview != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, preview);
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
        EGL14.eglReleaseThread();
        EGL14.eglTerminate(display);
    }
}
