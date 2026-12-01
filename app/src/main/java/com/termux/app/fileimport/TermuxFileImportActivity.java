package com.termux.app.fileimport;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.database.Cursor;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.logger.Logger;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * SAF-based file importer. Lets the user pick one or more files via the native
 * Android file picker and copies them into
 * $HOME/storage/shared/Download/Termux-Imports/ on a background thread.
 */
public class TermuxFileImportActivity extends AppCompatActivity {

    private static final String LOG_TAG = "TermuxFileImportActivity";
    private static final String DEST_RELATIVE = "storage/shared/Download/Termux-Imports";

    private TextView mStatusText;
    private ProgressBar mProgress;
    private Button mPickButton;
    private Button mCancelButton;
    private LinearLayout mListContainer;

    private final List<ImportItem> mItems = new ArrayList<>();
    private volatile boolean mCancelled = false;
    private Thread mWorker;

    private final ActivityResultLauncher<Intent> mPicker =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
            Intent data = result.getData();
            ArrayList<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    uris.add(data.getClipData().getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            startImport(uris);
        });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 32, 32, 32);

        TextView title = new TextView(this);
        title.setText("Import files");
        title.setTextSize(20);
        root.addView(title);

        mStatusText = new TextView(this);
        mStatusText.setText("No files selected.");
        root.addView(mStatusText);

        mProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        mProgress.setMax(100);
        root.addView(mProgress);

        mListContainer = new LinearLayout(this);
        mListContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(mListContainer);

        mPickButton = new Button(this);
        mPickButton.setText("Pick files");
        mPickButton.setOnClickListener(v -> openPicker());
        root.addView(mPickButton);

        mCancelButton = new Button(this);
        mCancelButton.setText("Cancel");
        mCancelButton.setEnabled(false);
        mCancelButton.setOnClickListener(v -> { mCancelled = true; if (mWorker != null) mWorker.interrupt(); });
        root.addView(mCancelButton);

        setContentView(root);
    }

    private void openPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        mPicker.launch(intent);
    }

    private void startImport(List<Uri> uris) {
        mItems.clear();
        mListContainer.removeAllViews();
        for (Uri u : uris) {
            ImportItem item = new ImportItem();
            item.uri = u;
            item.name = queryName(u);
            item.size = querySize(u);
            mItems.add(item);

            TextView tv = new TextView(this);
            tv.setText(item.name + " (" + item.size + " bytes)");
            mListContainer.addView(tv);
        }
        mStatusText.setText("Selected " + mItems.size() + " file(s). Importing...");
        mPickButton.setEnabled(false);
        mCancelButton.setEnabled(true);
        mCancelled = false;

        mWorker = new Thread(() -> {
            File destDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, DEST_RELATIVE);
            // resolve real path: $HOME/storage/shared/Download/Termux-Imports
            destDir = new File(System.getenv("HOME") != null ? System.getenv("HOME") : "/data/data/com.termux/files/home",
                    "storage/shared/Download/Termux-Imports");
            if (!destDir.exists()) destDir.mkdirs();

            int total = mItems.size();
            int done = 0;
            for (ImportItem item : mItems) {
                if (mCancelled || Thread.currentThread().isInterrupted()) break;
                try {
                    File out = uniqueFile(destDir, item.name);
                    copyUri(item.uri, out);
                    final String path = out.getAbsolutePath();
                    runOnUiThread(() -> Toast.makeText(this, "Imported: " + path, Toast.LENGTH_SHORT).show());
                } catch (Exception e) {
                    Logger.logStackTraceWithMessage(LOG_TAG, "Failed to import " + item.name, e);
                    runOnUiThread(() -> Toast.makeText(this, "Failed: " + item.name, Toast.LENGTH_SHORT).show());
                }
                done++;
                final int progress = (int) ((done / (float) total) * 100);
                runOnUiThread(() -> mProgress.setProgress(progress));
            }
            runOnUiThread(() -> {
                mStatusText.setText(mCancelled ? "Cancelled." : "Done. Files in: " + destDir.getAbsolutePath());
                mPickButton.setEnabled(true);
                mCancelButton.setEnabled(false);
            });
        });
        mWorker.start();
    }

    private File uniqueFile(File dir, String name) {
        if (name == null || name.isEmpty()) name = "imported_file";
        // prevent path traversal
        name = new File(name).getName();
        File f = new File(dir, name);
        if (!f.exists()) return f;
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
        int i = 1;
        while (true) {
            File candidate = new File(dir, base + "_" + i + ext);
            if (!candidate.exists()) return candidate;
            i++;
        }
    }

    private void copyUri(Uri uri, File out) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream os = new FileOutputStream(out)) {
            if (in == null) throw new IllegalStateException("Cannot open input stream");
            byte[] buf = new byte[8192];
            int n;
            while (!mCancelled && (n = in.read(buf)) != -1) {
                os.write(buf, 0, n);
            }
        }
    }

    private String queryName(Uri uri) {
        String name = null;
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Exception ignored) {}
        if (name == null) name = uri.getLastPathSegment();
        return name;
    }

    private long querySize(Uri uri) {
        long size = -1;
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0) size = c.getLong(idx);
            }
        } catch (Exception ignored) {}
        return size;
    }

    private static class ImportItem {
        Uri uri;
        String name;
        long size;
    }
}
