package com.shiati.libraryvault;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.pdf.PdfRenderer;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Custom view that renders a PDF page using PdfRenderer.
 *
 * Horizontal (single-page) reading with:
 *  - smooth pinch-to-zoom anchored on the gesture focus point,
 *  - animated double-tap zoom (fit <-> 2.25x) and animated +/- buttons,
 *  - a high-resolution re-render shortly after a pinch settles, so a
 *    zoomed page stays sharp instead of stretching the fit bitmap,
 *  - fling pagination and a short slide transition between pages
 *    (only while fitted to the screen; when zoomed, drags pan),
 *  - tap zones (RTL book order): left = next, right = previous,
 *    centre = toggle reader chrome.
 *  - a small paper margin and a soft shadow so the page sits calmly
 *    on a warm background instead of filling the screen edge to edge.
 */
public class PdfPageView extends View {

    private volatile PdfRenderer renderer;
    private volatile ParcelFileDescriptor fileDescriptor;
    private volatile int pageIndex = 0;
    private volatile int pageCount = 0;

    // Page rendering runs on a single background thread: opening a page of
    // a 100MB+ book on the UI thread is what froze the app (ANR). The UI
    // thread only swaps in finished bitmaps. `renderGeneration` drops
    // stale results when the reader turns pages quickly.
    private final Object renderLock = new Object();
    private ExecutorService renderExecutor;
    private volatile int renderGeneration = 0;
    private volatile boolean pdfClosed = true;
    private volatile boolean loadingPage = false;
    private int pagePointW = 0;
    private int pendingTransitionDir = 0;

    private Bitmap pageBitmap;

