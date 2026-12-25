package dev.peanuts.ui;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

import dev.peanuts.PeanutsPrefs;
import dev.peanuts.build.Kits;
import dev.peanuts.importer.Native;

/**
 * In-app NSP/XCI local profile generator & on-the-fly installer (uses Peanuts Native's own
 * libnximport.so, embedded CPython 3.14 via :pack LocalProfileService, and unsigned build kits).
 */
public final class LocalProfileActivity extends Activity {
    private static final int REQ_BASE = 201, REQ_UPDATE = 202, REQ_EXEFS = 203;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private String basePath, updatePath, exefsOverrideDir, probedTid, probedName, probedPub, iconPath;
    private long probedVer, probedSize;
    private boolean running, imported;
    private String lastKitZip;

    private TextView keysText, baseText, updateText, exefsText, gameTitleText, gameMetaText, statusText, logText;
    private ImageView iconView;
    private LinearLayout previewCard, logContainer;
    private ProgressBar progressBar;
    private Button startBtn, doneBtn, buildNowBtn, promoteBtn;

    private final Runnable pollTask = new Runnable() {
        @Override public void run() {
            if (!running) return;
            readStatusAndLog();
            ui.postDelayed(this, 350);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        refreshKeys();
        applyPrefill(getIntent());
    }

    private void applyPrefill(Intent intent) {
        if (intent == null) return;
        String bp = intent.getStringExtra("base_path");
        String up = intent.getStringExtra("update_path");
        String tid = intent.getStringExtra("title_id");
        String nm = intent.getStringExtra("name");
        long ver = intent.getLongExtra("version", 0L);
        if (tid != null && !tid.isEmpty()) probedTid = tid.toUpperCase(Locale.ROOT);
        if (nm != null && !nm.isEmpty()) probedName = nm;
        if (ver > 0) probedVer = ver;
        if (bp != null && new File(bp).isFile()) {
            basePath = bp;
            baseText.setText(new File(bp).getName());
            baseText.setTextColor(0xFFF1F5F9);
        }
        if (up != null && new File(up).isFile()) {
            updatePath = up;
            updateText.setText(new File(up).getName());
            updateText.setTextColor(0xFFF1F5F9);
        }
        if (basePath != null) reprobe();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(pollTask);
        super.onDestroy();
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private GradientDrawable roundBg(int color, int radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor);
        return g;
    }

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF0E1014);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(42), dp(20), dp(28));
        sv.addView(root);

        // Header
        TextView title = new TextView(this);
        title.setText("Evergreen Forge — Profil");
        title.setTextColor(0xFFF1F5F9);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Génère un profil complet + tables de shaders depuis un NSP / XCI / NUP et l'ajoute directement à ta bibliothèque.");
        sub.setTextColor(0xFF94A3B8);
        sub.setTextSize(13);
        sub.setPadding(0, dp(4), 0, dp(18));
        root.addView(sub);

        // Step 1: Keys
        LinearLayout c1 = card(root);
        c1.addView(label("1. Clés Switch (optionnel pour .nup)", 0xFFF1F5F9, 15, true));
        keysText = label("Vérification…", 0xFF94A3B8, 12, false);
        keysText.setPadding(0, dp(4), 0, 0);
        c1.addView(keysText);

        // Step 2: Files
        LinearLayout c2 = card(root);
        c2.addView(label("2. Fichiers du jeu (.nsp / .xci / .nup)", 0xFFF1F5F9, 15, true));
        Button pickBase = pillButton("Choisir le NSP / XCI / NUP de base", 0xFF1E2430, 0xFFF59E0B, 0xFF3A3122);
        pickBase.setOnClickListener(v -> openFile(REQ_BASE));
        c2.addView(pickBase, lpTop(10));
        baseText = label("Aucun fichier de base sélectionné", 0xFF94A3B8, 12, false);
        baseText.setPadding(0, dp(4), 0, 0);
        c2.addView(baseText);

        Button pickUpd = pillButton("Ajouter une mise à jour NSP (optionnel)", 0xFF1E2430, 0xFF94A3B8, 0xFF262C38);
        pickUpd.setOnClickListener(v -> openFile(REQ_UPDATE));
        c2.addView(pickUpd, lpTop(10));
        updateText = label("Aucune", 0xFF6B7280, 12, false);
        updateText.setPadding(0, dp(4), 0, 0);
        c2.addView(updateText);

        Button pickExefs = pillButton("Dossier exefs/ externe (optionnel)", 0xFF1E2430, 0xFF94A3B8, 0xFF262C38);
        pickExefs.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            startActivityForResult(i, REQ_EXEFS);
        });
        c2.addView(pickExefs, lpTop(10));
        exefsText = label("Aucun (utilise l'exefs du NSP/XCI/NUP)", 0xFF6B7280, 12, false);
        exefsText.setPadding(0, dp(4), 0, 0);
        c2.addView(exefsText);

        // Live preview card
        previewCard = new LinearLayout(this);
        previewCard.setOrientation(LinearLayout.HORIZONTAL);
        previewCard.setGravity(Gravity.CENTER_VERTICAL);
        previewCard.setBackground(roundBg(0xFF1E2430, 14, 0xFF262C38));
        previewCard.setPadding(dp(12), dp(12), dp(12), dp(12));
        previewCard.setVisibility(View.GONE);
        iconView = new ImageView(this);
        iconView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        previewCard.addView(iconView, new LinearLayout.LayoutParams(dp(52), dp(52)));
        LinearLayout metaCol = new LinearLayout(this);
        metaCol.setOrientation(LinearLayout.VERTICAL);
        metaCol.setPadding(dp(12), 0, 0, 0);
        gameTitleText = label("", 0xFFF1F5F9, 14, true);
        gameMetaText = label("", 0xFFF59E0B, 11, false);
        gameMetaText.setTypeface(Typeface.MONOSPACE);
        metaCol.addView(gameTitleText);
        metaCol.addView(gameMetaText);
        previewCard.addView(metaCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        c2.addView(previewCard, lpTop(12));

        // Step 3: Build & Install
        LinearLayout c3 = card(root);
        c3.addView(label("3. Générer et ajouter à la bibliothèque", 0xFFF1F5F9, 15, true));
        statusText = label("Prêt dès qu'un fichier de jeu est sélectionné.", 0xFF94A3B8, 12, false);
        statusText.setPadding(0, dp(4), 0, dp(10));
        c3.addView(statusText);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        c3.addView(progressBar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)));

        Button toggleLog = pillButton("Afficher / masquer le log", 0xFF1E2430, 0xFF94A3B8, 0xFF262C38);
        toggleLog.setOnClickListener(v -> logContainer.setVisibility(logContainer.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        c3.addView(toggleLog, lpTop(12));

        logContainer = new LinearLayout(this);
        logContainer.setOrientation(LinearLayout.VERTICAL);
        logContainer.setBackground(roundBg(0xFF0A0C10, 10, 0xFF262C38));
        logContainer.setPadding(dp(10), dp(10), dp(10), dp(10));
        logContainer.setVisibility(View.GONE);
        logText = label("", 0xFFD1D5DB, 10, false);
        logText.setTypeface(Typeface.MONOSPACE);
        logContainer.addView(logText);
        c3.addView(logContainer, lpTop(8));

        // Primary action buttons
        startBtn = pillButton("Générer et ajouter le profil", 0xFFF59E0B, 0xFF0E1014, 0);
        startBtn.setEnabled(false);
        startBtn.setAlpha(0.45f);
        startBtn.setOnClickListener(v -> {
            if (running) cancelBuild();
            else startBuild();
        });
        root.addView(startBtn, lpTop(16));

        buildNowBtn = pillButton("Lancer le build maintenant", 0xFFF59E0B, 0xFF0E1014, 0);
        buildNowBtn.setVisibility(View.GONE);
        buildNowBtn.setOnClickListener(v -> {
            String tid = probedTid;
            Library.rescanActive();
            Library.openBuildOnHome(tid);
            finish();
        });
        root.addView(buildNowBtn, lpTop(10));

        doneBtn = pillButton("Retour à la bibliothèque", 0xFF10B981, 0xFF06281C, 0);
        doneBtn.setVisibility(View.GONE);
        doneBtn.setOnClickListener(v -> finish());
        root.addView(doneBtn, lpTop(10));

        promoteBtn = pillButton("Inclure dans la prochaine MAJ", 0xFF1E2430, 0xFFF59E0B, 0xFF3A3122);
        promoteBtn.setVisibility(View.GONE);
        promoteBtn.setOnClickListener(v -> {
            if (probedTid != null) ProfilePromoter.openDialog(this, probedTid, probedName, null);
        });
        root.addView(promoteBtn, lpTop(10));

        setContentView(sv);
        getWindow().setStatusBarColor(0xFF0E1014);
        getWindow().setNavigationBarColor(0xFF0E1014);
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(roundBg(0xFF161A22, 18, 0xFF262C38));
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        parent.addView(c, lp);
        return c;
    }

    private TextView label(String text, int color, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button pillButton(String text, int bg, int fg, int stroke) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundBg(bg, 12, stroke));
        b.setPadding(dp(14), dp(12), dp(14), dp(12));
        return b;
    }

    private LinearLayout.LayoutParams lpTop(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topDp);
        return lp;
    }

    private void refreshKeys() {
        File k = PeanutsPrefs.keysFile(this);
        if (k != null && k.isFile() && k.length() > 0) {
            keysText.setText("Using Peanuts Native prod.keys (" + k.length() + " bytes)");
            keysText.setTextColor(0xFF10B981);
        } else {
            keysText.setText("Missing prod.keys — set it in Settings › Library › Keys first.");
            keysText.setTextColor(0xFFF87171);
        }
    }

    private void openFile(int req) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        startActivityForResult(i, req);
    }

    private String resolvePath(Uri uri) {
        if ("file".equals(uri.getScheme())) return uri.getPath();
        String doc = null;
        if (DocumentsContract.isDocumentUri(this, uri) && "com.android.externalstorage.documents".equals(uri.getAuthority())) {
            doc = DocumentsContract.getDocumentId(uri);
        } else if (DocumentsContract.isTreeUri(uri) && "com.android.externalstorage.documents".equals(uri.getAuthority())) {
            doc = DocumentsContract.getTreeDocumentId(uri);
        }
        if (doc != null) {
            String[] p = doc.split(":", 2);
            if (p.length == 2) {
                String base = "primary".equalsIgnoreCase(p[0]) ? Environment.getExternalStorageDirectory().getAbsolutePath() : "/storage/" + p[0];
                File f = new File(base, p[1]);
                if (f.exists()) return f.getAbsolutePath();
            }
        }
        return null;
    }

    private String displayName(Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Throwable ignored) {}
        return uri.getLastPathSegment();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri u = data.getData();
        String path = resolvePath(u);
        if (path == null) {
            Toast.makeText(this, "Place the NSP/XCI inside internal storage (/sdcard/...).", Toast.LENGTH_LONG).show();
            return;
        }
        if (req == REQ_BASE) {
            basePath = path;
            baseText.setText(displayName(u));
            baseText.setTextColor(0xFFF1F5F9);
        } else if (req == REQ_UPDATE) {
            updatePath = path;
            updateText.setText(displayName(u));
            updateText.setTextColor(0xFFF1F5F9);
        } else if (req == REQ_EXEFS) {
            File dir = new File(path);
            File hasMain = new File(dir, "main"), hasNpdm = new File(dir, "main.npdm");
            if (!dir.isDirectory() || !hasMain.isFile() || !hasNpdm.isFile()) {
                Toast.makeText(this, "Ce dossier doit contenir au moins main et main.npdm.", Toast.LENGTH_LONG).show();
                return;
            }
            exefsOverrideDir = dir.getAbsolutePath();
            exefsText.setText("exefs externe : " + dir.getAbsolutePath());
            exefsText.setTextColor(0xFF10B981);
        }
        reprobe();
    }

    private void reprobe() {
        if (basePath == null) return;
        if (basePath.toLowerCase(Locale.ROOT).endsWith(".nup")) {
            File nf = new File(basePath);
            if (probedTid == null || !probedTid.matches("[0-9A-Fa-f]{16}")) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("([0-9A-Fa-f]{16})").matcher(nf.getName());
                if (m.find()) probedTid = m.group(1).toUpperCase(Locale.ROOT);
                else probedTid = "0000000000000000";
            }
            if (probedName == null || probedName.isEmpty()) {
                String n = nf.getName();
                probedName = n.substring(0, n.length() - 4);
            }
            probedSize = nf.length();
            previewCard.setVisibility(View.VISIBLE);
            gameTitleText.setText(probedName);
            double gb = probedSize / (1024.0 * 1024.0 * 1024.0);
            gameMetaText.setText(String.format(Locale.ROOT, "%s · .nup · %.2f Go", probedTid, gb));
            keysText.setText("Fichier .nup déjà décrypté — prod.keys non requis.");
            keysText.setTextColor(0xFF10B981);
            startBtn.setEnabled(true);
            startBtn.setAlpha(1f);
            statusText.setText("Prêt à générer le profil & les tables de shaders depuis le .nup.");
            return;
        }
        File k = PeanutsPrefs.keysFile(this);
        if (k == null || !k.isFile()) return;
        statusText.setText("Reading game metadata…");
        new Thread(() -> {
            try {
                if (Native.keys(k.getAbsolutePath()) != 0) throw new IllegalStateException(Native.lastError());
                String j = Native.probe(basePath);
                if (j == null) throw new IllegalStateException(Native.lastError());
                JSONArray arr = new JSONArray(j);
                JSONObject chosen = arr.optJSONObject(0);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    if (o.optInt("kind", -1) == 0) { chosen = o; break; }
                }
                if (chosen == null) throw new IllegalStateException("No title found in file.");
                probedTid = chosen.optString("title_id").toUpperCase(Locale.ROOT);
                probedName = chosen.optString("name", probedTid);
                probedPub = chosen.optString("publisher", "");
                probedVer = chosen.optLong("version", 0L);
                probedSize = chosen.optLong("size", 0L);
                if (updatePath != null) {
                    String uj = Native.probe(updatePath);
                    if (uj != null) {
                        JSONArray ua = new JSONArray(uj);
                        for (int i = 0; i < ua.length(); i++) {
                            JSONObject u = ua.getJSONObject(i);
                            if (u.optString("app_id").equalsIgnoreCase(probedTid) && u.optInt("kind") == 1) {
                                probedVer = Math.max(probedVer, u.optLong("version", probedVer));
                                probedSize = Math.max(probedSize, u.optLong("size", probedSize));
                            }
                        }
                    }
                }
                File ic = new File(getCacheDir(), "lp_icon_" + probedTid + ".png");
                iconPath = Native.icon(basePath, probedTid.toLowerCase(Locale.ROOT), ic.getAbsolutePath()) == 0 && ic.isFile() ? ic.getAbsolutePath() : null;
                ui.post(() -> {
                    previewCard.setVisibility(View.VISIBLE);
                    gameTitleText.setText(probedName);
                    double gb = probedSize / (1024.0 * 1024.0 * 1024.0);
                    gameMetaText.setText(String.format(Locale.ROOT, "%s · v%d · %.2f Go", probedTid, probedVer, gb));
                    if (iconPath != null) {
                        Bitmap bmp = BitmapFactory.decodeFile(iconPath);
                        if (bmp != null) iconView.setImageBitmap(bmp);
                    }
                    startBtn.setEnabled(true);
                    startBtn.setAlpha(1f);
                    statusText.setText("Ready to generate profile & shader tables.");
                });
            } catch (Throwable t) {
                ui.post(() -> {
                    statusText.setText("Error: " + t.getMessage());
                    statusText.setTextColor(0xFFF87171);
                });
            }
        }).start();
    }

    private void startBuild() {
        File k = PeanutsPrefs.keysFile(this);
        boolean isNup = basePath != null && basePath.toLowerCase(Locale.ROOT).endsWith(".nup");
        if (basePath == null || probedTid == null || (!isNup && (k == null || !k.isFile()))) return;
        running = true;
        imported = false;
        doneBtn.setVisibility(View.GONE);
        buildNowBtn.setVisibility(View.GONE);
        promoteBtn.setVisibility(View.GONE);
        startBtn.setText("Cancel");
        startBtn.setBackground(roundBg(0xFF2B1517, 12, 0xFFF87171));
        startBtn.setTextColor(0xFFF87171);
        progressBar.setProgress(2);
        statusText.setTextColor(0xFF94A3B8);
        statusText.setText("Starting :pack worker…");
        logText.setText("");

        Intent svc = new Intent();
        svc.setClassName(this, "dev.nxnative.android.LocalProfileService");
        svc.setAction("dev.peanuts.localprofile.START");
        svc.putExtra("title_id", probedTid);
        svc.putExtra("name", probedName);
        svc.putExtra("version", probedVer);
        svc.putExtra("keys", k != null && k.isFile() ? k.getAbsolutePath() : "");
        svc.putExtra("base", basePath);
        if (updatePath != null) svc.putExtra("update", updatePath);
        if (exefsOverrideDir != null) svc.putExtra("exefs_dir", exefsOverrideDir);
        startForegroundService(svc);
        ui.postDelayed(pollTask, 400);
    }

    private void cancelBuild() {
        Intent svc = new Intent();
        svc.setClassName(this, "dev.nxnative.android.LocalProfileService");
        svc.setAction("dev.peanuts.localprofile.CANCEL");
        startService(svc);
    }

    private void readStatusAndLog() {
        File dir = new File(getFilesDir(), "local_profile");
        File sf = new File(dir, "status.tsv");
        File lf = new File(dir, "log.txt");
        if (lf.isFile()) {
            try {
                byte[] b = Files.readAllBytes(lf.toPath());
                String t = new String(b, StandardCharsets.UTF_8);
                if (t.length() > 6000) t = t.substring(t.length() - 6000);
                logText.setText(t);
            } catch (Throwable ignored) {}
        }
        if (!sf.isFile()) return;
        try {
            String line = new String(Files.readAllBytes(sf.toPath()), StandardCharsets.UTF_8).trim();
            String[] p = line.split("\t", -1);
            if (p.length < 3) return;
            String stage = p[0];
            int pct = Integer.parseInt(p[1]);
            String msg = p[2];
            progressBar.setProgress(pct);
            statusText.setText(msg);

            if ("error".equals(stage)) {
                finishUi(false, msg);
            } else if ("done".equals(stage) && !imported) {
                imported = true;
                String extra = p.length > 3 ? p[3] : "";
                String[] ex = extra.split("\\|", -1);
                lastKitZip = ex.length >= 4 ? ex[3] : new File(dir, "kit-" + probedTid + "-local.zip").getAbsolutePath();
                installKitOnTheFly(lastKitZip, msg);
            }
        } catch (Throwable ignored) {}
    }

    private void installKitOnTheFly(String zipPath, String doneMsg) {
        statusText.setText("Ajout du profil à Evergreen Forge…");
        new Thread(() -> {
            try {
                File z = new File(zipPath);
                if (!z.isFile()) throw new IllegalStateException("Generated kit zip missing.");
                Kits.allowUnsigned(this, true);
                Kits.Taken taken;
                try (InputStream in = new FileInputStream(z)) {
                    taken = Kits.importFile(this, in);
                }
                if (taken.ask != null) {
                    Kits.acceptUnsigned(this, taken.ask.sha256);
                }
                try { Class.forName("dev.nxnative.android.Profile").getMethod("invalidate").invoke(null); } catch (Throwable ignored) {}
                try { Upstream.invalidate(); } catch (Throwable ignored) {}
                // Pick up the real title ID from the generated kit.tsv (useful for .nup files whose filename lacked a Title ID)
                try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(z)) {
                    java.util.zip.ZipEntry ke = zf.getEntry("kit.tsv");
                    if (ke != null) {
                        try (InputStream kin = zf.getInputStream(ke)) {
                            byte[] kb = new byte[8192];
                            int kn = kin.read(kb);
                            if (kn > 0) {
                                String kt = new String(kb, 0, kn, StandardCharsets.UTF_8);
                                for (String line : kt.split("\n")) {
                                    if (line.startsWith("title_id\t")) {
                                        String realTid = line.substring(9).trim().toUpperCase(Locale.ROOT);
                                        if (realTid.matches("[0-9A-F]{16}")) probedTid = realTid;
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                try { Library.rescanActive(); } catch (Throwable ignored) {}
                ui.post(() -> finishUi(true, "Profil intégré dans Evergreen Forge ! " + probedName + " (" + probedTid + ") est maintenant prêt à être buildé (« À builder ») — lance le Build pour le rendre jouable. " + doneMsg));
            } catch (Throwable t) {
                ui.post(() -> finishUi(false, "Profile generated, but auto-import failed: " + t.getMessage()));
            }
        }).start();
    }

    private void finishUi(boolean ok, String msg) {
        running = false;
        ui.removeCallbacks(pollTask);
        statusText.setText(msg);
        statusText.setTextColor(ok ? 0xFF10B981 : 0xFFF87171);
        startBtn.setText("Generate & add profile");
        startBtn.setBackground(roundBg(0xFFF59E0B, 12, 0));
        startBtn.setTextColor(0xFF0E1014);
        if (ok) {
            progressBar.setProgress(100);
            buildNowBtn.setVisibility(View.VISIBLE);
            doneBtn.setVisibility(View.VISIBLE);
            promoteBtn.setVisibility(View.VISIBLE);
        }
    }
}
