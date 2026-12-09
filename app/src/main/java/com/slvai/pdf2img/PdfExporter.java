package com.slvai.pdf2img;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 把 PDF 逐页渲染成图片，写入用户授权过的目录。
 * 渲染用系统自带的 PdfRenderer，写盘走 SAF，不需要任何第三方库和存储权限。
 */
public class PdfExporter {

    public interface Callback {
        void onProgress(int done, int total, String message);

        void onError(String message);

        void onFinished(int exported, int failed, boolean cancelled);
    }

    private static final String TAG = "PdfExporter";
    private static final int MAX_DIMENSION = 6000;
    private static final int JPEG_QUALITY = 92;
    private static final long PROGRESS_INTERVAL_MS = 60L;

    private final ContentResolver resolver;
    private final Uri treeUri;
    private final int dpi;
    private final boolean png;
    private final Callback callback;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean cancelled;
    private long lastProgressAt;

    public PdfExporter(ContentResolver resolver, Uri treeUri, int dpi, boolean png, Callback callback) {
        this.resolver = resolver;
        this.treeUri = treeUri;
        this.dpi = dpi;
        this.png = png;
        this.callback = callback;
    }

    public void cancel() {
        cancelled = true;
    }

    public void export(List<Uri> uris, List<String> names) {
        List<Integer> counts = new ArrayList<>(uris.size());
        int total = 0;
        for (Uri uri : uris) {
            int count = pageCount(uri);
            counts.add(count);
            total += Math.max(count, 0);
        }

        if (total == 0) {
            main.post(() -> {
                callback.onError("没有可导出的页面，请确认选的是有效的 PDF");
                callback.onFinished(0, uris.size(), false);
            });
            return;
        }

        int exported = 0;
        int failed = 0;
        postProgress(0, total, "准备导出…");

        for (int i = 0; i < uris.size(); i++) {
            if (cancelled) break;

            Uri uri = uris.get(i);
            String displayName = names.get(i);
            int pages = counts.get(i);

            if (pages <= 0) {
                failed++;
                postError("「" + displayName + "」无法读取，已跳过");
                continue;
            }

            String base = baseName(displayName);
            ParcelFileDescriptor pfd = null;
            PdfRenderer renderer = null;
            try {
                pfd = resolver.openFileDescriptor(uri, "r");
                if (pfd == null) throw new IOException("系统拒绝访问该文件");
                renderer = new PdfRenderer(pfd);

                for (int p = 0; p < pages; p++) {
                    if (cancelled) break;
                    Bitmap bitmap = renderPage(renderer, p);
                    try {
                        writeBitmap(bitmap, buildFileName(base, p, pages));
                        exported++;
                    } finally {
                        bitmap.recycle();
                    }
                    postProgress(exported, total,
                            String.format(Locale.US, "%s · 第 %d/%d 页", displayName, p + 1, pages));
                }
            } catch (OutOfMemoryError oom) {
                failed++;
                postError("「" + displayName + "」页面过大，内存不足（可改用 150 DPI 重试）");
            } catch (Exception e) {
                failed++;
                Log.w(TAG, "export failed: " + uri, e);
                postError("「" + displayName + "」导出中断：" + describe(e));
            } finally {
                if (renderer != null) {
                    try {
                        renderer.close();
                    } catch (Exception ignored) {
                    }
                }
                if (pfd != null) {
                    try {
                        pfd.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        int finalExported = exported;
        int finalFailed = failed;
        boolean wasCancelled = cancelled;
        main.post(() -> callback.onFinished(finalExported, finalFailed, wasCancelled));
    }

    private Bitmap renderPage(PdfRenderer renderer, int index) {
        PdfRenderer.Page page = renderer.openPage(index);
        try {
            float pageWidth = Math.max(page.getWidth(), 1);
            float pageHeight = Math.max(page.getHeight(), 1);
            float scale = dpi / 72f;

            int width = Math.max(1, Math.round(pageWidth * scale));
            int height = Math.max(1, Math.round(pageHeight * scale));

            int longest = Math.max(width, height);
            if (longest > MAX_DIMENSION) {
                float shrink = MAX_DIMENSION / (float) longest;
                width = Math.max(1, Math.round(width * shrink));
                height = Math.max(1, Math.round(height * shrink));
            }

            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.WHITE);

            Matrix matrix = new Matrix();
            matrix.setScale(width / pageWidth, height / pageHeight);
            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            return bitmap;
        } finally {
            page.close();
        }
    }

    private void writeBitmap(Bitmap bitmap, String fileName) throws IOException {
        String mime = png ? "image/png" : "image/jpeg";
        Uri document;
        try {
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri));
            document = DocumentsContract.createDocument(resolver, parent, mime, fileName);
        } catch (Exception e) {
            throw new IOException("保存位置的授权可能已失效，请重新选择文件夹");
        }
        if (document == null) {
            throw new IOException("无法创建文件 " + fileName);
        }

        try (OutputStream out = resolver.openOutputStream(document)) {
            if (out == null) throw new IOException("无法写入 " + fileName);
            Bitmap.CompressFormat format = png
                    ? Bitmap.CompressFormat.PNG
                    : Bitmap.CompressFormat.JPEG;
            int quality = png ? 100 : JPEG_QUALITY;
            if (!bitmap.compress(format, quality, out)) {
                throw new IOException("图片编码失败 " + fileName);
            }
            out.flush();
        }
    }

    private int pageCount(Uri uri) {
        ParcelFileDescriptor pfd = null;
        PdfRenderer renderer = null;
        try {
            pfd = resolver.openFileDescriptor(uri, "r");
            if (pfd == null) return 0;
            renderer = new PdfRenderer(pfd);
            return renderer.getPageCount();
        } catch (Exception e) {
            Log.w(TAG, "pageCount failed: " + uri, e);
            return 0;
        } finally {
            if (renderer != null) {
                try {
                    renderer.close();
                } catch (Exception ignored) {
                }
            }
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private String buildFileName(String base, int pageIndex, int pageCount) {
        String extension = png ? ".png" : ".jpg";
        if (pageCount <= 1) return base + extension;
        return String.format(Locale.US, "%s-%02d%s", base, pageIndex + 1, extension);
    }

    private static String baseName(String displayName) {
        String base = displayName == null ? "pdf" : displayName;
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        base = base.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (base.isEmpty()) base = "pdf";
        if (base.length() > 60) base = base.substring(0, 60);
        return base;
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return e.getClass().getSimpleName();
        }
        return message;
    }

    private void postProgress(int done, int total, String message) {
        long now = System.currentTimeMillis();
        if (done < total && now - lastProgressAt < PROGRESS_INTERVAL_MS) return;
        lastProgressAt = now;
        main.post(() -> callback.onProgress(done, total, message));
    }

    private void postError(String message) {
        main.post(() -> callback.onError(message));
    }
}
