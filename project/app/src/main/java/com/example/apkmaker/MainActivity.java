package com.example.apkmaker;

import android.app.Activity;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.text.InputType;
import android.util.Base64;
import android.view.WindowManager;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.net.*;
import java.util.zip.*;

public class MainActivity extends Activity {
    private EditText repo, token;
    private TextView log;
    private Button pick;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("s", MODE_PRIVATE);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(40, 80, 40, 40);
        repo = new EditText(this);
        repo.setHint("логин/репозиторий для сборок");
        repo.setText(prefs.getString("repo", ""));
        token = new EditText(this);
        token.setHint("токен GitHub");
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setText(prefs.getString("token", ""));
        pick = new Button(this);
        pick.setText("Выбрать ZIP и собрать APK");
        log = new TextView(this);
        box.addView(repo);
        box.addView(token);
        box.addView(pick);
        box.addView(log);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        setContentView(scroll);
        pick.setOnClickListener(v -> {
            prefs.edit().putString("repo", repo.getText().toString().trim())
                    .putString("token", token.getText().toString().trim()).apply();
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, 1);
        });
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req != 1 || res != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        pick.setEnabled(false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        new Thread(() -> {
            try {
                build(uri);
            } catch (Exception e) {
                say("Ошибка: " + e.getMessage());
            }
            runOnUiThread(() -> pick.setEnabled(true));
        }).start();
    }

    private void say(String s) {
        runOnUiThread(() -> log.append(s + "\n"));
    }

    private HttpURLConnection open(String method, String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setRequestProperty("Authorization", "Bearer " + prefs.getString("token", ""));
        c.setRequestProperty("Accept", "application/vnd.github+json");
        return c;
    }

    private JSONObject api(String method, String path, JSONObject body) throws Exception {
        HttpURLConnection c = open(method, "https://api.github.com/repos/" + prefs.getString("repo", "") + path);
        if (body != null) {
            c.setDoOutput(true);
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.toString().getBytes("UTF-8"));
            }
        }
        int code = c.getResponseCode();
        if (code >= 300) throw new IOException("GitHub " + code + " на " + method + " " + path);
        try (InputStream in = c.getInputStream()) {
            return new JSONObject(new String(read(in), "UTF-8"));
        }
    }

    private static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private JSONObject entry(String path, String mode, String type, String sha) throws JSONException {
        return new JSONObject().put("path", path).put("mode", mode).put("type", type).put("sha", sha);
    }

    private String blob(byte[] data) throws Exception {
        return api("POST", "/git/blobs", new JSONObject()
                .put("content", Base64.encodeToString(data, Base64.NO_WRAP))
                .put("encoding", "base64")).getString("sha");
    }

    private void build(Uri uri) throws Exception {
        say("Загружаю файлы...");
        JSONArray files = new JSONArray();
        try (ZipInputStream zip = new ZipInputStream(getContentResolver().openInputStream(uri))) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                String name = e.getName();
                if (e.isDirectory() || name.startsWith("__MACOSX")) continue;
                files.put(entry(name, "100644", "blob", blob(read(zip))));
                say(name);
            }
        }
        if (files.length() == 0) throw new IOException("это не ZIP или он пустой");

        String branch = api("GET", "", null).getString("default_branch");
        String head = api("GET", "/git/ref/heads/" + branch, null).getJSONObject("object").getString("sha");
        String base = api("GET", "/git/commits/" + head, null).getJSONObject("tree").getString("sha");
        // project/ заменяется целиком, старые файлы не остаются
        String sub = api("POST", "/git/trees", new JSONObject().put("tree", files)).getString("sha");
        String tree = api("POST", "/git/trees", new JSONObject().put("base_tree", base)
                .put("tree", new JSONArray().put(entry("project", "040000", "tree", sub)))).getString("sha");
        String commit = api("POST", "/git/commits", new JSONObject().put("message", "build")
                .put("tree", tree).put("parents", new JSONArray().put(head))).getString("sha");
        api("PATCH", "/git/refs/heads/" + branch, new JSONObject().put("sha", commit));
        // запуск вручную: сработает и если файлы не изменились
        dispatch(branch);

        say("Собираю, подожди и не закрывай приложение...");
        for (int i = 0; i < 180; i++) {
            Thread.sleep(10000);
            JSONArray runs = api("GET", "/actions/runs?event=workflow_dispatch&head_sha=" + commit, null)
                    .getJSONArray("workflow_runs");
            if (runs.length() == 0) continue;
            JSONObject run = runs.getJSONObject(0);
            if (!run.getString("status").equals("completed")) continue;
            if (!run.getString("conclusion").equals("success"))
                throw new IOException("сборка не удалась: " + run.getString("html_url"));
            download(run.getLong("id"));
            return;
        }
        throw new IOException("сборка идёт больше 30 минут, проверь вкладку Actions");
    }

    private void dispatch(String branch) throws Exception {
        HttpURLConnection c = open("POST", "https://api.github.com/repos/" + prefs.getString("repo", "")
                + "/actions/workflows/build.yml/dispatches");
        c.setDoOutput(true);
        try (OutputStream o = c.getOutputStream()) {
            o.write(new JSONObject().put("ref", branch).toString().getBytes("UTF-8"));
        }
        int code = c.getResponseCode();
        if (code >= 300) throw new IOException("не удалось запустить сборку, GitHub " + code);
    }

    private void download(long runId) throws Exception {
        say("Скачиваю APK...");
        String url = api("GET", "/actions/runs/" + runId + "/artifacts", null)
                .getJSONArray("artifacts").getJSONObject(0).getString("archive_download_url");
        HttpURLConnection c = open("GET", url);
        // по ссылке перенаправления токен не отправляется
        c.setInstanceFollowRedirects(false);
        String location = c.getHeaderField("Location");
        if (location == null) throw new IOException("нет ссылки на скачивание");
        try (ZipInputStream zip = new ZipInputStream(new URL(location).openStream())) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                if (!e.getName().endsWith(".apk")) continue;
                String name = "build-" + runId + ".apk";
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                v.put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive");
                v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri out = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                try (OutputStream o = getContentResolver().openOutputStream(out)) {
                    o.write(read(zip));
                }
                say("Готово! Файл в «Загрузках»: " + name);
                return;
            }
        }
        throw new IOException("в архиве нет APK");
    }
}
