package com.shiati.libraryvault;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Internal DOCX reader model.
 *
 * Parses word/document.xml from a .docx (zip) package, keeps paragraph
 * runs (bold/italic/size/colour/alignment), then segments the flow into
 * fixed A4 pages. Each page is rendered on demand to a bitmap, so the
 * cloned viewer (pinch zoom, pan, night mode, thumbnails, vertical
 * mode) works exactly as it does for PDF pages.
 *
 * Tables are flattened to one paragraph per row (cells joined by " | "),
 * images are skipped. Legacy binary .doc is NOT parsed here; callers
 * delegate those files to an external document processor.
 */
public class DocModel {

    public static final int PAGE_W_PT = 595;
    public static final int PAGE_H_PT = 842;
    public static final int MARGIN_PT = 48;
    public static final float RENDER_SCALE = 2.0f;
    public static final float ASPECT = (float) PAGE_H_PT / (float) PAGE_W_PT;

    private static class Placement {
        StaticLayout layout;
        int y;
    }

    private static class RunRec {
        int start, end;
        boolean bold, italic;
        float sizePt;
        int color;
    }

    private static class Para {
        SpannableStringBuilder text = new SpannableStringBuilder();
        float basePt = 11f;
        Layout.Alignment align = Layout.Alignment.ALIGN_NORMAL;
    }

    private final List<List<Placement>> pages = new ArrayList<>();
    private int pageCount = 0;

    public int getPageCount() { return pageCount; }

