package net.tvcast.receiver;

import android.content.Context;
import android.graphics.PixelFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayDeque;

/**
 * The sharp layer above the video.
 *
 * This layer holds an exact (lossless) copy of the Mac's screen at full resolution wherever the
 * picture stands still, and small changes (typing, a button, a menu) arrive here as exact pixels:
 * they skip the video encoder and decoder altogether. Where something moves, the Mac says CLEAR
 * with the video frame that shows the motion, and those cells are uncovered when that frame is on
 * screen: motion is shown by the video underneath, which may run at a lower resolution. When it is
 * still again, the exact pixels come back and the cells fade in.
 *
 * Where sharp cells meet uncovered ones, the sharp side fades out over most of a cell instead of
 * ending in a hard step. (This TV applies adaptive contrast to its video plane: the same grey came
 * out 249 on a dark frame and 231 on a bright one, so a hard edge would show as a seam.) The fade
 * lies entirely inside the sharp cells, so what is left in an uncovered cell is never shown.
 *
 * Its own surface and GL thread: an update is a texture upload of the changed rectangle plus one
 * draw, handed to the compositor at once, without waiting for the app's UI frame.
 */
final class TileLayer extends SurfaceView implements SurfaceHolder.Callback {
    static final int CELL = 32;
    private static final long FADE_IN_MS = 110, CLEAR_LATE_MS = 150;

    interface StatsSink { void tileStats(int count, long sumUs, long maxUs); }