    // Neighbour-page prefetch cache (prefetched pages only, never the page
    // currently on screen): turning to a prefetched page is instant instead
    // of waiting for a fresh render. Evicted bitmaps are recycled here
    // because the cache owns them exclusively.
    private ExecutorService prefetchExecutor;
    private final LinkedHashMap<Integer, Bitmap> pageCache =
            new LinkedHashMap<Integer, Bitmap>(4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, Bitmap> eldest) {
                    if (size() > 3) {
                        Bitmap b = eldest.getValue();
                        if (b != null) b.recycle();
                        return true;
                    }
                    return false;
                }
            };
    private final Matrix matrix = new Matrix();

    // Zoom/pan state. `scale` is absolute; `fitScale` is the value that
    // fits the page (with margin) to the view, so relative zoom is
    // scale / fitScale. All zoom gestures are clamped in relative terms.
    private float scale = 1.0f;
    private float fitScale = 0f;
    private float translateX = 0f;
    private float translateY = 0f;
    private static final float MIN_REL_ZOOM = 0.55f;
    private static final float MAX_REL_ZOOM = 6.0f;
    private static final float BASE_RENDER_FACTOR = 2.0f;
    private static final int MAX_BITMAP_DIM = 3600;
    private static final long MAX_BITMAP_PIXELS = 12000000L;

    private ScaleGestureDetector scaleDetector;
    private GestureDetector gestureDetector;
    private final PointF lastTouch = new PointF();
    private boolean isDragging = false;
    private boolean scaling = false;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private ValueAnimator zoomAnimator;
    private ValueAnimator transitionAnimator;
    private float transitionOffsetX = 0f;
    private int transitionAlpha = 255;
    private final Runnable hiResRunnable = new Runnable() {
        @Override public void run() { renderSharperIfNeeded(); }
    };

    // Callbacks for page navigation
    public interface PageChangeListener {
        void onTapLeft();
        void onTapRight();
        void onTapCenter();
    }
    private PageChangeListener pageListener;

    // Night mode
    private boolean nightMode = false;
    private final Paint nightPaint = new Paint();
    private final Paint dayPaint = new Paint();

    public void setNightMode(boolean night) {
        nightMode = night;
        if (nightMode) {
            ColorMatrix cm = new ColorMatrix(new float[]{
                -1,0,0,0,255, 0,-1,0,0,255, 0,0,-1,0,255, 0,0,0,1,0});
            nightPaint.setColorFilter(new ColorMatrixColorFilter(cm));
            setBackgroundColor(Color.parseColor("#171410"));
        } else {
            nightPaint.setColorFilter(null);
            setBackgroundColor(Color.WHITE);
        }
        invalidate();
    }

    public boolean isNightMode() { return nightMode; }

    public PdfPageView(Context context) {
        super(context);
        init(context);
    }

    public PdfPageView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    private void init(Context context) {
        scaleDetector = new ScaleGestureDetector(context, new ScaleListener());
        gestureDetector = new GestureDetector(context, new GestureListener());
        setBackgroundColor(Color.WHITE);
    }

    public void setPageChangeListener(PageChangeListener listener) {
        this.pageListener = listener;
    }

    public void openPdf(String path) throws IOException {
        closePdf();
        pdfClosed = false;
        renderExecutor = Executors.newSingleThreadExecutor();
        File file;
        try { file = materializeInput(path); } catch (Exception e) { throw new IOException(e); }
        fileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        renderer = new PdfRenderer(fileDescriptor);
        pageCount = renderer.getPageCount();
        pageIndex = 0;
    }

    /**
     * Open the document and render its first page entirely on a background
     * thread, so a large book can never block (or ANR) the UI. The plain
     * background simply shows until the first bitmap is swapped in.
     */
    public void openPdfAsync(final String path, final int initialPage,
                             final Runnable onReady, final Runnable onError) {
        closePdf();
        pdfClosed = false;
        loadingPage = true;
        renderExecutor = Executors.newSingleThreadExecutor();
        final ExecutorService ex = renderExecutor;
        final int gen = ++renderGeneration;
        ex.execute(new Runnable() {
            @Override public void run() {
                try {
                    File file = materializeInput(path);
                    ParcelFileDescriptor pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
                    PdfRenderer r = new PdfRenderer(pfd);
                    synchronized (renderLock) {
                        if (pdfClosed || gen != renderGeneration) {
                            try { r.close(); } catch (Exception ignored) {}
                            try { pfd.close(); } catch (Exception ignored) {}
                            return;
                        }
                        fileDescriptor = pfd;
                        renderer = r;
                        pageCount = r.getPageCount();
                        pageIndex = pageCount > 0 ? Math.max(0, Math.min(initialPage, pageCount - 1)) : 0;
                    }
                    renderOnBg(gen, pageIndex, BASE_RENDER_FACTOR, false);
                } catch (Exception e) {
                    loadingPage = false;
                    uiHandler.post(new Runnable() {
                        @Override public void run() {
                            if (gen == renderGeneration && onError != null) onError.run();
                        }
                    });
                    return;
                }
                uiHandler.post(new Runnable() {
                    @Override public void run() {
                        if (gen == renderGeneration && onReady != null) onReady.run();
                    }
                });
            }
        });
    }


    // Some copies on disk are AES-encrypted blobs masquerading as .pdf
    // (e.g. locked copies in Honour's " MyDocuments"): they do not start
    // with %PDF- and PdfRenderer rejects them, while a valid plaintext
    // copy with the same display name exists elsewhere (e.g. the original
    // WhatsApp document). When the requested file's header is not a real
    // PDF, look for a same-name valid copy through MediaStore and use it.
    private boolean hasPdfHeader(File f) {
        try {
            FileInputStream fis = new FileInputStream(f);
            byte[] h = new byte[5];
            int n = fis.read(h);
            fis.close();
            return n >= 5 && h[0] == '%' && h[1] == 'P' && h[2] == 'D' && h[3] == 'F' && h[4] == '-';
        } catch (Exception e) {
            return false;
        }
    }

    private File findValidPdfCopy(String displayName) {
        try {
            Uri base = MediaStore.Files.getContentUri("external");
            Cursor c = getContext().getContentResolver().query(base,
                    new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                    new String[]{displayName}, null);
            if (c == null) return null;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                Uri u = android.content.ContentUris.withAppendedId(base, id);
                InputStream in = null;
                try {
                    in = getContext().getContentResolver().openInputStream(u);
                    if (in == null) continue;
                    byte[] h = new byte[5];
                    int n = 0;
                    while (n < 5) { int r = in.read(h, n, 5 - n); if (r < 0) break; n += r; }
                    if (n >= 5 && h[0] == '%' && h[1] == 'P' && h[2] == 'D' && h[3] == 'F' && h[4] == '-') {
                        File dir = getContext().getCacheDir();
                        File out = new File(dir, "alt_" + System.currentTimeMillis() + ".pdf");
                        File[] old = dir.listFiles();
                        if (old != null) {
                            for (File f : old) {
                                if (f.getName().startsWith("alt_") && f.getName().endsWith(".pdf")) f.delete();
                            }
                        }
                        OutputStream os = new FileOutputStream(out);
                        try {
                            os.write(h, 0, n);
                            byte[] buf = new byte[65536];
                            int r;
                            while ((r = in.read(buf)) != -1) os.write(buf, 0, r);
                        } finally {
                            try { os.close(); } catch (Exception ignored) {}
                        }
                        c.close();
                        return out;
                    }
                    in.close();
                } catch (Exception ignored) {
                    try { if (in != null) in.close(); } catch (Exception ignored2) {}
                }
            }
            c.close();
        } catch (Exception ignored) {}
        return null;
    }

    // Resolve a filesystem path, file:// URI, or content:// URI (e.g. from
    // Honor Files or the SAF picker) to a readable local file. Content is
    // copied to a cache file because some providers hand out non-seekable
    // pipes that PdfRenderer cannot use directly.
    private File materializeInput(String path) throws Exception {
        if (path != null && path.startsWith("content://")) {
            InputStream in = getContext().getContentResolver().openInputStream(Uri.parse(path));
            if (in == null) throw new IOException("تعذر فتح محتوى الملف");
            File dir = getContext().getCacheDir();
            File out = new File(dir, "picked_" + System.currentTimeMillis() + ".pdf");
            File[] old = dir.listFiles();
            if (old != null) {
                for (File f : old) {
                    if (f.getName().startsWith("picked_") && f.getName().endsWith(".pdf")) f.delete();
                }
            }
            OutputStream os = new FileOutputStream(out);
            byte[] buf = new byte[8192];
            int n;
            try {
                while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
            } finally {
                try { in.close(); } catch (Exception ignored) {}
                try { os.close(); } catch (Exception ignored) {}
            }
            return out;
        }
        File plain = (path != null && path.startsWith("file://"))
                ? new File(Uri.parse(path).getPath()) : new File(path);
        if (!hasPdfHeader(plain)) {
            File alt = findValidPdfCopy(plain.getName());
            if (alt != null) return alt;
        }
        return plain;
    }

    public void closePdf() {
        pdfClosed = true;
        renderGeneration++;
        loadingPage = false;
        cancelAnimators();
        uiHandler.removeCallbacks(hiResRunnable);
        ExecutorService ex = renderExecutor;
        renderExecutor = null;
        if (ex != null) ex.shutdownNow();
        ExecutorService pex = prefetchExecutor;
        prefetchExecutor = null;
        if (pex != null) pex.shutdownNow();
        synchronized (pageCache) {
            for (Bitmap b : pageCache.values()) {
                if (b != null) b.recycle();
            }
            pageCache.clear();
        }
        synchronized (renderLock) {
            if (renderer != null) {
                try { renderer.close(); } catch (Exception ignored) {}
                renderer = null;
            }
            if (fileDescriptor != null) {
                try { fileDescriptor.close(); } catch (IOException ignored) {}
                fileDescriptor = null;
            }
        }
        if (pageBitmap != null) {
            pageBitmap.recycle();
            pageBitmap = null;
        }
        pageCount = 0;
        pagePointW = 0;
        fitScale = 0f;
        pendingTransitionDir = 0;
        transitionOffsetX = 0f;
        transitionAlpha = 255;
    }

    public int getPageCount() { return pageCount; }
    public int getCurrentPageIndex() { return pageIndex; }

    public boolean isAtFitZoom() {
        return fitScale > 0f && scale <= fitScale * 1.08f;
    }

    public boolean goToPage(int index) {
        if (pdfClosed || renderer == null) return false;
        if (index < 0 || index >= pageCount) return false;
        int old = pageIndex;
        pageIndex = index;
        pendingTransitionDir = (pageBitmap == null || index == old) ? 0 : (index > old ? 1 : -1);
        scheduleRender(BASE_RENDER_FACTOR, false);
        return true;
    }

    public boolean nextPage() {
        return goToPage(pageIndex + 1);
    }

    public boolean previousPage() {
        return goToPage(pageIndex - 1);
    }

    private void scheduleRender(float targetFactor, boolean preserveZoom) {
        if (pdfClosed || renderExecutor == null || renderer == null) return;
        // Prefetched neighbour page at base resolution: swap instantly.
        if (!preserveZoom && targetFactor <= BASE_RENDER_FACTOR * 1.05f) {
            Bitmap cachedBmp;
            synchronized (pageCache) { cachedBmp = pageCache.remove(pageIndex); }
            if (cachedBmp != null) {
                final Bitmap hitBmp = cachedBmp;
                final int targetIdx = pageIndex;
                renderGeneration++; // drop any in-flight stale renders
                loadingPage = false;
                uiHandler.post(new Runnable() {
                    @Override public void run() {
                        if (pdfClosed) { hitBmp.recycle(); return; }
                        Bitmap old = pageBitmap;
                        pageBitmap = hitBmp;
                        pagePointW = Math.max(1, Math.round(hitBmp.getWidth() / BASE_RENDER_FACTOR));
                        loadingPage = false;
                        applyFitInstant();
                        if (old != null && old != hitBmp) old.recycle();
                        updateMatrix();
                        invalidate();
                        int dir = pendingTransitionDir;
                        pendingTransitionDir = 0;
                        if (dir != 0) startPageTransition(dir);
                        schedulePrefetch(targetIdx);
                    }
                });
                return;
            }
        }
        final int gen = ++renderGeneration;
        final int idx = pageIndex;
        final float factor = targetFactor;
        final boolean preserve = preserveZoom;
        loadingPage = pageBitmap == null;
        try {
            renderExecutor.execute(new Runnable() {
                @Override public void run() { renderOnBg(gen, idx, factor, preserve); }
            });
        } catch (Exception ignored) {}
    }

    // Runs on the single background render thread. The finished bitmap is
    // swapped in on the UI thread; the previous page stays visible until
    // then, so page turns never flash or freeze the UI.
    private void renderOnBg(final int gen, final int idx, float targetFactor, final boolean preserveZoom) {
        Bitmap bmp = null;
        int pw = 0, ph = 0;
        synchronized (renderLock) {
            if (pdfClosed || gen != renderGeneration || renderer == null) return;
            PdfRenderer.Page pg = null;
            try {
                pg = renderer.openPage(idx);
                pw = Math.max(1, pg.getWidth());
                ph = Math.max(1, pg.getHeight());
                int renderW = Math.max(1, Math.round(pw * targetFactor));
                int renderH = Math.max(1, Math.round(ph * targetFactor));
                while (renderW > MAX_BITMAP_DIM || renderH > MAX_BITMAP_DIM
                        || (long) renderW * (long) renderH > MAX_BITMAP_PIXELS) {
                    renderW = Math.max(1, (int) (renderW * 0.85f));
                    renderH = Math.max(1, (int) (renderH * 0.85f));
                }
                bmp = Bitmap.createBitmap(renderW, renderH, Bitmap.Config.ARGB_8888);
                bmp.eraseColor(Color.WHITE);
                Matrix rm = new Matrix();
                rm.postScale((float) renderW / pw, (float) renderH / ph);
                pg.render(bmp, null, rm, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            } catch (Exception e) {
                if (bmp != null) { bmp.recycle(); bmp = null; }
            } finally {
                if (pg != null) { try { pg.close(); } catch (Exception ignored) {} }
            }
        }
        if (bmp == null) {
            if (gen == renderGeneration) loadingPage = false;
            return;
        }
        final Bitmap newBmp = bmp;
        final int npw = pw, nph = ph;
        uiHandler.post(new Runnable() {
            @Override public void run() {
                if (pdfClosed || gen != renderGeneration) { newBmp.recycle(); return; }
                Bitmap oldBmp = pageBitmap;
                float fracX = 0.5f, fracY = 0.5f, rel = 1f;
                if (preserveZoom && oldBmp != null && fitScale > 0f && scale > 0f && getWidth() > 0) {
                    rel = scale / fitScale;
                    fracX = (getWidth() / 2f - translateX) / (scale * oldBmp.getWidth());
                    fracY = (getHeight() / 2f - translateY) / (scale * oldBmp.getHeight());
                    if (fracX < 0f) fracX = 0f; if (fracX > 1f) fracX = 1f;
                    if (fracY < 0f) fracY = 0f; if (fracY > 1f) fracY = 1f;
                }
                pageBitmap = newBmp;
                pagePointW = npw;
                loadingPage = false;
                if (preserveZoom && oldBmp != null && getWidth() > 0) {
                    fitScale = calcFitScale();
                    float r = Math.max(MIN_REL_ZOOM, Math.min(MAX_REL_ZOOM, rel));
                    scale = fitScale * r;
                    translateX = getWidth() / 2f - fracX * newBmp.getWidth() * scale;
                    translateY = getHeight() / 2f - fracY * newBmp.getHeight() * scale;
                    clampPan();
                } else {
                    applyFitInstant();
                }
                if (oldBmp != null && oldBmp != newBmp) oldBmp.recycle();
                updateMatrix();
                invalidate();
                int dir = pendingTransitionDir;
                pendingTransitionDir = 0;
                if (dir != 0) startPageTransition(dir);
                if (!preserveZoom && targetFactor <= BASE_RENDER_FACTOR * 1.05f) {
                    schedulePrefetch(idx);
                }
            }
        });
    }

    // Render the pages next to the current one at base resolution on a
    // separate single thread (serialized with the main renderer through
    // renderLock), so the next hard render never waits behind prefetches.
    private void schedulePrefetch(final int centerIdx) {
        if (pdfClosed || renderer == null || pageCount <= 0) return;
        if (prefetchExecutor == null) {
            prefetchExecutor = Executors.newSingleThreadExecutor();
        }
        final ExecutorService ex = prefetchExecutor;
        final int gen = renderGeneration;
        int[] targets = new int[]{centerIdx - 1, centerIdx + 1};
        for (final int t : targets) {
            if (t < 0 || t >= pageCount) continue;
            synchronized (pageCache) {
                if (pageCache.containsKey(t)) continue;
            }
            try {
                ex.execute(new Runnable() {
                    @Override public void run() { prefetchPage(gen, t); }
                });
            } catch (Exception ignored) {}
        }
    }

    private void prefetchPage(int gen, int idx) {
        Bitmap bmp = null;
        synchronized (renderLock) {
            if (pdfClosed || gen != renderGeneration || renderer == null) return;
            PdfRenderer.Page pg = null;
            try {
                pg = renderer.openPage(idx);
                int pw = Math.max(1, pg.getWidth());
                int ph = Math.max(1, pg.getHeight());
                int renderW = Math.max(1, Math.round(pw * BASE_RENDER_FACTOR));
                int renderH = Math.max(1, Math.round(ph * BASE_RENDER_FACTOR));
                while (renderW > MAX_BITMAP_DIM || renderH > MAX_BITMAP_DIM
                        || (long) renderW * (long) renderH > MAX_BITMAP_PIXELS) {
                    renderW = Math.max(1, (int) (renderW * 0.85f));
                    renderH = Math.max(1, (int) (renderH * 0.85f));
                }
                bmp = Bitmap.createBitmap(renderW, renderH, Bitmap.Config.ARGB_8888);
                bmp.eraseColor(Color.WHITE);
                Matrix rm = new Matrix();
                rm.postScale((float) renderW / pw, (float) renderH / ph);
                pg.render(bmp, null, rm, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            } catch (Exception e) {
                if (bmp != null) { bmp.recycle(); bmp = null; }
            } finally {
                if (pg != null) { try { pg.close(); } catch (Exception ignored) {} }
            }
        }
        if (bmp == null) return;
        synchronized (pageCache) {
            if (pdfClosed || gen != renderGeneration || pageCache.containsKey(idx)) {
                bmp.recycle();
                return;
            }
            pageCache.put(idx, bmp);
        }
    }

    private float marginPx() {
        return 12f * getResources().getDisplayMetrics().density;
    }

    private float calcFitScale() {
        if (pageBitmap == null || getWidth() == 0 || getHeight() == 0) return 1.0f;
        float m = marginPx();
        float availW = Math.max(1f, getWidth() - 2f * m);
        float availH = Math.max(1f, getHeight() - 2f * m);
        return Math.min(availW / pageBitmap.getWidth(), availH / pageBitmap.getHeight());
    }

    private void applyFitInstant() {
        if (pageBitmap == null || getWidth() == 0) {
            scale = 1.0f;
            if (fitScale == 0f) fitScale = 1.0f;
            translateX = 0;
            translateY = 0;
            updateMatrix();
            return;
        }
        float m = marginPx();
        float availW = Math.max(1f, getWidth() - 2f * m);
        float availH = Math.max(1f, getHeight() - 2f * m);
        fitScale = Math.min(availW / pageBitmap.getWidth(), availH / pageBitmap.getHeight());
        scale = fitScale;
        translateX = m + (availW - pageBitmap.getWidth() * scale) / 2f;
        translateY = m + (availH - pageBitmap.getHeight() * scale) / 2f;
        updateMatrix();
    }

    /** Fit the page to the screen, animated when a page is already shown. */
    public void resetZoom() {
        if (pageBitmap == null || getWidth() == 0 || fitScale <= 0f) {
            applyFitInstant();
            return;
        }
        if (isAtFitZoom()) {
            applyFitInstant();
            invalidate();
            return;
        }
        animateZoomTo(fitScale, getWidth() / 2f, getHeight() / 2f);
    }

    public void zoomIn() {
        float target = fitScale > 0f ? scale * 1.5f : scale * 1.5f;
        animateZoomTo(target, getWidth() / 2f, getHeight() / 2f);
    }

    public void zoomOut() {
        float target = scale / 1.5f;
        animateZoomTo(target, getWidth() / 2f, getHeight() / 2f);
    }

    private float clampScale(float s) {
        if (fitScale > 0f) {
            return Math.max(fitScale * MIN_REL_ZOOM, Math.min(fitScale * MAX_REL_ZOOM, s));
        }
        return Math.max(0.05f, Math.min(8.0f, s));
    }

    private void animateZoomTo(float targetScale, float focusX, float focusY) {
        final float target = clampScale(targetScale);
        cancelZoomAnimator();
        uiHandler.removeCallbacks(hiResRunnable);
        if (pageBitmap == null || getWidth() == 0 || Math.abs(target - scale) < 0.0001f) {
            scale = target;
            clampPan();
            updateMatrix();
            invalidate();
            return;
        }
        final float startScale = scale;
        zoomAnimator = ValueAnimator.ofFloat(0f, 1f);
        zoomAnimator.setDuration(260);
        zoomAnimator.setInterpolator(new DecelerateInterpolator());
        zoomAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator anim) {
                float frac = (Float) anim.getAnimatedValue();
                float newScale = startScale + (target - startScale) * frac;
                if (scale > 0f && Math.abs(newScale - scale) > 0.00001f) {
                    float ratio = newScale / scale - 1f;
                    translateX -= (focusX - translateX) * ratio;
                    translateY -= (focusY - translateY) * ratio;
                }
                scale = clampScale(newScale);
                clampPan();
                updateMatrix();
                invalidate();
            }
        });
        zoomAnimator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) {
                zoomAnimator = null;
                scale = target;
                clampPan();
                updateMatrix();
                invalidate();
                scheduleHiResRender(140);
            }
            @Override public void onAnimationCancel(android.animation.Animator a) {
                zoomAnimator = null;
            }
        });
        zoomAnimator.start();
    }

    private void toggleZoomAt(float focusX, float focusY) {
        if (fitScale <= 0f || pageBitmap == null) return;
        if (isAtFitZoom()) {
            animateZoomTo(fitScale * 2.25f, focusX, focusY);
        } else {
            animateZoomTo(fitScale, focusX, focusY);
        }
    }

    private void scheduleHiResRender(long delayMs) {
        uiHandler.removeCallbacks(hiResRunnable);
        uiHandler.postDelayed(hiResRunnable, delayMs);
    }

    private void renderSharperIfNeeded() {
        if (pdfClosed || renderer == null || pageBitmap == null || scaling || pagePointW <= 0) return;
        if (getWidth() == 0 || fitScale <= 0f) return;
        float rel = scale / fitScale;
        float desired = BASE_RENDER_FACTOR * Math.max(1.0f, rel);
        float currentFactor = (float) pageBitmap.getWidth() / pagePointW;
        boolean needsSharper = desired > currentFactor * 1.2f;
        boolean needsLighter = rel <= 1.1f && currentFactor > BASE_RENDER_FACTOR * 1.4f;
        if (needsSharper || needsLighter) {
            scheduleRender(needsLighter ? BASE_RENDER_FACTOR : desired, true);
        }
    }

    private void startPageTransition(int direction) {
        cancelTransitionAnimator();
        float distPx = 110f * getResources().getDisplayMetrics().density;
        // Forward (next page in an RTL book) enters from the left.
        transitionOffsetX = -direction * distPx;
        transitionAlpha = 165;
        final float startOffset = transitionOffsetX;
        transitionAnimator = ValueAnimator.ofFloat(0f, 1f);
        transitionAnimator.setDuration(200);
        transitionAnimator.setInterpolator(new DecelerateInterpolator());
        transitionAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator anim) {
                float frac = (Float) anim.getAnimatedValue();
                transitionOffsetX = startOffset * (1f - frac);
                transitionAlpha = (int) (165 + 90 * frac);
                invalidate();
            }
        });
        transitionAnimator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) {
                transitionAnimator = null;
                transitionOffsetX = 0f;
                transitionAlpha = 255;
                invalidate();
            }
            @Override public void onAnimationCancel(android.animation.Animator a) {
                transitionAnimator = null;
                transitionOffsetX = 0f;
                transitionAlpha = 255;
            }
        });
        transitionAnimator.start();
    }

    private void cancelZoomAnimator() {
        if (zoomAnimator != null) {
            zoomAnimator.cancel();
            zoomAnimator = null;
        }
    }

    private void cancelTransitionAnimator() {
        if (transitionAnimator != null) {
            transitionAnimator.cancel();
            transitionAnimator = null;
        }
        transitionOffsetX = 0f;
        transitionAlpha = 255;
    }

    private void cancelAnimators() {
        cancelZoomAnimator();
        cancelTransitionAnimator();
    }

    private void updateMatrix() {
        matrix.reset();
        matrix.postScale(scale, scale);
        matrix.postTranslate(translateX, translateY);
    }

    private void clampPan() {
        if (pageBitmap == null) return;
        float scaledW = pageBitmap.getWidth() * scale;
        float scaledH = pageBitmap.getHeight() * scale;
        float m = marginPx();
        float availW = Math.max(1f, getWidth() - 2f * m);
        float availH = Math.max(1f, getHeight() - 2f * m);

        if (scaledW <= availW) {
            translateX = m + (availW - scaledW) / 2f;
        } else {
            if (translateX > m) translateX = m;
            if (translateX < m + availW - scaledW) translateX = m + availW - scaledW;
        }
        if (scaledH <= availH) {
            translateY = m + (availH - scaledH) / 2f;
        } else {
            if (translateY > m) translateY = m;
            if (translateY < m + availH - scaledH) translateY = m + availH - scaledH;
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (pageBitmap != null && oldw > 0 && oldh > 0 && (w != oldw || h != oldh)) {
            // Orientation/size change: keep the same relative zoom.
            float rel = fitScale > 0f ? scale / fitScale : 1.0f;
            fitScale = calcFitScale();
            scale = fitScale * Math.max(MIN_REL_ZOOM, Math.min(MAX_REL_ZOOM, rel));
            clampPan();
            updateMatrix();
        } else if (pageBitmap != null && oldw == 0) {
            applyFitInstant();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (pageBitmap == null) return;
        canvas.save();
        canvas.translate(transitionOffsetX, 0);
        canvas.concat(matrix);
        if (nightMode) {
            nightPaint.setAlpha(transitionAlpha);
            canvas.drawBitmap(pageBitmap, 0, 0, nightPaint);
            nightPaint.setAlpha(255);
        } else {
            dayPaint.setAlpha(transitionAlpha);
            canvas.drawBitmap(pageBitmap, 0, 0, dayPaint);
            dayPaint.setAlpha(255);
        }
        canvas.restore();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        scaleDetector.onTouchEvent(event);
        gestureDetector.onTouchEvent(event);

        int action = event.getActionMasked();
        float density = getResources().getDisplayMetrics().density;
        float slop = 6f * density;

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                cancelZoomAnimator();
                lastTouch.set(event.getX(), event.getY());
                isDragging = false;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                scaling = true;
                isDragging = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                break;
            case MotionEvent.ACTION_MOVE:
                if (event.getPointerCount() == 1 && !scaleDetector.isInProgress()) {
                    float dx = event.getX() - lastTouch.x;
                    float dy = event.getY() - lastTouch.y;
                    if (isDragging || Math.abs(dx) > slop || Math.abs(dy) > slop) {
                        isDragging = true;
                        translateX += dx;
                        translateY += dy;
                        clampPan();
                        updateMatrix();
                        invalidate();
                    }
                }
                lastTouch.set(event.getX(), event.getY());
                break;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerCount() == 2) {
                    // Re-anchor to the remaining finger to avoid a jump.
                    int lifted = event.getActionIndex();
                    int remaining = lifted == 0 ? 1 : 0;
                    if (remaining < event.getPointerCount()) {
                        lastTouch.set(event.getX(remaining), event.getY(remaining));
                    }
                    isDragging = false;
                }
                if (event.getPointerCount() <= 2) scaling = false;
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                scaling = false;
                isDragging = false;
                break;
        }
        return true;
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        closePdf();
    }

    private class ScaleListener extends ScaleGestureDetector.SimpleOnScaleGestureListener {
        private float prevFocusX = 0f;
        private float prevFocusY = 0f;
        private boolean hasPrevFocus = false;

        @Override
        public boolean onScaleBegin(ScaleGestureDetector detector) {
            scaling = true;
            cancelZoomAnimator();
            uiHandler.removeCallbacks(hiResRunnable);
            prevFocusX = detector.getFocusX();
            prevFocusY = detector.getFocusY();
            hasPrevFocus = true;
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            return true;
        }

        @Override
        public boolean onScale(ScaleGestureDetector detector) {
            float factor = detector.getScaleFactor();
            if (factor <= 0f || Float.isNaN(factor) || Float.isInfinite(factor)) return true;
            float focusX = detector.getFocusX();
            float focusY = detector.getFocusY();
            // Two-finger translation: when both fingers move together the
            // midpoint moves; follow it so the page tracks the fingers
            // while pinching instead of staying stuck until release.
            if (hasPrevFocus) {
                translateX += focusX - prevFocusX;
                translateY += focusY - prevFocusY;
            }
            prevFocusX = focusX;
            prevFocusY = focusY;
            hasPrevFocus = true;
            float newScale = clampScale(scale * factor);
            if (scale > 0f && Math.abs(newScale - scale) > 0.00001f) {
                float ratio = newScale / scale - 1f;
                translateX -= (focusX - translateX) * ratio;
                translateY -= (focusY - translateY) * ratio;
                scale = newScale;
            }
            clampPan();
            updateMatrix();
            invalidate();
            return true;
        }

        @Override
        public void onScaleEnd(ScaleGestureDetector detector) {
            scaling = false;
            hasPrevFocus = false;
            clampPan();
            updateMatrix();
            invalidate();
            scheduleHiResRender(220);
        }
    }

    private class GestureListener extends GestureDetector.SimpleOnGestureListener {
        // Confirmed single tap: fires only when it is not part of a double
        // tap, so double-tap zoom never also turns a page or toggles chrome.
        @Override
        public boolean onSingleTapConfirmed(MotionEvent e) {
            if (pageListener != null && !isDragging && !scaling) {
                float x = e.getX();
                float w = getWidth();
                if (x < w * 0.3f) {
                    if (isAtFitZoom()) pageListener.onTapLeft();
                } else if (x > w * 0.7f) {
                    if (isAtFitZoom()) pageListener.onTapRight();
                } else {
                    pageListener.onTapCenter();
                }
            }
            return true;
        }

        @Override
        public boolean onDoubleTap(MotionEvent e) {
            if (!scaling) toggleZoomAt(e.getX(), e.getY());
            return true;
        }

        @Override
        public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
            if (!isAtFitZoom()) return false; // drag pans while zoomed instead
            float density = getResources().getDisplayMetrics().density;
            float minDistance = 70f * density;
            float minVelocity = 250f * density;
            float dx = e2.getX() - e1.getX();
            float dy = e2.getY() - e1.getY();
            if (Math.abs(dx) > minDistance && Math.abs(velocityX) > minVelocity
                    && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                if (pageListener != null) {
                    // Matches the tap zones: swipe left = next, right = previous.
                    if (dx < 0) pageListener.onTapLeft();
                    else pageListener.onTapRight();
                }
                return true;
            }
            return false;
        }
    }
}