    public static DocModel load(Context context, String pathOrUri) throws Exception {
        InputStream in = openStream(context, pathOrUri);
        try {
            ZipInputStream zis = new ZipInputStream(in);
            ZipEntry entry;
            List<Para> paras = null;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.equals("word/document.xml") || name.endsWith("/word/document.xml")) {
                    paras = parseDocument(zis);
                    break;
                }
            }
            if (paras == null) throw new IOException("DOCX غير صالح: لا يوجد محتوى نصي");
            DocModel model = new DocModel();
            model.segment(paras);
            return model;
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }


    // Encrypted .docx copies (AES blobs that do not start with PK) cannot
    // be unzipped, while a valid plaintext copy with the same display
    // name usually exists elsewhere (e.g. the WhatsApp original). When
    // the requested file is not a real ZIP/DOCX, fall back to the first
    // same-name MediaStore copy whose header is a valid PK signature.
    private static boolean hasZipHeader(File f) {
        try {
            FileInputStream fis = new FileInputStream(f);
            int b1 = fis.read(), b2 = fis.read(), b3 = fis.read(), b4 = fis.read();
            fis.close();
            return b1 == 'P' && b2 == 'K' && b3 == 3 && b4 == 4;
        } catch (Exception e) {
            return false;
        }
    }

    private static InputStream findValidDocxCopy(Context context, String displayName) {
        try {
            Uri base = MediaStore.Files.getContentUri("external");
            Cursor c = context.getContentResolver().query(base,
                    new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                    new String[]{displayName}, null);
            if (c == null) return null;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                Uri u = android.content.ContentUris.withAppendedId(base, id);
                InputStream in = null;
                try {
                    in = context.getContentResolver().openInputStream(u);
                    if (in == null) continue;
                    byte[] h = new byte[4];
                    int n = 0;
                    while (n < 4) { int r = in.read(h, n, 4 - n); if (r < 0) break; n += r; }
                    if (n >= 4 && h[0] == 'P' && h[1] == 'K' && h[2] == 3 && h[3] == 4) {
                        c.close();
                        return in;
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

    private static InputStream openStream(Context context, String pathOrUri) throws Exception {
        if (pathOrUri.startsWith("content://")) {
            InputStream is = context.getContentResolver().openInputStream(Uri.parse(pathOrUri));
            if (is == null) throw new IOException("تعذر فتح الملف");
            return is;
        }
        String path = pathOrUri;
        if (path.startsWith("file://")) path = Uri.parse(path).getPath();
        File plain = new File(path);
        if (!hasZipHeader(plain)) {
            InputStream alt = findValidDocxCopy(context, plain.getName());
            if (alt != null) return alt;
        }
        return new FileInputStream(plain);
    }

    // ---------- DOCX parsing ----------

    private static String attr(XmlPullParser p, String local) {
        String v = p.getAttributeValue("http://schemas.openxmlformats.org/wordprocessingml/2006/main", local);
        if (v == null) v = p.getAttributeValue(null, local);
        return v;
    }

    private static boolean flagValue(XmlPullParser p) {
        String v = attr(p, "val");
        return !(v != null && (v.equals("0") || v.equals("false") || v.equals("off")));
    }

    private static float basePtForStyle(String style) {
        if (style == null) return 11f;
        String s = style.toLowerCase();
        if (s.contains("title")) return 24f;
        if (s.contains("heading1") || s.equals("1")) return 20f;
        if (s.contains("heading2") || s.equals("2")) return 16f;
        if (s.contains("heading3") || s.equals("3")) return 14f;
        if (s.contains("heading")) return 12f;
        return 11f;
    }

    private static List<Para> parseDocument(InputStream in) throws Exception {
        XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
        factory.setNamespaceAware(true);
        XmlPullParser parser = factory.newPullParser();
        parser.setInput(in, null);

        List<Para> paras = new ArrayList<>();
        SpannableStringBuilder cur = null;
        List<RunRec> curRuns = new ArrayList<>();
        String curStyle = "";
        Layout.Alignment curAlign = Layout.Alignment.ALIGN_NORMAL;
        boolean inPPr = false, inRun = false, inRPr = false;
        boolean runBold = false, runItalic = false;
        float runSize = 0f;
        int runColor = 0;
        Para lastPara = null;

        int ev = parser.getEventType();
        while (ev != XmlPullParser.END_DOCUMENT) {
            String name = parser.getName();
            if (ev == XmlPullParser.START_TAG && name != null) {
                if (name.equals("p")) {
                    cur = new SpannableStringBuilder();
                    curRuns.clear();
                    curStyle = "";
                    curAlign = Layout.Alignment.ALIGN_NORMAL;
                    inPPr = false;
                } else if (name.equals("pPr") && cur != null) {
                    inPPr = true;
                } else if (inPPr && name.equals("pStyle")) {
                    String v = attr(parser, "val");
                    if (v != null) curStyle = v;
                } else if (inPPr && name.equals("jc")) {
                    String v = attr(parser, "val");
                    if ("center".equals(v)) curAlign = Layout.Alignment.ALIGN_CENTER;
                    else if ("right".equals(v)) curAlign = Layout.Alignment.ALIGN_OPPOSITE;
                    else if ("both".equals(v)) curAlign = Layout.Alignment.ALIGN_NORMAL;
                } else if (name.equals("r") && cur != null) {
                    inRun = true;
                    inRPr = false;
                    runBold = false; runItalic = false; runSize = 0f; runColor = 0;
                } else if (inRun && name.equals("rPr")) {
                    inRPr = true;
                } else if (inRPr) {
                    if (name.equals("b")) runBold = flagValue(parser);
                    else if (name.equals("i")) runItalic = flagValue(parser);
                    else if (name.equals("sz")) {
                        String v = attr(parser, "val");
                        if (v != null) { try { runSize = Float.parseFloat(v) / 2f; } catch (Exception ignored) {} }
                    } else if (name.equals("color")) {
                        String v = attr(parser, "val");
                        if (v != null && !v.equalsIgnoreCase("auto")) {
                            try { runColor = Color.parseColor("#" + v); } catch (Exception ignored) {}
                        }
                    }
                } else if (name.equals("t") && cur != null && inRun) {
                    String txt = parser.nextText();
                    if (txt != null && txt.length() > 0) {
                        RunRec rec = new RunRec();
                        rec.start = cur.length();
                        cur.append(txt);
                        rec.end = cur.length();
                        rec.bold = runBold; rec.italic = runItalic;
                        rec.sizePt = runSize; rec.color = runColor;
                        curRuns.add(rec);
                    }
                } else if (name.equals("tab") && cur != null) {
                    cur.append("\t");
                } else if (name.equals("br") && cur != null) {
                    cur.append("\n");
                }
            } else if (ev == XmlPullParser.END_TAG && name != null) {
                if (name.equals("pPr")) inPPr = false;
                else if (name.equals("rPr")) inRPr = false;
                else if (name.equals("r")) inRun = false;
                else if (name.equals("tc")) {
                    if (lastPara != null && lastPara.text.length() > 0) lastPara.text.append(" | ");
                } else if (name.equals("p") || name.equals("tr")) {
                    if (cur != null) {
                        Para para = new Para();
                        para.text = cur;
                        para.basePt = basePtForStyle(curStyle);
                        para.align = curAlign;
                        boolean forceBold = curStyle.toLowerCase().contains("heading")
                            || curStyle.toLowerCase().contains("title");
                        for (RunRec rec : curRuns) {
                            if (rec.end <= rec.start) continue;
                            int style = Typeface.NORMAL;
                            boolean b = rec.bold || forceBold;
                            if (b && rec.italic) style = Typeface.BOLD_ITALIC;
                            else if (b) style = Typeface.BOLD;
                            else if (rec.italic) style = Typeface.ITALIC;
                            if (style != Typeface.NORMAL) {
                                para.text.setSpan(new StyleSpan(style), rec.start, rec.end,
                                    SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);
                            }
                            if (rec.sizePt > 0 && Math.abs(rec.sizePt - para.basePt) > 0.1f) {
                                para.text.setSpan(new RelativeSizeSpan(rec.sizePt / para.basePt),
                                    rec.start, rec.end, SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);
                            }
                            if (rec.color != 0) {
                                para.text.setSpan(new ForegroundColorSpan(rec.color), rec.start, rec.end,
                                    SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE);
                            }
                        }
                        if (para.text.length() == 0) para.text.append(" ");
                        paras.add(para);
                        lastPara = para;
                        cur = null;
                        curRuns.clear();
                    }
                }
            }
            ev = parser.next();
        }
        if (paras.isEmpty()) {
            Para p = new Para();
            p.text.append(" ");
            paras.add(p);
        }
        return paras;
    }

    // ---------- Segmentation into A4 pages ----------

    private static StaticLayout buildLayout(CharSequence text, TextPaint paint,
                                            Layout.Alignment align, int widthPx) {
        return StaticLayout.Builder.obtain(text, 0, text.length(), paint, widthPx)
            .setAlignment(align)
            .setLineSpacing(0f, 1.08f)
            .setIncludePad(false)
            .build();
    }

    private void segment(List<Para> paras) {
        int contentW = (int) ((PAGE_W_PT - 2 * MARGIN_PT) * RENDER_SCALE);
        int contentH = (int) ((PAGE_H_PT - 2 * MARGIN_PT) * RENDER_SCALE);
        TextPaint basePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        basePaint.setColor(Color.BLACK);
        basePaint.setTypeface(Typeface.DEFAULT);

        List<Placement> curPage = new ArrayList<>();
        int used = 0;

        for (Para para : paras) {
            TextPaint paint = new TextPaint(basePaint);
            paint.setTextSize(para.basePt * RENDER_SCALE);
            CharSequence text = para.text.length() == 0 ? " " : para.text;
            StaticLayout layout = buildLayout(text, paint, para.align, contentW);
            int lineCount = layout.getLineCount();
            if (lineCount == 0) continue;
            int[] lineH = new int[lineCount];
            for (int i = 0; i < lineCount; i++) {
                int top = layout.getLineTop(i);
                int bottom = (i + 1 < lineCount) ? layout.getLineTop(i + 1) : layout.getHeight();
                lineH[i] = Math.max(1, bottom - top);
            }
            int line = 0;
            while (line < lineCount) {
                int remaining = contentH - used;
                if (lineH[line] > remaining && used > 0) {
                    pages.add(curPage);
                    curPage = new ArrayList<>();
                    used = 0;
                    continue;
                }
                int end = line;
                int h = 0;
                while (end < lineCount && h + lineH[end] <= remaining + 1) {
                    h += lineH[end];
                    end++;
                }
                if (end == line) end = line + 1;
                CharSequence slice;
                if (line == 0 && end == lineCount) {
                    slice = text;
                } else {
                    int s = layout.getLineStart(line);
                    int e = layout.getLineEnd(end - 1);
                    if (e <= s) e = Math.min(text.length(), s + 1);
                    slice = (text instanceof SpannableStringBuilder)
                        ? ((SpannableStringBuilder) text).subSequence(s, e) : text.subSequence(s, e);
                    if (slice.length() == 0) slice = " ";
                }
                StaticLayout sub = buildLayout(slice, paint, para.align, contentW);
                Placement pl = new Placement();
                pl.layout = sub;
                pl.y = used;
                curPage.add(pl);
                used += sub.getHeight();
                line = end;
                if (line < lineCount) {
                    pages.add(curPage);
                    curPage = new ArrayList<>();
                    used = 0;
                }
            }
        }
        pages.add(curPage);
        pageCount = pages.size();
    }

    // ---------- Page rendering ----------

    public Bitmap renderPageBitmap(int index, int outW, int outH) {
        int w = Math.max(1, outW), h = Math.max(1, outH);
        while (w > 3600 || h > 3600 || (long) w * (long) h > 12000000L) {
            w = Math.max(1, (int) (w * 0.85f));
            h = Math.max(1, (int) (h * 0.85f));
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.WHITE);
        if (index < 0 || index >= pages.size()) return bmp;
        Canvas canvas = new Canvas(bmp);
        float sx = w / (PAGE_W_PT * RENDER_SCALE);
        float sy = h / (PAGE_H_PT * RENDER_SCALE);
        canvas.scale(sx, sy);
        for (Placement pl : pages.get(index)) {
            canvas.save();
            canvas.translate(MARGIN_PT * RENDER_SCALE, MARGIN_PT * RENDER_SCALE + pl.y);
            pl.layout.draw(canvas);
            canvas.restore();
        }
        return bmp;
    }
}
