package dev.peanuts.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Base64;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Lets the player mark a working locally-generated profile (unsigned kit) for inclusion
 * in the next app update. STRICTLY handles text-only profile metadata (.tsv / README.md):
 * never reads or uploads game dumps (.nsp/.xci/.nup), prod.keys, or shader binaries.
 */
public final class ProfilePromoter {
    private static final String PREF_PROMOTED = "peanuts_promoted";
    private static final String KEY_IDS = "promoted_ids";
    private static final String PREF_GH = "peanuts_github";
    private static final String KEY_TOKEN = "pat";
    private static final String GH_REPO = "EvergreenIIDX/peanuts-native";
    private static final String GH_BRANCH = "feat/local-profile-builder";
    private static final String PROMOTED_LIST = "peanuts/promoted_profiles.txt";

    private static final Set<String> ALLOWED_FILES = new HashSet<>(Arrays.asList(
            "game.tsv", "shader_map.tsv", "shader_facts.tsv",
            "shader_pairs.tsv", "pso_pairs.tsv", "shader_files.tsv"
    ));

    private ProfilePromoter() {}

    public static boolean isPromoted(Context c, String titleId) {
        if (titleId == null) return false;
        SharedPreferences p = c.getSharedPreferences(PREF_PROMOTED, Context.MODE_PRIVATE);
        Set<String> s = p.getStringSet(KEY_IDS, null);
        return s != null && s.contains(titleId.toUpperCase(Locale.ROOT));
    }

    private static void setPromoted(Context c, String titleId, boolean on) {
        SharedPreferences p = c.getSharedPreferences(PREF_PROMOTED, Context.MODE_PRIVATE);
        Set<String> s = new HashSet<>();
        Set<String> cur = p.getStringSet(KEY_IDS, null);
        if (cur != null) s.addAll(cur);
        String id = titleId.toUpperCase(Locale.ROOT);
        if (on) s.add(id); else s.remove(id);
        p.edit().putStringSet(KEY_IDS, s).apply();
    }

    private static String getToken(Context c) {
        return c.getSharedPreferences(PREF_GH, Context.MODE_PRIVATE).getString(KEY_TOKEN, "");
    }

    private static void saveToken(Context c, String token) {
        c.getSharedPreferences(PREF_GH, Context.MODE_PRIVATE).edit().putString(KEY_TOKEN, token == null ? "" : token.trim()).apply();
    }

    private static File unsignedKitZip(Context c, String titleId) {
        return new File(c.getFilesDir(), "peanuts/kits/unsigned-" + titleId.toUpperCase(Locale.ROOT) + ".zip");
    }

