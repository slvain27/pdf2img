package com.slvai.pdf2img;

import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.View;
import android.view.WindowManager;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends AppCompatActivity implements PdfExporter.Callback {

    private static final String PREF = "pdf2img";
    private static final String KEY_TREE = "out_tree_uri";

    private final List<Uri> pdfUris = new ArrayList<>();
    private final List<String> pdfNames = new ArrayList<>();
    private final List<Integer> pdfPages = new ArrayList<>();

    private SharedPreferences prefs;
    private Uri outTreeUri;
    private boolean running;

    private TextView fileText;
    private TextView dirText;
    private TextView estimateText;
    private TextView statusText;
    private ProgressBar progressBar;
    private View progressBox;
    private MaterialButtonToggleGroup dpiGroup;
    private MaterialButtonToggleGroup formatGroup;
    private MaterialButton startBtn;
    private MaterialButton cancelBtn;
    private MaterialButton addBtn;
    private MaterialButton clearBtn;
    private MaterialButton dirBtn;

    private ActivityResultLauncher<String[]> pickFilesLauncher;
    private ActivityResultLauncher<Uri> pickDirLauncher;

    private PdfExporter exporter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREF, MODE_PRIVATE);
        bindViews();
        registerLaunchers();
        restoreOutputDir();

        dpiGroup.check(R.id.btnDpi200);
        formatGroup.check(R.id.btnJpg);

        addBtn.setOnClickListener(v -> pickFilesLauncher.launch(new String[]{"application/pdf"}));
        clearBtn.setOnClickListener(v -> {
            pdfUris.clear();
            pdfNames.clear();
            pdfPages.clear();
            refreshFileUi();
        });
        dirBtn.setOnClickListener(v -> pickDirLauncher.launch(null));
        startBtn.setOnClickListener(v -> onStartClicked());
        cancelBtn.setOnClickListener(v -> onCancelClicked());

        refreshFileUi();
    }

    private void bindViews() {
        fileText = findViewById(R.id.fileText);
        dirText = findViewById(R.id.dirText);
        estimateText = findViewById(R.id.estimateText);
        statusText = findViewById(R.id.statusText);
        progressBar = findViewById(R.id.progressBar);
        progressBox = findViewById(R.id.progressBox);
        dpiGroup = findViewById(R.id.dpiGroup);
        formatGroup = findViewById(R.id.formatGroup);
        startBtn = findViewById(R.id.startBtn);
        cancelBtn = findViewById(R.id.cancelBtn);
        addBtn = findViewById(R.id.addBtn);
        clearBtn = findViewById(R.id.clearBtn);
        dirBtn = findViewById(R.id.dirBtn);
    }

    private void registerLaunchers() {
        pickFilesLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenMultipleDocuments(),
                uris -> {
                    if (uris == null || uris.isEmpty()) return;
                    for (Uri uri : uris) {
                        if (pdfUris.contains(uri)) continue;
                        pdfUris.add(uri);
                        pdfNames.add(queryDisplayName(uri));
                        pdfPages.add(queryPageCount(uri));
                    }
                    refreshFileUi();
                });

        pickDirLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenDocumentTree(),
                uri -> {
                    if (uri == null) return;
                    try {
                        getContentResolver().takePersistableUriPermission(uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    } catch (Exception e) {
                        toast(getString(R.string.dir_not_saved));
                    }
                    outTreeUri = uri;
                    prefs.edit().putString(KEY_TREE, uri.toString()).apply();
                    refreshDirUi();
                });
    }

    private void restoreOutputDir() {
        String saved = prefs.getString(KEY_TREE, null);
        if (!TextUtils.isEmpty(saved)) {
            outTreeUri = Uri.parse(saved);
        }
        refreshDirUi();
    }

    private void onStartClicked() {
        if (running) return;
        if (pdfUris.isEmpty()) {
            toast(getString(R.string.need_files));
            return;
        }
        if (outTreeUri == null) {
            toast(getString(R.string.need_dir));
            pickDirLauncher.launch(null);
            return;
        }

        int dpi = 200;
        if (dpiGroup.getCheckedButtonId() == R.id.btnDpi150) dpi = 150;
        else if (dpiGroup.getCheckedButtonId() == R.id.btnDpi300) dpi = 300;

        boolean png = formatGroup.getCheckedButtonId() == R.id.btnPng;
        startExport(dpi, png);
    }

    private void startExport(int dpi, boolean png) {
        running = true;
        setBusy(true);

        progressBox.setVisibility(View.VISIBLE);
        progressBar.setMax(Math.max(totalPages(), 1));
        progressBar.setProgress(0);
        statusText.setText(R.string.preparing);
        cancelBtn.setVisibility(View.VISIBLE);
        cancelBtn.setEnabled(true);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        exporter = new PdfExporter(getContentResolver(), outTreeUri, dpi, png, this);
        final List<Uri> uris = new ArrayList<>(pdfUris);
        final List<String> names = new ArrayList<>(pdfNames);

        Thread worker = new Thread(() -> exporter.export(uris, names), "pdf-export");
        worker.start();
    }

    private void onCancelClicked() {
        if (exporter != null) exporter.cancel();
        cancelBtn.setEnabled(false);
        statusText.setText("正在取消…");
    }

    private void setBusy(boolean busy) {
        startBtn.setEnabled(!busy);
        startBtn.setAlpha(busy ? 0.5f : 1f);
        addBtn.setEnabled(!busy);
        clearBtn.setEnabled(!busy);
        dirBtn.setEnabled(!busy);
    }

    @Override
    public void onProgress(int done, int total, String message) {
        progressBar.setMax(Math.max(total, 1));
        progressBar.setProgress(done);
        statusText.setText(message);
    }

    @Override
    public void onError(String message) {
        toast(message);
    }

    @Override
    public void onFinished(int exported, int failed, boolean cancelled) {
        running = false;
        setBusy(false);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cancelBtn.setVisibility(View.GONE);

        String message;
        if (cancelled) {
            progressBar.setProgress(0);
            message = "已取消，已导出 " + exported + " 张";
        } else {
            progressBar.setProgress(progressBar.getMax());
            if (failed > 0) {
                message = "完成 " + exported + " 张，" + failed + " 个文件失败";
            } else {
                message = "完成，共导出 " + exported + " 张图片";
            }
        }
        statusText.setText(message);
        toast(message);
    }

    @Override
    protected void onDestroy() {
        if (exporter != null) exporter.cancel();
        super.onDestroy();
    }

    private void refreshFileUi() {
        if (pdfUris.isEmpty()) {
            fileText.setText(R.string.no_files);
            fileText.setTextColor(ContextCompat.getColor(this, R.color.text_tertiary));
            estimateText.setVisibility(View.GONE);
            return;
        }

        StringBuilder sb = new StringBuilder();
        int shown = Math.min(pdfNames.size(), 4);
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append('\n');
            sb.append(pdfNames.get(i));
            int pages = pdfPages.get(i);
            sb.append(pages > 0 ? " · " + pages + " 页" : " · 无法读取");
        }
        if (pdfNames.size() > shown) {
            sb.append("\n… 等 ").append(pdfNames.size()).append(" 个文件");
        }
        fileText.setText(sb.toString());
        fileText.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));

        boolean hasBroken = false;
        for (int pages : pdfPages) {
            if (pages <= 0) {
                hasBroken = true;
                break;
            }
        }
        if (hasBroken) {
            estimateText.setText(R.string.estimate_unknown);
        } else {
            estimateText.setText(getString(R.string.estimate, totalPages()));
        }
        estimateText.setVisibility(View.VISIBLE);
    }

    private void refreshDirUi() {
        if (outTreeUri == null) {
            dirText.setText(R.string.no_dir);
            dirText.setTextColor(ContextCompat.getColor(this, R.color.text_tertiary));
        } else {
            dirText.setText(treeLabel(outTreeUri));
            dirText.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        }
    }

    private int totalPages() {
        int sum = 0;
        for (int pages : pdfPages) sum += Math.max(pages, 0);
        return sum;
    }

    private String treeLabel(Uri uri) {
        try {
            String documentId = DocumentsContract.getTreeDocumentId(uri);
            if (TextUtils.isEmpty(documentId)) return uri.toString();
            int colon = documentId.indexOf(':');
            String volume = colon >= 0 ? documentId.substring(0, colon) : documentId;
            String path = colon >= 0 ? documentId.substring(colon + 1) : "";
            String volumeLabel = "primary".equals(volume) ? "内部存储" : volume;
            if (path.isEmpty()) return volumeLabel;
            return volumeLabel + " / " + path.replace("/", " / ");
        } catch (Exception e) {
            return uri.toString();
        }
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (!TextUtils.isEmpty(name)) return name;
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return TextUtils.isEmpty(last) ? "document.pdf" : last;
    }

    private int queryPageCount(Uri uri) {
        ParcelFileDescriptor pfd = null;
        PdfRenderer renderer = null;
        try {
            pfd = getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) return 0;
            renderer = new PdfRenderer(pfd);
            return renderer.getPageCount();
        } catch (Exception e) {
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

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
