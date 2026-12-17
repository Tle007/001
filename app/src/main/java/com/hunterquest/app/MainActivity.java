package com.hunterquest.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public class MainActivity extends Activity {
    static final int REQ_SONGS = 11, REQ_FOLDER = 12, REQ_FILE = 13;
    private WebView web;
    private ValueCallback<Uri[]> fileCb;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ReminderReceiver.ensureChannel(this);
        ReminderStore.rescheduleAll(this);

        web = new WebView(this);
        web.setBackgroundColor(0xFF05070F);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("image/*");
                try { startActivityForResult(Intent.createChooser(i, "เลือกรูปโปรไฟล์"), REQ_FILE); }
                catch (Exception e) { fileCb = null; return false; }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(this), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
        MusicService.listener = () -> runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript("window.onMusicState && onMusicState(" + MusicService.stateJson() + ")", null);
        });
    }

    @Override
    protected void onDestroy() {
        MusicService.listener = null;
        super.onDestroy();
    }

    // ---------- เลือกเพลงจากเครื่อง ----------
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE) {
            if (fileCb != null) {
                Uri u = (res == RESULT_OK && data != null) ? data.getData() : null;
                fileCb.onReceiveValue(u == null ? null : new Uri[]{u});
                fileCb = null;
            }
            return;
        }
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_SONGS) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
            else if (data.getData() != null) uris.add(data.getData());
            new Thread(() -> {
                JSONArray arr = new JSONArray();
                for (Uri u : uris) {
                    try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
                    addSong(arr, u.toString(), displayName(u));
                }
                sendSongs(arr);
            }).start();
        } else if (req == REQ_FOLDER && data.getData() != null) {
            Uri tree = data.getData();
            try { getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
            new Thread(() -> {
                JSONArray arr = new JSONArray();
                scanFolder(tree, DocumentsContract.getTreeDocumentId(tree), arr, 0);
                sendSongs(arr);
            }).start();
        }
    }

    private void addSong(JSONArray arr, String uri, String name) {
        try {
            JSONObject o = new JSONObject();
            String title = name == null ? "เพลง" : name;
            int dot = title.lastIndexOf('.');
            if (dot > 0) title = title.substring(0, dot);
            o.put("uri", uri);
            o.put("title", title);
            arr.put(o);
        } catch (Exception ignored) {}
    }

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {}
        return u.getLastPathSegment();
    }

    /** ไล่หาไฟล์เสียงในโฟลเดอร์ (รวมโฟลเดอร์ย่อย 3 ชั้น) */
    private void scanFolder(Uri tree, String docId, JSONArray arr, int depth) {
        if (depth > 3 || arr.length() > 2000) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] cols = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE};
        try (Cursor c = getContentResolver().query(children, cols, null, null, null)) {
            if (c == null) return;
            List<String[]> rows = new ArrayList<>();
            while (c.moveToNext()) rows.add(new String[]{c.getString(0), c.getString(1), c.getString(2)});
            java.util.Collections.sort(rows, (a, b) -> String.valueOf(a[1]).compareToIgnoreCase(String.valueOf(b[1])));
            for (String[] r : rows) {
                String mime = r[2] == null ? "" : r[2];
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) scanFolder(tree, r[0], arr, depth + 1);
                else if (mime.startsWith("audio/") || (r[1] != null && r[1].toLowerCase().matches(".*\\.(mp3|m4a|aac|wav|ogg|flac|opus)$")))
                    addSong(arr, DocumentsContract.buildDocumentUriUsingTree(tree, r[0]).toString(), r[1]);
            }
        } catch (Exception ignored) {}
    }

    private void sendSongs(JSONArray arr) {
        String js = "window.onSongsPicked && onSongsPicked(" + arr.toString() + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    private void musicCommand(String action, Intent extra) {
        Intent i = new Intent(this, MusicService.class).setAction(action);
        if (extra != null) i.putExtras(extra);
        if (MusicService.inst == null && !MusicService.A_PLAY_QUEUE.equals(action)) return;
        try {
            if (MusicService.A_PLAY_QUEUE.equals(action) && Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Exception ignored) {}
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && "music".equals(intent.getStringExtra("page")) && web != null)
            web.evaluateJavascript("window.showPage && showPage('music')", null);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.evaluateJavascript("window.onAppResume && onAppResume()", null);
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.onAndroidBack ? onAndroidBack() : false", value -> {
            if (!"true".equals(value)) MainActivity.super.onBackPressed();
        });
    }

    /** ให้หน้าเว็บสั่งงานฝั่งโทรศัพท์ได้ */
    static class Bridge {
        private final Activity act;
        Bridge(Activity a) { act = a; }

        @JavascriptInterface
        public void schedule(int id, double at, String title, String body, boolean daily) {
            ReminderStore.schedule(act, id, (long) at, title, body, daily);
        }

        @JavascriptInterface
        public void cancel(int id) { ReminderStore.cancel(act, id); }

        @JavascriptInterface
        public boolean notificationsAllowed() {
            if (Build.VERSION.SDK_INT >= 33)
                return act.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
            return true;
        }

        @JavascriptInterface
        public void requestNotifications() {
            if (Build.VERSION.SDK_INT >= 33) act.runOnUiThread(() ->
                    act.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7));
        }

        @JavascriptInterface
        public boolean exactAlarmsAllowed() {
            if (Build.VERSION.SDK_INT < 31) return true;
            AlarmManager am = (AlarmManager) act.getSystemService(Context.ALARM_SERVICE);
            return am != null && am.canScheduleExactAlarms();
        }

        @JavascriptInterface
        public void openExactAlarmSettings() {
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    act.startActivity(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + act.getPackageName())));
                } catch (Exception ignored) {}
            }
        }

        // ---------- เพลง ----------
        @JavascriptInterface
        public void pickSongs() {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("audio/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            act.runOnUiThread(() -> { try { act.startActivityForResult(i, REQ_SONGS); } catch (Exception ignored) {} });
        }

        @JavascriptInterface
        public void pickFolder() {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            act.runOnUiThread(() -> { try { act.startActivityForResult(i, REQ_FOLDER); } catch (Exception ignored) {} });
        }

        @JavascriptInterface
        public void musicPlay(String queueJson, int index) {
            try {
                JSONArray arr = new JSONArray(queueJson);
                List<MusicService.Track> list = new ArrayList<>();
                for (int k = 0; k < arr.length(); k++) {
                    JSONObject o = arr.getJSONObject(k);
                    list.add(new MusicService.Track(o.getString("uri"), o.optString("title", "เพลง")));
                }
                MusicService.pendingQueue = list;
                MusicService.pendingIndex = index;
                ((MainActivity) act).musicCommand(MusicService.A_PLAY_QUEUE, null);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface public void musicToggle() { ((MainActivity) act).musicCommand(MusicService.A_TOGGLE, null); }
        @JavascriptInterface public void musicNext() { ((MainActivity) act).musicCommand(MusicService.A_NEXT, null); }
        @JavascriptInterface public void musicPrev() { ((MainActivity) act).musicCommand(MusicService.A_PREV, null); }
        @JavascriptInterface public void musicStop() { ((MainActivity) act).musicCommand(MusicService.A_STOP, null); }

        @JavascriptInterface
        public void musicSeek(int ms) {
            Intent e = new Intent();
            e.putExtra("ms", ms);
            ((MainActivity) act).musicCommand(MusicService.A_SEEK, e);
        }

        @JavascriptInterface
        public void musicMode(boolean shuffle, int repeat) {
            MusicService.shuffle = shuffle;
            MusicService.repeat = repeat;
            ((MainActivity) act).musicCommand(MusicService.A_MODE, null);
        }

        @JavascriptInterface public String musicState() { return MusicService.stateJson(); }

        @JavascriptInterface
        public void releaseSong(String uri) {
            try { act.getContentResolver().releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void keepScreenOn(boolean on) {
            act.runOnUiThread(() -> {
                if (on) act.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else act.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface
        public void vibrate(int ms) {
            Vibrator v = (Vibrator) act.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null) return;
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
            else v.vibrate(ms);
        }
    }
}