    private static int dp(Context c, int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    private static GradientDrawable bg(Context c, int color, int rDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, rDp));
        if (stroke != 0) g.setStroke(dp(c, 1), stroke);
        return g;
    }

    private static Map<String, byte[]> readTextProfileFromKit(Context c, String titleId, String gameName) throws Exception {
        String id = titleId.toUpperCase(Locale.ROOT);
        File zip = unsignedKitZip(c, id);
        if (!zip.isFile()) throw new IllegalStateException("Kit local introuvable (" + zip.getName() + ").");
        String prefix = "dm/games/" + id + "/";
        Map<String, byte[]> out = new LinkedHashMap<>();
        String gameTsv = "";
        try (ZipFile zf = new ZipFile(zip)) {
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                if (!name.startsWith(prefix)) continue;
                String base = name.substring(prefix.length());
                if (!ALLOWED_FILES.contains(base)) continue;
                try (InputStream in = zf.getInputStream(e); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    byte[] data = bos.toByteArray();
                    out.put(base, data);
                    if ("game.tsv".equals(base)) gameTsv = new String(data, StandardCharsets.UTF_8);
                }
            }
        }
        if (!out.containsKey("game.tsv")) throw new IllegalStateException("game.tsv absent du kit local.");
        String date = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
        String buildLine = "";
        for (String line : gameTsv.split("\n")) {
            if (line.startsWith("build\t")) { buildLine = line.replace('\t', ' '); break; }
        }
        String md = "# " + (gameName == null || gameName.isEmpty() ? id : gameName) + " (`" + id + "`)\n\n"
                + "Profil généré localement via Evergreen Forge (fork Peanuts Native) et marqué comme fonctionnel.\n\n"
                + "- **Build** : `" + buildLine + "`\n"
                + "- **Appareil** : " + Build.MANUFACTURER + " " + Build.MODEL + " (Android API " + Build.VERSION.SDK_INT + ")\n"
                + "- **Date** : " + date + "\n";
        out.put("README.md", md.getBytes(StandardCharsets.UTF_8));
        return out;
    }

    public static void openDialog(Activity a, String titleId, String gameName, Runnable onChange) {
        String id = titleId.toUpperCase(Locale.ROOT);
        String label = gameName == null || gameName.isEmpty() ? id : gameName;
        boolean already = isPromoted(a, id);
        Handler ui = new Handler(Looper.getMainLooper());

        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(a, 18), dp(a, 12), dp(a, 18), dp(a, 10));

        TextView desc = new TextView(a);
        desc.setText("Seuls les fichiers texte du profil (game.tsv, README.md, tables .tsv) sont exportés ou envoyés — jamais tes jeux (.nsp/.xci), clés ou binaires de shaders.");
        desc.setTextColor(0xFF94A3B8);
        desc.setTextSize(12);
        box.addView(desc);

        TextView status = new TextView(a);
        status.setText(already ? "Statut : marqué pour la prochaine MAJ" : "Statut : non inclus");
        status.setTextColor(already ? 0xFF10B981 : 0xFFF59E0B);
        status.setTextSize(12);
        status.setTypeface(Typeface.DEFAULT_BOLD);
        status.setPadding(0, dp(a, 10), 0, dp(a, 12));
        box.addView(status);

        // Optional GitHub PAT field for direct push to fork
        TextView tokLbl = new TextView(a);
        tokLbl.setText("Token GitHub (optionnel — pour pousser directement sur ton fork et lancer la MAJ) :");
        tokLbl.setTextColor(0xFFF1F5F9);
        tokLbl.setTextSize(12);
        box.addView(tokLbl);

        EditText tokInput = new EditText(a);
        tokInput.setHint("github_pat_... (droit Contents sur EvergreenIIDX/peanuts-native)");
        tokInput.setText(getToken(a));
        tokInput.setSingleLine(true);
        tokInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        tokInput.setTextColor(0xFFF1F5F9);
        tokInput.setHintTextColor(0xFF64748B);
        tokInput.setTextSize(12);
        tokInput.setBackground(bg(a, 0xFF0E1014, 10, 0xFF262C38));
        tokInput.setPadding(dp(a, 12), dp(a, 10), dp(a, 12), dp(a, 10));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(a, 6);
        tlp.bottomMargin = dp(a, 14);
        box.addView(tokInput, tlp);

        Button pushBtn = new Button(a);
        pushBtn.setText("Envoyer sur GitHub (auto-build MAJ)");
        pushBtn.setAllCaps(false);
        pushBtn.setTextColor(0xFF0E1014);
        pushBtn.setTypeface(Typeface.DEFAULT_BOLD);
        pushBtn.setBackground(bg(a, 0xFFF59E0B, 12, 0));
        box.addView(pushBtn);

        Button exportBtn = new Button(a);
        exportBtn.setText("Marquer + Exporter en local (Documents/PeanutsForge)");
        exportBtn.setAllCaps(false);
        exportBtn.setTextColor(0xFFF1F5F9);
        exportBtn.setTypeface(Typeface.DEFAULT_BOLD);
        exportBtn.setBackground(bg(a, 0xFF1E2430, 12, 0xFF262C38));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        elp.topMargin = dp(a, 8);
        box.addView(exportBtn, elp);

        AlertDialog[] holder = new AlertDialog[1];
        AlertDialog.Builder b = PUi.sheet(a, "Inclure " + label, box);
        if (already) {
            b.setNeutralButton("Retirer", (d, w) -> {
                setPromoted(a, id, false);
                if (onChange != null) onChange.run();
                Toast.makeText(a, label + " retiré de la liste.", Toast.LENGTH_SHORT).show();
            });
        }
        b.setNegativeButton("Fermer", null);
        holder[0] = b.show();

        exportBtn.setOnClickListener(v -> {
            status.setText("Export en cours…");
            status.setTextColor(0xFF94A3B8);
            new Thread(() -> {
                try {
                    Map<String, byte[]> files = readTextProfileFromKit(a, id, label);
                    File outDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
                            "PeanutsForge/promoted/" + id);
                    outDir.mkdirs();
                    for (Map.Entry<String, byte[]> e : files.entrySet()) {
                        try (FileOutputStream fos = new FileOutputStream(new File(outDir, e.getKey()))) {
                            fos.write(e.getValue());
                        }
                    }
                    setPromoted(a, id, true);
                    ui.post(() -> {
                        status.setText("Exporté dans Documents/PeanutsForge/promoted/" + id);
                        status.setTextColor(0xFF10B981);
                        if (onChange != null) onChange.run();
                    });
                } catch (Throwable t) {
                    ui.post(() -> {
                        status.setText("Erreur : " + t.getMessage());
                        status.setTextColor(0xFFF87171);
                    });
                }
            }).start();
        });

        pushBtn.setOnClickListener(v -> {
            String tok = tokInput.getText().toString().trim();
            if (tok.isEmpty()) {
                status.setText("Saisis d'abord un token GitHub (ou utilise l'export local).");
                status.setTextColor(0xFFF87171);
                return;
            }
            saveToken(a, tok);
            pushBtn.setEnabled(false);
            status.setText("Envoi du profil sur GitHub…");
            status.setTextColor(0xFF94A3B8);
            new Thread(() -> {
                try {
                    Map<String, byte[]> files = readTextProfileFromKit(a, id, label);
                    String sha = pushToGitHub(tok, id, label, files);
                    setPromoted(a, id, true);
                    ui.post(() -> {
                        pushBtn.setEnabled(true);
                        status.setText("Envoyé ! Commit " + sha.substring(0, Math.min(8, sha.length())) + " — le build MAJ est lancé.");
                        status.setTextColor(0xFF10B981);
                        if (onChange != null) onChange.run();
                    });
                } catch (Throwable t) {
                    ui.post(() -> {
                        pushBtn.setEnabled(true);
                        status.setText("Échec GitHub : " + t.getMessage());
                        status.setTextColor(0xFFF87171);
                    });
                }
            }).start();
        });
    }

    private static String ghRequest(String method, String path, String token, String jsonBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL("https://api.github.com/" + path).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        conn.setRequestProperty("User-Agent", "PeanutsForge-Android");
        if (jsonBody != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = conn.getResponseCode();
        InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (is != null) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();
        }
        String resp = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        if (code < 200 || code >= 300) {
            throw new IllegalStateException("HTTP " + code + ": " + (resp.length() > 140 ? resp.substring(0, 140) : resp));
        }
        return resp;
    }

    private static String createBlob(String token, byte[] bytes) throws Exception {
        JSONObject p = new JSONObject();
        p.put("content", Base64.encodeToString(bytes, Base64.NO_WRAP));
        p.put("encoding", "base64");
        return new JSONObject(ghRequest("POST", "repos/" + GH_REPO + "/git/blobs", token, p.toString())).getString("sha");
    }

    private static String pushToGitHub(String token, String titleId, String gameName, Map<String, byte[]> files) throws Exception {
        JSONObject ref = new JSONObject(ghRequest("GET", "repos/" + GH_REPO + "/git/ref/heads/" + GH_BRANCH, token, null));
        String parentSha = ref.getJSONObject("object").getString("sha");
        JSONObject parentCommit = new JSONObject(ghRequest("GET", "repos/" + GH_REPO + "/git/commits/" + parentSha, token, null));
        String baseTree = parentCommit.getJSONObject("tree").getString("sha");

        // Merge with existing peanuts/promoted_profiles.txt if present
        List<String> promotedIds = new ArrayList<>();
        try {
            JSONObject cur = new JSONObject(ghRequest("GET", "repos/" + GH_REPO + "/contents/" + PROMOTED_LIST + "?ref=" + GH_BRANCH, token, null));
            String content = cur.getString("content").replaceAll("\\s+", "");
            String text = new String(Base64.decode(content, Base64.DEFAULT), StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                String t = line.trim().toUpperCase(Locale.ROOT);
                if (!t.isEmpty() && !t.startsWith("#") && !promotedIds.contains(t)) promotedIds.add(t);
            }
        } catch (Throwable ignored) {}
        if (!promotedIds.contains(titleId)) promotedIds.add(titleId);
        StringBuilder listSb = new StringBuilder();
        for (String s : promotedIds) listSb.append(s).append('\n');

        JSONArray tree = new JSONArray();
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            JSONObject entry = new JSONObject();
            entry.put("path", "dm/games/" + titleId + "/" + e.getKey());
            entry.put("mode", "100644");
            entry.put("type", "blob");
            entry.put("sha", createBlob(token, e.getValue()));
            tree.put(entry);
        }
        JSONObject listEntry = new JSONObject();
        listEntry.put("path", PROMOTED_LIST);
        listEntry.put("mode", "100644");
        listEntry.put("type", "blob");
        listEntry.put("sha", createBlob(token, listSb.toString().getBytes(StandardCharsets.UTF_8)));
        tree.put(listEntry);

        JSONObject treeReq = new JSONObject();
        treeReq.put("base_tree", baseTree);
        treeReq.put("tree", tree);
        String newTree = new JSONObject(ghRequest("POST", "repos/" + GH_REPO + "/git/trees", token, treeReq.toString())).getString("sha");

        JSONObject commitReq = new JSONObject();
        commitReq.put("message", "profiles: add " + gameName + " (" + titleId + ")");
        commitReq.put("tree", newTree);
        commitReq.put("parents", new JSONArray().put(parentSha));
        String newCommit = new JSONObject(ghRequest("POST", "repos/" + GH_REPO + "/git/commits", token, commitReq.toString())).getString("sha");

        JSONObject refReq = new JSONObject();
        refReq.put("sha", newCommit);
        refReq.put("force", false);
        ghRequest("PATCH", "repos/" + GH_REPO + "/git/refs/heads/" + GH_BRANCH, token, refReq.toString());
        return newCommit;
    }
}
