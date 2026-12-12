package com.shiati.libraryvault;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.os.AsyncTask;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class DocViewerActivity extends Activity implements DocPageView.PageChangeListener {

    private DocPageView pdfView;                 // horizontal (single page) mode
    private ScrollView vertScroll;               // vertical continuous mode
    private HorizontalScrollView vertHScroll;    // allows horizontal panning when zoomed
    private LinearLayout vertContainer;
    private ImageView[] vertPages;
    private boolean verticalMode = false;
    private float vertZoom = 1.0f;

    private TextView pageInfo;
    private TextView pagePill;
    private TextView titleView;
    private LinearLayout toolbar;
    private LinearLayout bottomBar;
    private FrameLayout rootView;
    private View topSpacerView;
    private View bottomSpacerView;
    private int vertWindowStart = 0;
    private int vertWindowEnd = -1;
    private int vertSpacerTopH = 0;
    private boolean thumbsBuilt = false;
    private int lastThumbWindowCenter = -1000;
    private int lastHighlightedThumb = -1;
    private TextView modeBtn;
    private TextView nightBtn;
    private final List<TextView> chromeButtons = new ArrayList<>();
    private HorizontalScrollView thumbStrip;
    private LinearLayout thumbContainer;
    private boolean chromeVisible = true;
    private boolean nightMode = false;
    private String pdfPath;
    private String pdfName;
    private SharedPreferences prefs;

    private Map<Integer, Bitmap> thumbCache = new java.util.LinkedHashMap<Integer, Bitmap>() {
        @Override protected boolean removeEldestEntry(Map.Entry<Integer, Bitmap> eldest) {
            // Cap cached thumbnails (~90 pages): opening a huge book must
            // never accumulate hundreds of bitmaps in memory.
            return size() > 90;
        }
    };
    private DocModel thumbModel;

    // Vertical mode model (separate instance)
    private DocModel vertModel;
    private int vertPageCount = 0;
    private float[] vertAspect;
    private int vertWinW = 0, vertWinH = 0;
    private boolean[] vertLoaded;

    // Calm chrome: bars auto-hide while reading; a transient page pill
    // reports the position without occupying the screen.
    private final Handler chromeHandler = new Handler(Looper.getMainLooper());
    private final Runnable autoHideChrome = new Runnable() {
        @Override public void run() { if (chromeVisible) setChromeVisible(false); }
    };
    private final Runnable pillFade = new Runnable() {
        @Override public void run() {
            if (pagePill != null) {
                pagePill.animate().alpha(0f).setDuration(350).withEndAction(new Runnable() {
                    @Override public void run() {
                        if (pagePill != null) { pagePill.setVisibility(View.GONE); pagePill.setAlpha(1f); }
                    }
                }).start();
            }
        }
    };
    private long lastChromeResetAt = 0;
    private long lastBackHandledAt = 0;

    // Vertical-mode pinch zoom
    private ScaleGestureDetector vertScaleDetector;
    private GestureDetector vertGestureDetector;
    private boolean vertPinching = false;
    private float vertPinchStartZoom = 1.0f;
    // Content point under the fingers when a pinch begins. The zoom pivot
    // stays fixed on this point for the whole gesture (see onScaleBegin),
    // so the page follows the fingers instead of drifting/jumping.
    private float vertPinchAnchorX = 0f;
    private float vertPinchAnchorY = 0f;
    private int thumbGeneration = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("shiati_doc_prefs", MODE_PRIVATE);
        registerBackHandling();

        Intent intent = getIntent();
        String intentType = intent != null ? intent.getType() : null;
        if (intent != null) {
            pdfPath = intent.getStringExtra("pdf_path");
            pdfName = intent.getStringExtra("pdf_name");
            if (pdfPath == null) {
                Uri data = intent.getData();
                if (data != null) {
                    if ("content".equals(data.getScheme())) {
                        pdfPath = data.toString();
                        pdfName = queryDisplayName(data);
                        if (pdfName == null) pdfName = data.getLastPathSegment();
                    } else {
                        pdfPath = data.getPath();
                        pdfName = data.getLastPathSegment();
                    }
                }
            }
        }
        if (pdfName == null) pdfName = "مستند";
        // DOCX is rendered internally below; every other Office format is
        // handed to an external document processor (e.g. Honor Docs).
        boolean isDocx = ExternalOpener.isDocxPath(pdfPath)
            || "application/vnd.openxmlformats-officedocument.wordprocessingml.document".equals(intentType);
        if (pdfPath != null && !isDocx) {
            Uri uri = pdfPath.startsWith("content://") ? Uri.parse(pdfPath)
                : ExternalOpener.uriForFile(this, new File(pdfPath));
            String mime = (intentType != null && intentType.length() > 0) ? intentType
                : ExternalOpener.mimeForExtension(ExternalOpener.extensionOf(pdfPath));
            boolean opened = ExternalOpener.openWithExternalProcessor(this, uri, mime);
            if (!opened) Toast.makeText(this, "لا يوجد تطبيق مستندات لفتح هذا الملف", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        nightMode = prefs.getBoolean("night_" + pdfPath, false);
        verticalMode = prefs.getBoolean("vertical_" + pdfPath, false);

        FrameLayout root = new FrameLayout(this);
        rootView = root;
        root.setBackgroundColor(Color.WHITE);
        // Content fills the screen; the bars float transparently over it
        // instead of pushing the page around when they show/hide.
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        root.addView(content, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                int top = 0, bottom = 0;
                try {
                    top = insets.getInsets(android.view.WindowInsets.Type.statusBars()).top;
                    bottom = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom;
                } catch (Exception e) {
                    int r1 = getResources().getIdentifier("status_bar_height", "dimen", "android");
                    if (r1 > 0) top = getResources().getDimensionPixelSize(r1);
                }
                v.setPadding(0, top, 0, bottom);
                return insets;
            }
        });

        // Toolbar
        toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setBackgroundColor(Color.parseColor("#F2EDE1"));
        toolbar.setPadding(dp(6), dp(6), dp(6), dp(6));
        toolbar.setGravity(Gravity.CENTER_VERTICAL);

        addToolButton(toolbar, "‹ رجوع", new View.OnClickListener() {
            @Override public void onClick(View v) { handleBackPressed(); }
        });

        titleView = new TextView(this);
        titleView.setText(pdfName.length() > 30 ? pdfName.substring(0, 30) + "..." : pdfName);
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(13);
        titleView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        titleView.setGravity(Gravity.CENTER);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        titleView.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        toolbar.addView(titleView);

        modeBtn = addToolButton(toolbar, verticalMode ? "أفقي ↔" : "عمودي ↕", new View.OnClickListener() {
            @Override public void onClick(View v) { toggleMode(); }
        });
        nightBtn = addToolButton(toolbar, nightMode ? "☀️ نهاري" : "🌙 ليلي", new View.OnClickListener() {
            @Override public void onClick(View v) { toggleNightMode(); }
        });
        addToolButton(toolbar, "⊡", new View.OnClickListener() {
            @Override public void onClick(View v) { fitZoom(); }
        });
        addToolButton(toolbar, "☰ صفحات", new View.OnClickListener() {
            @Override public void onClick(View v) { toggleThumbStrip(); }
        });

        root.addView(toolbar);
        {
            FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.gravity = Gravity.TOP;
            tlp.setMargins(dp(8), dp(8), dp(8), 0);
            toolbar.setLayoutParams(tlp);
        }

        // Horizontal mode view
        pdfView = new DocPageView(this);
        pdfView.setPageChangeListener(this);
        pdfView.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        pdfView.setVisibility(verticalMode ? View.GONE : View.VISIBLE);
        pdfView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) pokeChromeIdle();
                return false;
            }
        });
        content.addView(pdfView);

        // Vertical continuous mode: HScroll > VScroll > pages
        vertHScroll = new HorizontalScrollView(this);
        vertHScroll.setFillViewport(true);
        vertScroll = new ScrollView(this);
        vertContainer = new LinearLayout(this);
        vertContainer.setOrientation(LinearLayout.VERTICAL);
        vertContainer.setBackgroundColor(Color.WHITE);
        vertScroll.addView(vertContainer);
        vertHScroll.addView(vertScroll);
        vertHScroll.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        vertHScroll.setVisibility(verticalMode ? View.VISIBLE : View.GONE);
        content.addView(vertHScroll);

        vertScroll.setOnScrollChangeListener(new View.OnScrollChangeListener() {
            @Override public void onScrollChange(View v, int x, int y, int ox, int oy) {
                updateVertCurrentPage();
            }
        });

        // Pinch-to-zoom and tap gestures in vertical mode. The listener only
        // observes (returns false) for ordinary scrolling; while a pinch is
        // in progress it consumes the stream so the ScrollView does not
        // fight the zoom. During the pinch the page column is scaled as a
        // graphics layer (instant), then re-rendered sharply on release.
        vertScaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                vertPinching = true;
                vertPinchStartZoom = vertZoom;
                if (vertScroll != null) vertScroll.requestDisallowInterceptTouchEvent(true);
                // Anchor once, in container (content) coordinates. Event
                // coordinates are local to vertScroll, so the content point
                // under the fingers is focus + vertScroll's own scroll.
                // vertHScroll's scroll must NOT be added: it only shifts
                // vertScroll on screen, and was double-counted before.
                if (vertContainer != null && vertScroll != null) {
                    vertPinchAnchorX = detector.getFocusX() + vertScroll.getScrollX();
                    vertPinchAnchorY = detector.getFocusY() + vertScroll.getScrollY();
                    vertContainer.setPivotX(vertPinchAnchorX);
                    vertContainer.setPivotY(vertPinchAnchorY);
                }
                return true;
            }
            @Override public boolean onScale(ScaleGestureDetector detector) {
                if (vertContainer == null) return true;
                float f = detector.getScaleFactor();
                if (f <= 0f || Float.isNaN(f) || Float.isInfinite(f)) return true;
                float cur = vertContainer.getScaleX();
                float desired = Math.max(0.5f, Math.min(4.0f, vertPinchStartZoom * cur * f));
                float eff = desired / Math.max(0.0001f, vertPinchStartZoom * cur);
                if (Math.abs(eff - 1f) > 0.0001f) {
                    // Pivot stays on the anchor captured in onScaleBegin;
                    // moving it every event made the column drift sideways
                    // and jump at the end of the pinch.
                    vertContainer.setScaleX(cur * eff);
                    vertContainer.setScaleY(cur * eff);
                }
                return true;
            }
            @Override public void onScaleEnd(ScaleGestureDetector detector) {
                vertPinching = false;
                if (vertContainer != null) {
                    float nz = Math.max(0.5f, Math.min(4.0f, vertPinchStartZoom * vertContainer.getScaleX()));
                    vertContainer.setScaleX(1f);
                    vertContainer.setScaleY(1f);
                    commitVerticalZoom(nz);
                }
            }
        });
        vertGestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                toggleChrome();
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                toggleVertDoubleTapZoom();
                return true;
            }
        });
        vertScroll.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) pokeChromeIdle();
                if (event.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN
                        && event.getPointerCount() >= 2) {
                    // Second finger down: stop the horizontal/vertical
                    // scroll parents from intercepting this gesture as a
                    // scroll. This must happen now, on POINTER_DOWN, not
                    // only in onScaleBegin (which fires on a later MOVE,
                    // after a parent may already have stolen the stream).
                    vertScroll.requestDisallowInterceptTouchEvent(true);
                }
                if (vertScaleDetector != null) vertScaleDetector.onTouchEvent(event);
                if (vertGestureDetector != null) vertGestureDetector.onTouchEvent(event);
                return vertPinching;
            }
        });

        // Thumbnail strip (hidden by default)
        thumbStrip = new HorizontalScrollView(this);
        thumbStrip.setBackgroundColor(Color.parseColor("#E3DCCB"));
        thumbStrip.setVisibility(View.GONE);
        thumbContainer = new LinearLayout(this);
        thumbContainer.setOrientation(LinearLayout.HORIZONTAL);
        thumbContainer.setPadding(8, 8, 8, 8);
        thumbStrip.addView(thumbContainer);
        thumbStrip.setLayoutParams(new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(118)));
        {
            FrameLayout.LayoutParams slp = (FrameLayout.LayoutParams) thumbStrip.getLayoutParams();
            slp.gravity = Gravity.BOTTOM;
            slp.setMargins(dp(8), 0, dp(8), dp(72));
        }
        root.addView(thumbStrip);

        // Bottom bar
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setBackgroundColor(Color.parseColor("#F2EDE1"));
        bottomBar.setPadding(dp(6), dp(6), dp(6), dp(6));
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);

        addBarButton(bottomBar, "السابق", new View.OnClickListener() {
            @Override public void onClick(View v) { previousPage(); }
        });

        pageInfo = new TextView(this);
        pageInfo.setTextColor(Color.WHITE);
        pageInfo.setGravity(Gravity.CENTER);
        pageInfo.setTextSize(14);
        pageInfo.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        pageInfo.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bottomBar.addView(pageInfo);

        addBarButton(bottomBar, "التالي", new View.OnClickListener() {
            @Override public void onClick(View v) { nextPage(); }
        });
        addBarButton(bottomBar, "−", new View.OnClickListener() {
            @Override public void onClick(View v) { zoomOut(); }
        });
        addBarButton(bottomBar, "+", new View.OnClickListener() {
            @Override public void onClick(View v) { zoomIn(); }
        });
        addBarButton(bottomBar, "صفحة...", new View.OnClickListener() {
            @Override public void onClick(View v) { showGoToPage(); }
        });

        root.addView(bottomBar);
        {
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.gravity = Gravity.BOTTOM;
            blp.setMargins(dp(8), 0, dp(8), dp(8));
            bottomBar.setLayoutParams(blp);
        }

        // Transient page pill: shows the position briefly while the bars
        // are hidden, then fades away so reading stays undisturbed.
        pagePill = new TextView(this);
        pagePill.setTextColor(Color.parseColor("#F5F1E6"));
        pagePill.setTextSize(12);
        pagePill.setGravity(Gravity.CENTER);
        pagePill.setPadding(dp(16), dp(7), dp(16), dp(7));
        pagePill.setBackground(makePillBg());
        pagePill.setVisibility(View.GONE);
        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        pillLp.setMargins(0, dp(6), 0, dp(20));
        pagePill.setLayoutParams(pillLp);
        root.addView(pagePill);
        root.bringChildToFront(toolbar);
        root.bringChildToFront(bottomBar);
        root.bringChildToFront(pagePill);
        thumbStrip.post(new Runnable() {
            @Override public void run() {
                thumbStrip.setOnScrollChangeListener(new View.OnScrollChangeListener() {
                    @Override public void onScrollChange(View v, int x, int y, int ox, int oy) {
                        if (!thumbsBuilt || thumbContainer.getChildCount() == 0) return;
                        int cellW = Math.max(1, thumbContainer.getChildAt(0).getWidth());
                        int center = (x + thumbStrip.getWidth() / 2) / cellW;
                        renderThumbWindow(center);
                    }
                });
            }
        });

        applyChromeTheme();
        setContentView(root);

        if (pdfPath != null) {
            pdfView.setNightMode(nightMode);
            pdfView.post(new Runnable() {
                @Override public void run() {
                    vertWinW = pdfView.getWidth();
                    vertWinH = pdfView.getHeight();
                    final int saved = prefs.getInt("page_" + pdfPath, 0);
                    // Open + first render on a background thread (large-book safe)
                    pdfView.openPdfAsync(pdfPath, saved, new Runnable() {
                        @Override public void run() {
                            if (verticalMode) setupVertical(saved);
                            updatePageInfo();
                            scheduleChromeAutoHide();
                        }
                    }, new Runnable() {
                        @Override public void run() { openExternalFallback(); }
                    });
                }
            });
            buildThumbnails();
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable makeButtonBg() {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(14));
        g.setColor(nightMode ? Color.argb(205, 40, 40, 40) : Color.argb(205, 255, 255, 255));
        g.setStroke(dp(1), nightMode ? Color.argb(120, 255, 255, 255) : Color.argb(120, 120, 125, 110));
        return g;
    }

    private GradientDrawable makeBarBg() {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(18));
        g.setColor(nightMode ? Color.argb(178, 16, 16, 16) : Color.argb(178, 242, 237, 225));
        g.setStroke(dp(1), nightMode ? Color.argb(90, 255, 255, 255) : Color.argb(90, 90, 95, 80));
        return g;
    }

    private GradientDrawable makePillBg() {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(16));
        g.setColor(Color.argb(205, 24, 28, 24));
        return g;
    }

    /** Soft, low-glare colours for the reader chrome and background. */
    private void applyChromeTheme() {
        int ink = nightMode ? Color.parseColor("#EDE6D6") : Color.parseColor("#2F3B33");
        int backdrop = nightMode ? Color.parseColor("#171410") : Color.WHITE;
        if (toolbar != null) toolbar.setBackground(makeBarBg());
        if (bottomBar != null) bottomBar.setBackground(makeBarBg());
        if (rootView != null) rootView.setBackgroundColor(backdrop);
        if (vertContainer != null) vertContainer.setBackgroundColor(backdrop);
        if (thumbStrip != null) thumbStrip.setBackground(makeBarBg());
        if (titleView != null) titleView.setTextColor(ink);
        if (pageInfo != null) pageInfo.setTextColor(ink);
        for (TextView b : chromeButtons) {
            b.setTextColor(ink);
            b.setBackground(makeButtonBg());
        }
        if (pagePill != null) pagePill.setBackground(makePillBg());
        if (thumbContainer != null) {
            int label = nightMode ? Color.parseColor("#BDBDBD") : Color.parseColor("#5A6357");
            for (int i = 0; i < thumbContainer.getChildCount(); i++) {
                View cell = thumbContainer.getChildAt(i);
                if (cell instanceof LinearLayout && ((LinearLayout) cell).getChildCount() > 1) {
                    View lbl = ((LinearLayout) cell).getChildAt(1);
                    if (lbl instanceof TextView) ((TextView) lbl).setTextColor(label);
                }
            }
        }
    }

    private void setPageText(String s) {
        if (pageInfo != null) pageInfo.setText(s);
        if (pagePill != null) pagePill.setText(s);
    }

    private TextView addToolButton(LinearLayout parent, String text, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.parseColor("#2F3B33"));
        b.setTextSize(12);
        b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        b.setPadding(dp(11), dp(9), dp(11), dp(9));
        b.setBackground(makeButtonBg());
        b.setGravity(Gravity.CENTER);
        b.setMinWidth(0);
        b.setMinHeight(dp(44));
        b.setOnClickListener(l);
        chromeButtons.add(b);
        parent.addView(b);
        return b;
    }

    private void addBarButton(LinearLayout parent, String text, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.parseColor("#2F3B33"));
        b.setTextSize(13);
        b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        b.setBackground(makeButtonBg());
        b.setGravity(Gravity.CENTER);
        b.setMinWidth(0);
        b.setMinHeight(dp(44));
        b.setOnClickListener(l);
        chromeButtons.add(b);
        parent.addView(b);
    }

    // ---------- Mode switching ----------
    private void toggleMode() {
        int cur = getCurrentPage();
        verticalMode = !verticalMode;
        prefs.edit().putBoolean("vertical_" + pdfPath, verticalMode).apply();
        modeBtn.setText(verticalMode ? "أفقي ↔" : "عمودي ↕");

        if (verticalMode) {
            pdfView.setVisibility(View.GONE);
            vertHScroll.setVisibility(View.VISIBLE);
            if (vertPages == null) setupVertical(cur);
            else {
                updateVertPageWidths();
                loadVertWindow(cur);
                scrollVertToPage(cur);
                updatePageInfo();
            }
        } else {
            vertHScroll.setVisibility(View.GONE);
            pdfView.setVisibility(View.VISIBLE);
            pdfView.post(new Runnable() {
                @Override public void run() {
                    pdfView.goToPage(cur);
                    pdfView.resetZoom();
                    updatePageInfo();
                }
            });
        }
        pokeChromeIdle();
    }

    private String queryDisplayName(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {}
        try { if (c != null) c.close(); } catch (Exception ignored) {}
        return null;
    }

    private void openExternalFallback() {
        Uri uri = pdfPath != null && pdfPath.startsWith("content://") ? Uri.parse(pdfPath)
            : (pdfPath != null ? ExternalOpener.uriForFile(this, new File(pdfPath)) : null);
        boolean opened = uri != null && ExternalOpener.openWithExternalProcessor(
            this, uri, ExternalOpener.mimeForExtension(ExternalOpener.extensionOf(pdfName)));
        if (!opened) Toast.makeText(this, "خطأ في فتح الملف", Toast.LENGTH_LONG).show();
        finish();
    }

    private void setupVertical(int startPage) {
        vertContainer.removeAllViews();
        vertModel = null;
        try {
            vertModel = DocModel.load(this, pdfPath);
        } catch (Exception e) {
            openExternalFallback();
            return;
        }
        vertPageCount = vertModel.getPageCount();
        vertPages = new ImageView[vertPageCount];
        vertLoaded = new boolean[vertPageCount];
        vertAspect = new float[vertPageCount];
        java.util.Arrays.fill(vertAspect, DocModel.ASPECT);
        if (startPage < 0) startPage = 0;
        if (vertPageCount > 0 && startPage >= vertPageCount) startPage = vertPageCount - 1;
        final int startFinal = startPage;

        // Create the page views once, but only a window of ~41 of them is
        // attached to the container at any time (see buildVerticalWindow).
        // Attaching every page of a 100MB+ book made vertical mode crawl.
        int screenW = vertWinW > 0 ? vertWinW : getResources().getDisplayMetrics().widthPixels;
        for (int i = 0; i < vertPageCount; i++) {
            ImageView iv = new ImageView(this);
            iv.setBackgroundColor(nightMode ? Color.parseColor("#1C1C1C") : Color.parseColor("#DDD6C2"));
            iv.setScaleType(ImageView.ScaleType.FIT_XY);
            iv.setTag(i);
            int pw = (int) (screenW * vertZoom);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(pw, (int) (pw * vertAspect[i]));
            lp.setMargins(0, 0, 0, dp(10));
            iv.setLayoutParams(lp);
            vertPages[i] = iv;
        }
        buildVerticalWindow(startFinal);
        updateVertPageWidths();
        loadVertWindow(startFinal);
        vertScroll.post(new Runnable() {
            @Override public void run() { scrollVertToPage(startFinal); }
        });
    }

    private int vertPageWidthPx() {
        int screenW = vertWinW > 0 ? vertWinW : getResources().getDisplayMetrics().widthPixels;
        return Math.max(1, (int) (screenW * vertZoom));
    }

    private int vertEstHeight(int i) {
        float a = (vertAspect != null && i < vertAspect.length && vertAspect[i] > 0) ? vertAspect[i] : 1.3f;
        return Math.max(1, (int) (vertPageWidthPx() * a));
    }

    private int vertEstStep(int i) {
        return vertEstHeight(i) + dp(10);
    }

    private int vertTopForPage(int page) {
        int sum = 0;
        int lim = Math.max(0, Math.min(page, vertPageCount));
        for (int i = 0; i < lim; i++) sum += vertEstStep(i);
        return sum;
    }

    private int vertPageAtY(int y) {
        if (vertPageCount <= 0) return 0;
        int pos = 0;
        for (int i = 0; i < vertPageCount; i++) {
            int step = vertEstStep(i);
            if (y < pos + step) return i;
            pos += step;
        }
        return vertPageCount - 1;
    }

    /**
     * Attach only a window of pages (±20) plus top/bottom spacer views
     * whose heights stand in for the pages outside the window. Global
     * page positions are unchanged by window shifts (spacer + window
     * offsets always sum to the same cumulative height), so scrolling
     * and flinging stay seamless while the view tree stays tiny.
     */
    private void buildVerticalWindow(int center) {
        if (vertPages == null || vertPageCount <= 0) return;
        if (center < 0) center = 0;
        if (center >= vertPageCount) center = vertPageCount - 1;
        int lo = Math.max(0, center - 20);
        int hi = Math.min(vertPageCount - 1, center + 20);
        int pw = vertPageWidthPx();
        if (topSpacerView == null) {
            topSpacerView = new View(this);
            bottomSpacerView = new View(this);
        }
        vertContainer.removeAllViews();
        vertSpacerTopH = 0;
        for (int i = 0; i < lo; i++) vertSpacerTopH += vertEstStep(i);
        topSpacerView.setLayoutParams(new LinearLayout.LayoutParams(pw, vertSpacerTopH));
        vertContainer.addView(topSpacerView);
        for (int i = lo; i <= hi; i++) {
            ImageView iv = vertPages[i];
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(pw, vertEstHeight(i));
            lp.setMargins(0, 0, 0, dp(10));
            iv.setLayoutParams(lp);
            vertContainer.addView(iv);
        }
        vertWindowStart = lo;
        vertWindowEnd = hi;
        int bottomH = 0;
        for (int i = hi + 1; i < vertPageCount; i++) bottomH += vertEstStep(i);
        bottomSpacerView.setLayoutParams(new LinearLayout.LayoutParams(pw, bottomH));
        vertContainer.addView(bottomSpacerView);
    }

    private void ensureVertWindowContains(int page) {
        if (vertPages == null) return;
        if (page < vertWindowStart || page > vertWindowEnd) buildVerticalWindow(page);
    }

    private void updateVertPageWidths() {
        if (vertPages == null || vertPageCount <= 0) return;
        int pw = vertPageWidthPx();
        int lo = Math.max(0, vertWindowStart);
        int hi = Math.min(vertPageCount - 1, vertWindowEnd);
        for (int i = lo; i <= hi; i++) {
            ViewGroup.LayoutParams lp = vertPages[i].getLayoutParams();
            if (lp == null) continue;
            lp.width = pw;
            android.graphics.drawable.Drawable d = vertPages[i].getDrawable();
            if (d != null && d.getIntrinsicWidth() > 0) {
                lp.height = (int) (pw * ((float) d.getIntrinsicHeight() / d.getIntrinsicWidth()));
            } else if (vertAspect != null && i < vertAspect.length && vertAspect[i] > 0) {
                lp.height = (int) (pw * vertAspect[i]);
            }
            vertPages[i].setLayoutParams(lp);
        }
        if (topSpacerView != null && bottomSpacerView != null) {
            int topH = 0;
            for (int i = 0; i < lo; i++) topH += vertEstStep(i);
            vertSpacerTopH = topH;
            topSpacerView.setLayoutParams(new LinearLayout.LayoutParams(pw, topH));
            int bottomH = 0;
            for (int i = hi + 1; i < vertPageCount; i++) bottomH += vertEstStep(i);
            bottomSpacerView.setLayoutParams(new LinearLayout.LayoutParams(pw, bottomH));
        }
    }

    private void scrollVertToPage(int page) {
        if (vertPages == null || page < 0 || page >= vertPageCount) return;
        ensureVertWindowContains(page);
        final int y = vertTopForPage(page);
        vertScroll.post(new Runnable() {
            @Override public void run() {
                vertScroll.scrollTo(0, y);
                updatePageInfo();
            }
        });
    }

    private void smoothScrollVertToPage(int page) {
        if (vertPages == null || page < 0 || page >= vertPageCount) return;
        ensureVertWindowContains(page);
        loadVertWindow(page);
        final int y = vertTopForPage(page);
        vertScroll.post(new Runnable() {
            @Override public void run() {
                vertScroll.smoothScrollTo(0, y);
                updatePageInfo();
            }
        });
    }

    private Bitmap renderVertPage(int idx) {
        if (vertModel == null) return null;
        try {
            int screenW = vertWinW > 0 ? vertWinW : getResources().getDisplayMetrics().widthPixels;
            int pw = Math.min((int) (screenW * vertZoom), 1800);
            int ph = Math.max(1, (int) (pw * DocModel.ASPECT));
            Bitmap bmp = vertModel.renderPageBitmap(idx, pw, ph);
            if (nightMode) { Bitmap inv = invertBitmap(bmp); bmp.recycle(); bmp = inv; }
            return bmp;
        } catch (Exception e) {
            return null;
        }
    }

    /** Render only the pages around {@code center} (window of ±3). */
    private void loadVertWindow(int center) {
        if (vertPages == null || vertLoaded == null || vertPageCount == 0) return;
        int lo = Math.max(0, center - 3);
        int hi = Math.min(vertPageCount - 1, center + 3);
        for (int i = lo; i <= hi; i++) {
            if (!vertLoaded[i]) {
                final int pi = i;
                new Thread(new Runnable() {
                    @Override public void run() { loadVertPage(pi); }
                }).start();
            }
        }
    }

    private synchronized void loadVertPage(final int idx) {
        if (vertLoaded == null || idx < 0 || idx >= vertLoaded.length || vertLoaded[idx]) return;
        if (idx < vertWindowStart || idx > vertWindowEnd) return;
        vertLoaded[idx] = true;
        final Bitmap bmp = renderVertPage(idx);
        if (bmp == null) return;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (vertPages != null && idx < vertPages.length) {
                    if (vertAspect != null && bmp.getWidth() > 0) {
                        vertAspect[idx] = (float) bmp.getHeight() / bmp.getWidth();
                    }
                    vertPages[idx].setImageBitmap(bmp);
                    updateVertPageWidths();
                }
            }
        });
    }

    private void updateVertCurrentPage() {
        if (!verticalMode || vertPages == null) return;
        int centerY = vertScroll.getScrollY() + vertScroll.getHeight() / 2;
        int cur = vertPageAtY(centerY);
        if (cur < vertWindowStart + 6 || cur > vertWindowEnd - 6) {
            buildVerticalWindow(cur);
            updateVertPageWidths();
        }
        loadVertWindow(cur);
        setPageText("صفحة " + (cur + 1) + " من " + vertPageCount);
        highlightThumb(cur);
        pokeChromeIdle();
    }

    private int getCurrentPage() {
        if (verticalMode) {
            if (vertPages == null) return pdfView.getCurrentPageIndex();
            int centerY = vertScroll.getScrollY() + vertScroll.getHeight() / 2;
            return vertPageAtY(centerY);
        }
        return pdfView.getCurrentPageIndex();
    }

    private int getTotalPages() {
        return verticalMode && vertPageCount > 0 ? vertPageCount : pdfView.getPageCount();
    }

    private void updatePageInfo() {
        int cur, tot;
        if (verticalMode) {
            cur = getCurrentPage() + 1;
            tot = vertPageCount;
        } else {
            cur = pdfView.getCurrentPageIndex() + 1;
            tot = pdfView.getPageCount();
        }
        setPageText("صفحة " + cur + " من " + tot);
        highlightThumb(cur - 1);
    }

    private void nextPage() {
        if (verticalMode) {
            int cur = getCurrentPage();
            if (cur < vertPageCount - 1) smoothScrollVertToPage(cur + 1);
        } else {
            if (pdfView.nextPage()) updatePageInfo();
        }
        pokeChromeIdle();
    }

    private void previousPage() {
        if (verticalMode) {
            int cur = getCurrentPage();
            if (cur > 0) smoothScrollVertToPage(cur - 1);
        } else {
            if (pdfView.previousPage()) updatePageInfo();
        }
        pokeChromeIdle();
    }

    private void zoomIn() {
        if (verticalMode) {
            commitVerticalZoom(vertZoom * 1.4f);
        } else {
            pdfView.zoomIn();
        }
        pokeChromeIdle();
    }

    private void zoomOut() {
        if (verticalMode) {
            commitVerticalZoom(vertZoom / 1.4f);
        } else {
            pdfView.zoomOut();
        }
        pokeChromeIdle();
    }

    private void fitZoom() {
        if (verticalMode) {
            commitVerticalZoom(1.0f);
        } else {
            pdfView.resetZoom();
        }
        pokeChromeIdle();
    }

    private void toggleVertDoubleTapZoom() {
        if (!verticalMode) return;
        commitVerticalZoom(vertZoom < 1.5f ? 2.0f : 1.0f);
        pokeChromeIdle();
    }

    /**
     * Apply a new vertical zoom level: keeps the page under the centre of
     * the viewport anchored, then re-renders the nearby window sharply
     * at the new resolution.
     */
    private void commitVerticalZoom(float newZoomRaw) {
        float newZoom = Math.max(0.5f, Math.min(4.0f, newZoomRaw));
        if (vertPages == null || vertPages.length == 0) { vertZoom = newZoom; return; }
        if (Math.abs(newZoom - vertZoom) < 0.01f && vertContainer.getScaleX() == 1f) return;
        int cur = getCurrentPage();
        float oldZoom = vertZoom;
        ensureVertWindowContains(cur);
        int pageTop = vertTopForPage(cur);
        int pageH = Math.max(1, vertEstHeight(cur));
        int centerY = vertScroll.getScrollY() + vertScroll.getHeight() / 2;
        float fracY = (centerY - pageTop) / (float) pageH;
        if (fracY < 0f) fracY = 0f;
        if (fracY > 1f) fracY = 1f;
        final float frac = fracY;
        final int anchor = cur;
        final int scaledScrollX = oldZoom > 0f ? (int) (vertHScroll.getScrollX() * (newZoom / oldZoom)) : 0;
        vertZoom = newZoom;
        vertContainer.setScaleX(1f);
        vertContainer.setScaleY(1f);
        for (int i = 0; i < vertPages.length; i++) {
            if (vertLoaded[i]) {
                vertLoaded[i] = false;
                vertPages[i].setImageBitmap(null);
            }
        }
        updateVertPageWidths();
        loadVertWindow(cur);
        vertScroll.post(new Runnable() {
            @Override public void run() {
                if (anchor >= vertPages.length) return;
                int targetY = vertTopForPage(anchor) + (int) (frac * Math.max(1, vertEstHeight(anchor))) - vertScroll.getHeight() / 2;
                if (targetY < 0) targetY = 0;
                vertHScroll.scrollTo(scaledScrollX, 0);
                vertScroll.scrollTo(0, targetY);
                updatePageInfo();
            }
        });
    }

    @Override public void onTapLeft() { nextPage(); }
    @Override public void onTapRight() { previousPage(); }
    @Override public void onTapCenter() { toggleChrome(); }

    private void toggleChrome() {
        setChromeVisible(!chromeVisible);
    }

    private void scheduleChromeAutoHide() {
        chromeHandler.removeCallbacks(autoHideChrome);
        chromeHandler.postDelayed(autoHideChrome, 2600);
    }

    private void pokeChromeIdle() {
        if (!chromeVisible) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastChromeResetAt < 1000) return;
        lastChromeResetAt = now;
        scheduleChromeAutoHide();
    }

    private void showPagePillTransient() {
        if (pagePill == null) return;
        chromeHandler.removeCallbacks(pillFade);
        pagePill.animate().cancel();
        pagePill.setAlpha(1f);
        pagePill.setVisibility(View.VISIBLE);
        chromeHandler.postDelayed(pillFade, 1800);
    }

    private void hideSystemBars() {
        boolean handled = false;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    c.hide(WindowInsets.Type.systemBars());
                    handled = true;
                }
            }
        } catch (Exception ignored) {}
        if (!handled) getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
    }

    private void showSystemBars() {
        boolean handled = false;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    c.show(WindowInsets.Type.systemBars());
                    handled = true;
                }
            }
        } catch (Exception ignored) {}
        if (!handled) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
    }

    private void setChromeVisible(boolean visible) {
        chromeVisible = visible;
        chromeHandler.removeCallbacks(autoHideChrome);
        if (visible) {
            // Cancel any fade-out in progress and restore full opacity.
            toolbar.animate().cancel();
            bottomBar.animate().cancel();
            toolbar.setAlpha(1f);
            bottomBar.setAlpha(1f);
            toolbar.setVisibility(View.VISIBLE);
            bottomBar.setVisibility(View.VISIBLE);
            showSystemBars();
            scheduleChromeAutoHide();
            if (pagePill != null) {
                chromeHandler.removeCallbacks(pillFade);
                pagePill.animate().cancel();
                pagePill.setAlpha(1f);
                pagePill.setVisibility(View.GONE);
            }
        } else {
            if (thumbStrip != null) thumbStrip.setVisibility(View.GONE);
            hideSystemBars();
            showPagePillTransient();
            // Fade out calmly instead of vanishing abruptly in front of
            // the reader; alpha is reset when the fade completes (or by
            // the show-branch above if the bars return mid-fade).
            toolbar.animate().alpha(0f).setDuration(220).withEndAction(new Runnable() {
                @Override public void run() {
                    toolbar.setVisibility(View.GONE);
                    toolbar.setAlpha(1f);
                }
            }).start();
            bottomBar.animate().alpha(0f).setDuration(220).withEndAction(new Runnable() {
                @Override public void run() {
                    bottomBar.setVisibility(View.GONE);
                    bottomBar.setAlpha(1f);
                }
            }).start();
        }
    }

    // ---- Phone back button / gesture ----
    // Registered through the framework OnBackInvokedDispatcher (API 33+) so
    // it also works with predictive back on Android 16 (where the legacy
    // onBackPressed() override is bypassed); onBackPressed below covers
    // older releases. Back first closes the page-strip layer if it is open,
    // otherwise it saves the reading position and returns to the book list
    // (or exits the app when the PDF was opened from another app).
    private android.window.OnBackInvokedCallback backInvokedCallback;

    private void registerBackHandling() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                backInvokedCallback = new android.window.OnBackInvokedCallback() {
                    @Override public void onBackInvoked() { handleBackPressed(); }
                };
                // PRIORITY_OVERLAY: the framework invokes higher-priority
                // callbacks first, so the phone back button/gesture always
                // reaches handleBackPressed() (close the page strip, or
                // save position and return to the library list) instead
                // of any lower-priority default handling.
                getWindow().getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, backInvokedCallback);
            } catch (Exception ignored) {}
        }
    }

    private void unregisterBackHandling() {
        if (Build.VERSION.SDK_INT >= 33 && backInvokedCallback != null) {
            try {
                getWindow().getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backInvokedCallback);
            } catch (Exception ignored) {}
            backInvokedCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        handleBackPressed();
    }

    private void handleBackPressed() {
        long now = SystemClock.uptimeMillis();
        if (now - lastBackHandledAt < 400) return;
        lastBackHandledAt = now;
        if (thumbStrip != null && thumbStrip.getVisibility() == View.VISIBLE) {
            thumbStrip.setVisibility(View.GONE);
            scheduleChromeAutoHide();
            return;
        }
        savePosition();
        finish();
    }

    private void toggleNightMode() {
        nightMode = !nightMode;
        pdfView.setNightMode(nightMode);
        prefs.edit().putBoolean("night_" + pdfPath, nightMode).apply();
        if (nightBtn != null) nightBtn.setText(nightMode ? "☀️ نهاري" : "🌙 ليلي");
        applyChromeTheme();
        // In vertical mode, reload visible pages with new colors (no recreate:
        // the reading position and scroll state are preserved).
        if (verticalMode && vertPages != null) {
            int cur = getCurrentPage();
            for (int i = 0; i < vertPages.length; i++) {
                vertPages[i].setImageBitmap(null);
                vertPages[i].setBackgroundColor(nightMode ? Color.parseColor("#1C1C1C") : Color.parseColor("#DDD6C2"));
                if (vertLoaded != null) vertLoaded[i] = false;
            }
            loadVertWindow(cur);
        }
        rebuildThumbnailsForNightToggle();
        pokeChromeIdle();
    }

    private void toggleThumbStrip() {
        if (thumbStrip.getVisibility() == View.VISIBLE) {
            thumbStrip.setVisibility(View.GONE);
        } else {
            if (!ensureThumbsBuilt()) return;
            thumbStrip.setVisibility(View.VISIBLE);
            lastThumbWindowCenter = -1000;
            renderThumbWindow(getCurrentPage());
            scrollThumbToCurrent();
            pokeChromeIdle();
        }
    }

    private void savePosition() {
        if (pdfPath != null) {
            prefs.edit().putInt("page_" + pdfPath, getCurrentPage()).apply();
        }
    }

    private void showGoToPage() {
        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this);
        builder.setTitle("الانتقال إلى صفحة");
        final EditText input = new EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        input.setHint("1 - " + getTotalPages());
        builder.setView(input);
        builder.setPositiveButton("انتقال", new android.content.DialogInterface.OnClickListener() {
            @Override public void onClick(android.content.DialogInterface d, int w) {
                try {
                    int page = Integer.parseInt(input.getText().toString().trim());
                    int tot = getTotalPages();
                    if (page >= 1 && page <= tot) {
                        if (verticalMode) scrollVertToPage(page - 1);
                        else { pdfView.goToPage(page - 1); updatePageInfo(); }
                    } else {
                        Toast.makeText(DocViewerActivity.this, "رقم صفحة غير صالح", Toast.LENGTH_SHORT).show();
                    }
                } catch (NumberFormatException e) {
                    Toast.makeText(DocViewerActivity.this, "أدخل رقماً صحيحاً", Toast.LENGTH_SHORT).show();
                }
            }
        });
        builder.setNegativeButton("إلغاء", null);
        builder.show();
    }

    // --- Thumbnails (bottom strip) ---
    // Lazy: cells and renders happen only when the strip is first opened,
    // and only for a window around the current page. Building/rendering
    // every page on book open was a main cause of freezes on large books.
    private void buildThumbnails() {
        thumbsBuilt = false;
    }

    private boolean ensureThumbsBuilt() {
        if (thumbsBuilt) return true;
        int count = pdfView.getPageCount();
        if (count <= 0) return false;
        thumbsBuilt = true;
        for (int i = 0; i < count; i++) {
            final int idx = i;
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setPadding(6, 4, 6, 4);
            cell.setTag("thumb_" + idx);

            ImageView iv = new ImageView(this);
            iv.setBackgroundColor(nightMode ? Color.parseColor("#2A2A2A") : Color.parseColor("#DCD4BE"));
            iv.setLayoutParams(new LinearLayout.LayoutParams(64, 84));
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cell.addView(iv);

            TextView lbl = new TextView(this);
            lbl.setText(String.valueOf(idx + 1));
            lbl.setTextColor(nightMode ? Color.parseColor("#BDBDBD") : Color.parseColor("#5A6357"));
            lbl.setTextSize(11);
            lbl.setGravity(Gravity.CENTER);
            cell.addView(lbl);

            cell.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (verticalMode) scrollVertToPage(idx);
                    else { pdfView.goToPage(idx); updatePageInfo(); }
                }
            });
            thumbContainer.addView(cell);
        }
        return true;
    }

    private void loadThumbModelIfNeeded() {
        synchronized (this) {
            if (thumbModel != null || pdfPath == null) return;
            try {
                thumbModel = DocModel.load(this, pdfPath);
            } catch (Exception ignored) {}
        }
    }

    private void renderThumbWindow(int center) {
        if (!thumbsBuilt) return;
        int count = pdfView.getPageCount();
        if (count <= 0) return;
        if (center < 0) center = 0;
        if (center >= count) center = count - 1;
        if (center == lastThumbWindowCenter) return;
        lastThumbWindowCenter = center;
        final int lo = Math.max(0, center - 18);
        final int hi = Math.min(count - 1, center + 18);
        final int gen = ++thumbGeneration;
        new AsyncTask<Void, Void, Void>() {
            @Override protected Void doInBackground(Void... p) {
                if (gen != thumbGeneration) return null;
                loadThumbModelIfNeeded();
                for (int i = lo; i <= hi; i++) {
                    if (gen != thumbGeneration) break;
                    makeThumb(i, gen);
                }
                return null;
            }
            @Override protected void onPostExecute(Void v) {
                if (gen != thumbGeneration) return;
                refreshThumbsWindow(lo, hi);
                highlightThumb(getCurrentPage());
            }
        }.execute();
    }

    private void refreshThumbsWindow(int lo, int hi) {
        if (thumbContainer == null) return;
        int a = Math.max(0, lo), b = Math.min(thumbContainer.getChildCount() - 1, hi);
        for (int i = a; i <= b; i++) {
            Bitmap bmp = thumbCache.get(i);
            View cell = thumbContainer.getChildAt(i);
            if (cell instanceof LinearLayout && ((LinearLayout) cell).getChildCount() > 0) {
                View iv = ((LinearLayout) cell).getChildAt(0);
                if (iv instanceof ImageView) ((ImageView) iv).setImageBitmap(bmp);
            }
        }
    }

    private void rebuildThumbnailsForNightToggle() {
        thumbGeneration++;
        lastThumbWindowCenter = -1000;
        lastHighlightedThumb = -1;
        for (Bitmap b : thumbCache.values()) { try { b.recycle(); } catch (Exception ignored) {} }
        thumbCache.clear();
        if (!thumbsBuilt || thumbContainer == null) return;
        for (int i = 0; i < thumbContainer.getChildCount(); i++) {
            View cell = thumbContainer.getChildAt(i);
            if (cell instanceof LinearLayout && ((LinearLayout) cell).getChildCount() > 0) {
                View iv = ((LinearLayout) cell).getChildAt(0);
                if (iv instanceof ImageView) ((ImageView) iv).setImageBitmap(null);
            }
        }
        renderThumbWindow(getCurrentPage());
    }

    private synchronized void makeThumb(int idx, int gen) {
        if (gen != thumbGeneration || thumbCache.containsKey(idx) || thumbModel == null) return;
        try {
            int tw = 160, th = Math.max(1, (int) (tw * DocModel.ASPECT));
            Bitmap bmp = thumbModel.renderPageBitmap(idx, tw, th);
            if (nightMode) { Bitmap inv = invertBitmap(bmp); bmp.recycle(); bmp = inv; }
            thumbCache.put(idx, bmp);
        } catch (Exception ignored) {}
    }

    private Bitmap invertBitmap(Bitmap src) {
        Bitmap out = Bitmap.createBitmap(src);
        Canvas c = new Canvas(out);
        Paint p = new Paint();
        ColorMatrix cm = new ColorMatrix(new float[]{
            -1,0,0,0,255, 0,-1,0,0,255, 0,0,-1,0,255, 0,0,0,1,0});
        p.setColorFilter(new ColorMatrixColorFilter(cm));
        c.drawBitmap(src, 0, 0, p);
        return out;
    }

    private void refreshThumbs() {
        for (int i = 0; i < thumbContainer.getChildCount(); i++) {
            View cell = thumbContainer.getChildAt(i);
            Bitmap bmp = thumbCache.get(i);
            if (bmp != null && cell instanceof LinearLayout) {
                ImageView iv = (ImageView) ((LinearLayout) cell).getChildAt(0);
                iv.setImageBitmap(bmp);
            }
        }
    }

    private void highlightThumb(int current) {
        if (thumbContainer == null || current == lastHighlightedThumb) return;
        int n = thumbContainer.getChildCount();
        if (lastHighlightedThumb >= 0 && lastHighlightedThumb < n) {
            thumbContainer.getChildAt(lastHighlightedThumb).setBackgroundColor(Color.TRANSPARENT);
        }
        if (current >= 0 && current < n) {
            thumbContainer.getChildAt(current).setBackgroundColor(Color.argb(72, 91, 117, 83));
        }
        lastHighlightedThumb = current;
    }

    private void scrollThumbToCurrent() {
        // Double-post: the first runnable runs before the just-built cells
        // are laid out; the second runs after that layout pass.
        thumbStrip.post(new Runnable() {
            @Override public void run() {
                thumbStrip.post(new Runnable() {
                    @Override public void run() {
                        if (thumbContainer == null) return;
                        int cur = getCurrentPage();
                        if (cur < 0 || cur >= thumbContainer.getChildCount()) return;
                        View cell = thumbContainer.getChildAt(cur);
                        if (cell != null && cell.getWidth() > 0) {
                            int x = cell.getLeft();
                            thumbStrip.smoothScrollTo(x - thumbStrip.getWidth() / 2 + cell.getWidth() / 2, 0);
                        }
                    }
                });
            }
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        savePosition();
    }

    @Override
    protected void onDestroy() {
        unregisterBackHandling();
        super.onDestroy();
        chromeHandler.removeCallbacks(autoHideChrome);
        chromeHandler.removeCallbacks(pillFade);
        thumbGeneration++;
        thumbModel = null;
        vertModel = null;
        for (Bitmap b : thumbCache.values()) { try { b.recycle(); } catch (Exception ignored) {} }
        thumbCache.clear();
        if (pdfView != null) pdfView.closePdf();
    }
}
