package com.slvai.pdf2img;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 把 PDF 逐页渲染成图片并写盘。
 * 两种写入目标：
 *  1) 下载文件夹：Download/PDFImages —— Android 10+ 走 MediaStore，免权限；9 及以下走文件 API。
 *  2) 自选文件夹：SAF 目录授权（DocumentsContract）。
 * 渲染用系统自带的 PdfRenderer，不需要第三方库。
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
    private static final String DOWNLOAD_FOLDER = "PDFImages";

    private final ContentResolver resolver;
    private final Context appContext;
    private final Uri treeUri;
    private final boolean toDownload;
    private final int dpi;
    private final boolean png;
    private final Callback callback;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean cancelled;
    private long lastProgressAt;

    public PdfExporter(Context context, Uri treeUri, boolean toDownload,
                       int dpi, boolean png, Callback callback) {
        this.appContext = context.getApplicationContext();
        this.resolver = appContext.getContentResolver();
        this.treeUri = treeUri;
        this.toDownload = toDownload;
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
                pfd = openPdf(uri);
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

    /** 兼容 file:// 来源（老文件管理器通过「打开方式」传进来的路径） */
    private ParcelFileDescriptor openPdf(Uri uri) throws IOException {
        if ("file".equals(uri.getScheme())) {
            File f = new File(uri.getPath() == null ? "" : uri.getPath());
            if (!f.exists()) throw new IOException("文件不存在或已被移动");
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "r");
        if (pfd == null) throw new IOException("系统拒绝访问该文件");
        return pfd;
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

    // ---------------- 写盘 ----------------

    private void writeBitmap(Bitmap bitmap, String fileName) throws IOException {
        String mime = png ? "image/png" : "image/jpeg";
        if (toDownload) {
            writeToDownload(bitmap, fileName, mime);
        } else {
            writeToTree(bitmap, fileName, mime);
        }
    }

    /** 写入 Download/PDFImages：Android 10+ 走 MediaStore（无需权限），更早版本走文件 API */
    private void writeToDownload(Bitmap bitmap, String fileName, String mime) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            writeViaMediaStore(bitmap, fileName, mime);
        } else {
            writeViaLegacyFile(bitmap, fileName, mime);
        }
    }

    private void writeViaMediaStore(Bitmap bitmap, String fileName, String mime) throws IOException {
        Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String relPath = Environment.DIRECTORY_DOWNLOADS + "/" + DOWNLOAD_FOLDER;

        // 同名文件先删掉，保证重复转换时文件名稳定为 xxx-01.jpg
        deleteExistingDownload(collection, fileName, relPath);

        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri item;
        try {
            item = resolver.insert(collection, values);
        } catch (Exception e) {
            throw new IOException("无法在 Download/" + DOWNLOAD_FOLDER + " 创建 " + fileName);
        }
        if (item == null) {
            throw new IOException("无法在 Download/" + DOWNLOAD_FOLDER + " 创建 " + fileName);
        }

        try {
            try (OutputStream out = resolver.openOutputStream(item, "w")) {
                if (out == null) throw new IOException("无法写入 " + fileName);
                compress(bitmap, out, fileName);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(item, done, null, null);
        } catch (IOException e) {
            try {
                resolver.delete(item, null, null);
            } catch (Exception ignored) {
            }
            throw e;
        }
    }

    private void deleteExistingDownload(Uri collection, String fileName, String relPath) {
        try (Cursor c = resolver.query(collection, new String[]{MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.DISPLAY_NAME + "=? AND ("
                        + MediaStore.MediaColumns.RELATIVE_PATH + "=? OR "
                        + MediaStore.MediaColumns.RELATIVE_PATH + "=?)",
                new String[]{fileName, relPath, relPath + "/"}, null)) {
            if (c == null) {
                Log.d(TAG, "deleteExisting: cursor null for " + fileName);
                return;
            }
            Log.d(TAG, "deleteExisting: " + c.getCount() + " rows for " + fileName);
            while (c.moveToNext()) {
                long id = c.getLong(0);
                try {
                    int deleted = resolver.delete(
                            ContentUris.withAppendedId(collection, id), null, null);
                    Log.d(TAG, "deleteExisting: row " + id + " deleted=" + deleted);
                } catch (Exception e) {
                    Log.w(TAG, "deleteExisting: delete row " + id + " failed", e);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "deleteExisting: query failed for " + fileName, e);
        }
    }

    @SuppressWarnings("deprecation")
    private void writeViaLegacyFile(Bitmap bitmap, String fileName, String mime) throws IOException {
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), DOWNLOAD_FOLDER);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建文件夹 Download/" + DOWNLOAD_FOLDER);
        }
        File file = new File(dir, fileName);
        try (OutputStream out = new FileOutputStream(file)) {
            compress(bitmap, out, fileName);
        }
        MediaScannerConnection.scanFile(appContext,
                new String[]{file.getAbsolutePath()}, new String[]{mime}, null);
    }

    private void writeToTree(Bitmap bitmap, String fileName, String mime) throws IOException {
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
            compress(bitmap, out, fileName);
        }
    }

    private void compress(Bitmap bitmap, OutputStream out, String fileName) throws IOException {
        Bitmap.CompressFormat format = png
                ? Bitmap.CompressFormat.PNG
                : Bitmap.CompressFormat.JPEG;
        int quality = png ? 100 : JPEG_QUALITY;
        if (!bitmap.compress(format, quality, out)) {
            throw new IOException("图片编码失败 " + fileName);
        }
        out.flush();
    }

    // ---------------- 辅助 ----------------

    private int pageCount(Uri uri) {
        ParcelFileDescriptor pfd = null;
        PdfRenderer renderer = null;
        try {
            pfd = openPdf(uri);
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