    StatsSink sink;
    private final HandlerThread thread = new HandlerThread("tvcast-tiles", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final Handler gl;

    // Everything below is touched only on the GL thread.
    private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surf = EGL14.EGL_NO_SURFACE;
    private EGLConfig config;
    private int prog, tex, maskTex, aPos, aUv, uTex, uMask, uMaskScale, uSolid;
    private int surfW, surfH;
    private int fullW, fullH, cols, rows;
    private boolean texReady;
    // Per cell: coverage now (0..1), when its fade-in began (0: not fading), and the number of the
    // last update, so a CLEAR sent before newer pixels arrived does not take those away.
    private float[] cover = new float[0];
    private long[] fadeFrom = new long[0];
    private long[] cellSeq = new long[0];
    private long seq;
    /** Mask texels per cell side: the fade is computed on the CPU at this resolution. */
    private static final int SUB = 4;
    private byte[] mask = new byte[0];
    private ByteBuffer maskBuf;
    private boolean maskDirty;
    private int maskW, maskH;
    // The Mac sends rectangles of at most 16 cells by 1.
    private static final int SCRATCH_W = 16 * CELL, SCRATCH_H = CELL;
    private final int[] scratch = new int[16];
    private int scratchNext, fbo, uSwizzle;
    private android.view.Choreographer choreographer;
    private boolean frameAsked;
    private final android.view.Choreographer.FrameCallback onFrame = t -> { frameAsked = false; requestDraw(); };
    /** Waiting for their video frame: {pts, seq when it came, arrival ms, rects...}. */
    private final ArrayDeque<long[]> clears = new ArrayDeque<>();
    private final ArrayDeque<Long> undrawn = new ArrayDeque<>();
    private boolean drawPosted;
    private int statN;
    private long statSum, statMax = Long.MIN_VALUE, statSince;

    TileLayer(Context c) {
        super(c);
        thread.start();
        gl = new Handler(thread.getLooper());
        gl.post(() -> choreographer = android.view.Choreographer.getInstance());
        getHolder().setFormat(PixelFormat.TRANSLUCENT);
        setZOrderMediaOverlay(true);   // above the video surface, below the app's window
        getHolder().addCallback(this);
        setVisibility(GONE);
    }

    private volatile boolean active;
    private final java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(1);

    /** Waits for the surface of a layer just switched on: pixels that come sooner would be lost. */
    void awaitReady() {
        try { ready.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
    }

    /** The screen is gone for good: gives the GL context and the thread back. */
    void destroy() {
        gl.post(() -> {
            if (dpy != EGL14.EGL_NO_DISPLAY && ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
            ctx = EGL14.EGL_NO_CONTEXT;
            thread.quitSafely();
        });
    }

    // ---- API (any thread) ----

    /** A new stream: size of the layer in pixels; nothing covered yet. */
    void configure(int w, int h) {
        active = true;
        // The view exists only while the layer is in use: a full-screen overlay costs memory and
        // composition time even when it is empty.
        post(() -> setVisibility(VISIBLE));
        gl.post(() -> { fullW = w; fullH = h; texReady = false; clears.clear(); prepare(); requestDraw(); });
    }

    /** The stream ended: nothing of it stays on screen. */
    void reset() {
        if (!active) return;
        active = false;
        post(() -> setVisibility(GONE));
        gl.post(() -> {
            fullW = fullH = 0; texReady = false;
            clears.clear(); undrawn.clear();
            requestDraw();
        });
    }

    /** Exact pixels (BGRA, row-major w*h) at (x, y), captured at ptsUs. */
    void put(long ptsUs, int[] rects, ByteBuffer[] pixels) {
        gl.post(() -> {
            if (!prepare()) return;
            long now = SystemClock.uptimeMillis();
            seq++;
            // Each rectangle goes into a small scratch texture and is drawn from there into the
            // layer's framebuffer. (Writing into the big texture directly makes this driver copy all
            // of it, ~5 ms, whenever the GPU may still be reading it; this way nothing waits.)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
            GLES20.glViewport(0, 0, fullW, fullH);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glUseProgram(prog);
            GLES20.glUniform1i(uTex, 0);
            GLES20.glUniform1f(uSolid, 1f);
            GLES20.glUniform1f(uSwizzle, 1f);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            for (int k = 0; k < pixels.length; k++) {
                if (pixels[k] == null) continue;
                int x = rects[4 * k], y = rects[4 * k + 1], w = rects[4 * k + 2], h = rects[4 * k + 3];
                if (x + w > fullW || y + h > fullH || w > SCRATCH_W || h > SCRATCH_H) continue;
                int st = scratch[scratchNext]; scratchNext = (scratchNext + 1) % scratch.length;
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, st);
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels[k]);
                // Framebuffer row 0 = picture row 0, the same way up as a texture upload.
                quad(-1 + 2f * x / fullW, -1 + 2f * y / fullH, -1 + 2f * (x + w) / fullW, -1 + 2f * (y + h) / fullH,
                        0, 0, w / (float) SCRATCH_W, h / (float) SCRATCH_H);
                forCells(x, y, w, h, i -> {
                    cellSeq[i] = seq;
                    // A cell already showing sharp pixels changes at once; one that showed video fades in.
                    if (cover[i] < 1f && fadeFrom[i] == 0) fadeFrom[i] = now;
                });
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            undrawn.add(ptsUs);
            requestDraw();
        });
    }

    /** Uncover these cells when the video frame `pts` is on screen. */
    void clearAt(long pts, int[] r) {
        gl.post(() -> {
            long[] c = new long[3 + r.length];
            c[0] = pts; c[1] = seq; c[2] = SystemClock.uptimeMillis();
            for (int k = 0; k < r.length; k++) c[3 + k] = r[k];
            clears.add(c);
            gl.postDelayed(this::clearsIfLate, CLEAR_LATE_MS + 5);
        });
    }

    /** The video frame with this timestamp is now on screen. */
    void videoShown(long pts) {
        if (!active) return;
        gl.post(() -> { if (applyClears(pts, Long.MIN_VALUE)) requestDraw(); });
    }

    // ---- GL thread: cells ----

    private interface CellFn { void at(int i); }

    private void forCells(int x, int y, int w, int h, CellFn f) {
        for (int cy = y / CELL; cy < Math.min(rows, (y + h + CELL - 1) / CELL); cy++)
            for (int cx = x / CELL; cx < Math.min(cols, (x + w + CELL - 1) / CELL); cx++) f.at(cy * cols + cx);
    }

    /** Applies the clears due by video frame `pts`, or (pts = MIN) those that waited too long. */
    private boolean applyClears(long pts, long lateBefore) {
        boolean any = false;
        while (!clears.isEmpty() && (clears.peek()[0] <= pts || clears.peek()[2] <= lateBefore)) {
            long[] c = clears.poll();
            if (!texReady) continue;
            for (int k = 3; k + 3 < c.length; k += 4) {
                forCells((int) c[k], (int) c[k + 1], (int) c[k + 2], (int) c[k + 3], i -> {
                    if (cellSeq[i] > c[1]) return;          // newer pixels came after this CLEAR was sent
                    cover[i] = 0; fadeFrom[i] = 0; maskDirty = true;
                });
            }
            any = true;
        }
        return any;
    }

    private void clearsIfLate() {
        // The frame that shows the motion never came (dropped on the way): uncover anyway.
        if (applyClears(Long.MIN_VALUE, SystemClock.uptimeMillis() - CLEAR_LATE_MS)) requestDraw();
    }

    /** Edge fade by distance (in cells) from the side of a cell. */
    private static final float[] RAMP = new float[SUB];
    // The outermost texel is 0: the mask is filtered linearly, and this keeps the blend from
    // reaching into the uncovered neighbour (whose pixels here may be out of date).
    static { for (int k = 0; k < SUB; k++) RAMP[k] = Math.min(1f, k / (SUB - 1f) / 0.8f); }

    /** Recomputes the mask: each cell's coverage, faded towards less covered neighbours. */
    private void buildMask() {
        int mw = cols * SUB;
        for (int cy = 0; cy < rows; cy++) for (int cx = 0; cx < cols; cx++) {
            float c = cover[cy * cols + cx];
            int base = cy * SUB * mw + cx * SUB;
            if (c == 0) {
                for (int sy = 0; sy < SUB; sy++) java.util.Arrays.fill(mask, base + sy * mw, base + sy * mw + SUB, (byte) 0);
                continue;
            }
            float l = cx > 0 ? cover[cy * cols + cx - 1] : 1, r = cx < cols - 1 ? cover[cy * cols + cx + 1] : 1;
            float u = cy > 0 ? cover[(cy - 1) * cols + cx] : 1, d = cy < rows - 1 ? cover[(cy + 1) * cols + cx] : 1;
            float ul = cx > 0 && cy > 0 ? cover[(cy - 1) * cols + cx - 1] : 1, ur = cx < cols - 1 && cy > 0 ? cover[(cy - 1) * cols + cx + 1] : 1;
            float dl = cx > 0 && cy < rows - 1 ? cover[(cy + 1) * cols + cx - 1] : 1, dr = cx < cols - 1 && cy < rows - 1 ? cover[(cy + 1) * cols + cx + 1] : 1;
            for (int sy = 0; sy < SUB; sy++) {
                float fy = RAMP[sy], gy = RAMP[SUB - 1 - sy];      // distance from the top, from the bottom
                for (int sx = 0; sx < SUB; sx++) {
                    float fx = RAMP[sx], gx = RAMP[SUB - 1 - sx];
                    float a = c;
                    a = Math.min(a, edge(l, fx)); a = Math.min(a, edge(r, gx));
                    a = Math.min(a, edge(u, fy)); a = Math.min(a, edge(d, gy));
                    a = Math.min(a, edge(ul, Math.max(fx, fy))); a = Math.min(a, edge(ur, Math.max(gx, fy)));
                    a = Math.min(a, edge(dl, Math.max(fx, gy))); a = Math.min(a, edge(dr, Math.max(gx, gy)));
                    mask[base + sy * mw + sx] = (byte) Math.round(a * 255);
                }
            }
        }
    }

    /** Coverage allowed at `ramp` from the side towards a neighbour with coverage `n`. */
    private static float edge(float n, float ramp) { return n + (1 - n) * ramp; }

    /** Steps fade-ins; true while any is still running. */
    private boolean stepFades(long now) {
        boolean running = false;
        for (int i = 0; i < cover.length; i++) {
            if (fadeFrom[i] == 0) continue;
            float t = Math.min(1f, (now - fadeFrom[i]) / (float) FADE_IN_MS);
            float e = 1 - (1 - t) * (1 - t);               // ease out
            float v = Math.max(cover[i], e);
            if (t >= 1f) { v = 1f; fadeFrom[i] = 0; } else running = true;
            if (v != cover[i]) { cover[i] = v; maskDirty = true; }
        }
        return running;
    }

    // ---- surface ----

    @Override public void surfaceCreated(SurfaceHolder h) { }

    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {
        gl.post(() -> {
            surfW = w; surfH = hh;
            if (initEgl(h)) { ready.countDown(); requestDraw(); }
        });
    }

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        // The surface must be released before this returns.
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        gl.post(() -> {
            if (surf != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                EGL14.eglDestroySurface(dpy, surf);
                surf = EGL14.EGL_NO_SURFACE;
            }
            done.countDown();
        });
        try { done.await(1, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    // ---- GL thread ----

    private boolean initEgl(SurfaceHolder h) {
        if (dpy == EGL14.EGL_NO_DISPLAY) {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] v = new int[2];
            EGL14.eglInitialize(dpy, v, 0, v, 1);
            int[] attrs = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE};
            EGLConfig[] cfgs = new EGLConfig[1];
            int[] n = new int[1];
            EGL14.eglChooseConfig(dpy, attrs, 0, cfgs, 0, 1, n, 0);
            config = cfgs[0];
            ctx = EGL14.eglCreateContext(dpy, config, EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        }
        // A size change keeps the same window: the EGL surface follows it by itself. (Creating a
        // second one on the same window fails while the first is still current.)
        if (surf != EGL14.EGL_NO_SURFACE) return EGL14.eglMakeCurrent(dpy, surf, surf, ctx);
        surf = EGL14.eglCreateWindowSurface(dpy, config, h.getSurface(), new int[]{EGL14.EGL_NONE}, 0);
        if (surf == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
            Log.w(Receiver.TAG, "tiles: no EGL surface, error 0x" + Integer.toHexString(EGL14.eglGetError()));
            return false;
        }
        EGL14.eglSwapInterval(dpy, 0);   // never wait for a refresh here; the compositor takes the newest
        if (prog == 0) buildProgram();
        return true;
    }

    private static int newTexture(int filter) {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        return t[0];
    }

    /** Makes the textures match the stream size, nothing covered; false if not possible yet. */
    private boolean prepare() {
        if (surf == EGL14.EGL_NO_SURFACE || fullW == 0) return false;
        if (texReady) return true;
        // 1:1 pixels: no filtering needed (and none wanted) for the picture itself.
        if (tex == 0) {
            tex = newTexture(GLES20.GL_NEAREST);
            int[] f = new int[1];
            GLES20.glGenFramebuffers(1, f, 0);
            fbo = f[0];
            for (int i = 0; i < scratch.length; i++) {
                scratch[i] = newTexture(GLES20.GL_NEAREST);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, SCRATCH_W, SCRATCH_H, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            }
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, fullW, fullH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0);
        int fs = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        if (fs != GLES20.GL_FRAMEBUFFER_COMPLETE) Log.w(Receiver.TAG, "tiles: framebuffer 0x" + Integer.toHexString(fs));
        GLES20.glClearColor(0, 0, 0, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        cols = (fullW + CELL - 1) / CELL; rows = (fullH + CELL - 1) / CELL;
        int n = cols * rows;
        cover = new float[n]; fadeFrom = new long[n]; cellSeq = new long[n];
        mask = new byte[n * SUB * SUB]; maskBuf = ByteBuffer.allocateDirect(mask.length);
        if (maskTex == 0) maskTex = newTexture(GLES20.GL_LINEAR);   // linear: smooth between mask texels
        maskW = maskH = 0;
        maskDirty = true;
        texReady = true;
        return true;
    }

    private void requestDraw() {
        if (drawPosted) return;
        drawPosted = true;
        gl.post(this::draw);   // after the rest of what is queued now: one draw for a burst of updates
    }

    private void draw() {
        drawPosted = false;
        if (surf == EGL14.EGL_NO_SURFACE) return;
        long now = SystemClock.uptimeMillis();
        boolean fading = texReady && stepFades(now);
        GLES20.glViewport(0, 0, surfW, surfH);
        GLES20.glClearColor(0, 0, 0, 0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(prog);
        GLES20.glUniform1i(uTex, 0);
        GLES20.glUniform1i(uMask, 1);
        if (texReady) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex);
            if (maskDirty) {
                buildMask();
                maskBuf.position(0);
                maskBuf.put(mask).position(0);
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
                // Allocated once per stream size, then only overwritten (re-allocating a texture the GPU
                // may still be reading makes the driver wait).
                if (maskW != cols || maskH != rows) {
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, cols * SUB, rows * SUB, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, maskBuf);
                    maskW = cols; maskH = rows;
                } else {
                    GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, cols * SUB, rows * SUB, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, maskBuf);
                }
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4);
                maskDirty = false;
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            GLES20.glDisable(GLES20.GL_BLEND);
            // Layer uv -> mask uv: the mask covers whole cells, a little past the layer's edge.
            GLES20.glUniform2f(uMaskScale, fullW / (float) (cols * CELL), fullH / (float) (rows * CELL));
            GLES20.glUniform1f(uSolid, 0f);
            GLES20.glUniform1f(uSwizzle, 0f);
            quad(-1, -1, 1, 1, 0, 1, 1, 0);
        }
        EGL14.eglSwapBuffers(dpy, surf);
        // Fades advance once per display refresh (drawing faster would only keep the GPU busy and
        // delay the next update); updates themselves are still drawn the moment they arrive.
        if (fading && !frameAsked) { frameAsked = true; choreographer.postFrameCallback(onFrame); }
        if (!undrawn.isEmpty()) {
            long w = Receiver.wallUs();
            while (!undrawn.isEmpty()) {
                long e = w - undrawn.poll();
                statN++; statSum += e; if (e > statMax) statMax = e;
            }
            if (statSince == 0) statSince = w;
            if (w - statSince >= 1_000_000) {
                if (sink != null) sink.tileStats(statN, statSum, statMax);
                statN = 0; statSum = 0; statMax = Long.MIN_VALUE; statSince = w;
            }
        }
    }

    private final FloatBuffer verts = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final float[] v = new float[16];

    /** A rectangle in clip space (left, bottom, right, top) and its texture coordinates. */
    private void quad(float l, float b, float r, float t, float ul, float vb, float ur, float vt) {
        v[0] = l; v[1] = b; v[2] = ul; v[3] = vb;
        v[4] = r; v[5] = b; v[6] = ur; v[7] = vb;
        v[8] = l; v[9] = t; v[10] = ul; v[11] = vt;
        v[12] = r; v[13] = t; v[14] = ur; v[15] = vt;
        verts.position(0);
        verts.put(v);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, verts.position(0));
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, verts.position(2));
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glEnableVertexAttribArray(aUv);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private void buildProgram() {
        // The Mac sends BGRA bytes; they are uploaded as they are and swizzled here (z = 1). The
        // layer goes out with straight (not premultiplied) alpha = its cell coverage: this TV's
        // compositor multiplies by alpha itself, so a premultiplied edge would come out too dark
        // (measured: a dip to 179 between 247 and 233). o = 1: drawn as it is (copies into the layer).
        String vs = "attribute vec2 p; attribute vec2 t; varying vec2 v; void main(){ v=t; gl_Position=vec4(p,0.,1.); }";
        String fs = "precision mediump float; varying vec2 v; uniform sampler2D s; uniform sampler2D m; uniform vec2 k; uniform float o; uniform float z;"
                + "void main(){ vec4 c=texture2D(s,v); c=mix(c,c.bgra,z); float a=texture2D(m,v*k).r; gl_FragColor=mix(vec4(c.rgb,c.a*a),c,o); }";
        prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, shader(GLES20.GL_VERTEX_SHADER, vs));
        GLES20.glAttachShader(prog, shader(GLES20.GL_FRAGMENT_SHADER, fs));
        GLES20.glLinkProgram(prog);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) Log.w(Receiver.TAG, "tiles: shader " + GLES20.glGetProgramInfoLog(prog));
        aPos = GLES20.glGetAttribLocation(prog, "p");
        aUv = GLES20.glGetAttribLocation(prog, "t");
        uTex = GLES20.glGetUniformLocation(prog, "s");
        uMask = GLES20.glGetUniformLocation(prog, "m");
        uMaskScale = GLES20.glGetUniformLocation(prog, "k");
        uSolid = GLES20.glGetUniformLocation(prog, "o");
        uSwizzle = GLES20.glGetUniformLocation(prog, "z");
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }
}
