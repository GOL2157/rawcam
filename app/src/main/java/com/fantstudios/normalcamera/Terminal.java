package com.fantstudios.normalcamera;

import android.app.Activity;
import android.app.Dialog;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Hidden terminal. Built-ins: help, ls, dcraw / dcraw_emu, clear, exit.
 * Anything else is passed to the Android shell inside the app's own sandbox.
 */
final class Terminal {
    private final String ROOT;   // The chosen save folder
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();

    private final Activity a;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<String> history = new ArrayList<>();
    private int historyPos;
    private Dialog dialog;
    private TextView log;
    private ScrollView scroll;
    private EditText input;
    private volatile Process running;

    Terminal(Activity activity) { a = activity; ROOT = Saving.folder(activity); }

    private int dp(int v) { return Math.round(v * a.getResources().getDisplayMetrics().density); }

    @SuppressWarnings("deprecation")   // Still the right choice here: it keeps the input line above the keyboard
    void show() {
        dialog = new Dialog(a, android.R.style.Theme_Material_NoActionBar_Fullscreen);
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.BLACK);
        box.setPadding(dp(8), dp(24), dp(8), dp(8));

        scroll = new ScrollView(a);
        log = new TextView(a);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(12);
        log.setTextColor(0xFF33FF66);
        log.setTextIsSelectable(true);
        scroll.addView(log);
        box.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout row = new LinearLayout(a);
        row.setGravity(Gravity.CENTER_VERTICAL);
        input = new EditText(a);
        input.setTypeface(Typeface.MONOSPACE);
        input.setTextSize(14);
        input.setTextColor(Color.WHITE);
        input.setHint("$");
        input.setHintTextColor(0xFF777777);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener((v, action, event) -> { submit(); return true; });
        row.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(small("↑", v -> recall()), new LinearLayout.LayoutParams(dp(44), dp(44)));
        row.addView(small("STOP", v -> { Process p = running; if (p != null) p.destroy(); }),
                new LinearLayout.LayoutParams(dp(64), dp(44)));
        box.addView(row, new LinearLayout.LayoutParams(-1, -2));

        dialog.setContentView(box);
        dialog.show();
        print("Normal Camera terminal. Type help.");
        input.requestFocus();
    }

    private Button small(String text, android.view.View.OnClickListener click) {
        Button b = new Button(a);
        b.setText(text);
        b.setTextSize(12);
        b.setAllCaps(false);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(0xFF222222);
        b.setOnClickListener(click);
        return b;
    }

    private void recall() {
        if (history.isEmpty()) return;
        historyPos = Math.max(0, historyPos - 1);
        input.setText(history.get(historyPos));
        input.setSelection(input.length());
    }

    private void print(String s) {
        ui.post(() -> {
            log.append(s + "\n");
            if (log.length() > 60000) log.setText(log.getText().subSequence(30000, log.length()));
            scroll.post(() -> scroll.fullScroll(android.view.View.FOCUS_DOWN));
        });
    }

    private void submit() {
        String line = input.getText().toString().trim();
        input.setText("");
        if (line.isEmpty()) return;
        history.add(line);
        historyPos = history.size();
        print("$ " + line);
        WORKER.execute(() -> {
            try { run(line); } catch (Throwable t) { print("error: " + t); }
        });
    }

    // ---------- commands ----------

    private void run(String line) throws Exception {
        // A pasted "dcraw_emu ... | magick ..." works: the magick stage is built in.
        int bar = line.indexOf('|');
        if (bar >= 0 && line.substring(bar + 1).trim().startsWith("magick")) {
            print("(magick step is built in: sRGB curve, 16-bit PNG)");
            line = line.substring(0, bar).trim();
        }
        List<String> t = split(line);
        if (t.isEmpty()) return;
        switch (t.get(0)) {
            case "help": help(); break;
            case "clear": ui.post(() -> log.setText("")); break;
            case "exit": ui.post(() -> dialog.dismiss()); break;
            case "ls": {
                List<String> names = photos();
                if (names.isEmpty()) print("(no photos from this app in " + ROOT + ")");
                for (String n : names) print(n);
                break;
            }
            case "dcraw":
            case "dcraw_emu": dcraw(t.subList(1, t.size())); break;
            default: shell(line);
        }
    }

    private void help() {
        print("help              this text");
        print("ls                photos in " + ROOT + " (made by this app)");
        print("dcraw [options] files...   develop DNGs to PNG, saved next to the DNG as NAME_dcraw.png");
        print("                  files: names, wildcards like *.dng, or all");
        print("                  options: -4 -6 -W -w -a +M -M -j -h -c f -q n -o n -H n");
        print("                  -g p ts -b f -n f -k n -S n -t n -m n -r a b c d  --linear");
        print("                  -4 output is sRGB encoded like your magick step; --linear keeps it linear.");
        print("                  no options = dcraw_emu defaults (8-bit PNG)");
        print("your recipe:      dcraw -4 -W +M -j -c 0 -w -q 11 -o 1 *.dng");
        print("clear, exit       other commands run in the Android shell (inside this app's sandbox)");
    }

    private void dcraw(List<String> tokens) {
        List<String> flags = new ArrayList<>(), patterns = new ArrayList<>();
        for (String s : tokens) {
            String l = s.toLowerCase(Locale.US);
            if (l.endsWith(".dng") || s.contains("*") || s.contains("?") || l.equals("all")) patterns.add(s);
            else flags.add(s);
        }
        if (patterns.isEmpty()) { print("usage: dcraw [options] file.dng | *.dng | all"); return; }
        List<String> dngs = new ArrayList<>();
        for (String n : photos()) if (n.toLowerCase(Locale.US).endsWith(".dng")) dngs.add(n);
        Set<String> files = new LinkedHashSet<>();
        for (String p : patterns) {
            String regex = p.equalsIgnoreCase("all") ? ".*"
                    : java.util.regex.Pattern.quote(p).replace("*", "\\E.*\\Q").replace("?", "\\E.\\Q");
            int before = files.size();
            for (String n : dngs) if (n.matches("(?i)" + regex)) files.add(n);
            if (files.size() == before) print("no match: " + p);
        }
        int done = 0;
        for (String name : files) {
            File in = new File(a.getCacheDir(), "term_" + name);
            String base = name.substring(0, name.length() - 4);
            File out = new File(a.getCacheDir(), "term_" + base + ".png");
            try {
                Uri uri = uriOf(name);
                if (uri == null) { print(name + ": not found"); continue; }
                try (InputStream is = a.getContentResolver().openInputStream(uri);
                     java.io.FileOutputStream os = new java.io.FileOutputStream(in)) {
                    copy(is, os);
                }
                long start = System.nanoTime();
                String error = Raw.convertArgs(in.getPath(), out.getPath(), flags.toArray(new String[0]));
                if (error != null) { print(name + ": " + error); if (error.startsWith("unsupported") || error.startsWith("missing")) return; continue; }
                String saved = base + "_dcraw.png";
                publish(out, saved);
                print(String.format(Locale.US, "%s -> %s  (%.1f s)", name, saved, (System.nanoTime() - start) / 1e9));
                done++;
            } catch (Throwable t) {
                print(name + ": " + t.getMessage());
            } finally {
                in.delete();
                out.delete();
            }
        }
        print("done: " + done + " of " + files.size());
    }

    private void shell(String line) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", line)
                    .directory(a.getFilesDir()).redirectErrorStream(true);
            pb.environment().put("HOME", a.getFilesDir().getPath());
            Process p = pb.start();
            running = p;
            Runnable kill = p::destroy;
            ui.postDelayed(kill, 120_000);
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                for (String l; (l = r.readLine()) != null; ) print(l);
            }
            int code = p.waitFor();
            ui.removeCallbacks(kill);
            if (code != 0) print("[exit " + code + "]");
        } catch (Exception e) {
            print(String.valueOf(e.getMessage()));
        } finally {
            running = null;
        }
    }

    // ---------- helpers ----------

    private List<String> photos() {
        List<String> names = new ArrayList<>();
        try (Cursor c = a.getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.MediaColumns.DISPLAY_NAME},
                MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? ESCAPE '\\'", new String[]{Saving.like(ROOT) + "/%"},
                MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
            while (c != null && c.moveToNext()) names.add(c.getString(0));
        }
        return names;
    }

    private Uri uriOf(String name) {
        try (Cursor c = a.getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? ESCAPE '\\'",
                new String[]{name, Saving.like(ROOT) + "/%"}, null)) {
            if (c != null && c.moveToFirst())
                return ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0));
        }
        return null;
    }

    private void publish(File png, String name) throws Exception {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, ROOT);
        Uri uri = a.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
        try (OutputStream os = a.getContentResolver().openOutputStream(uri);
             FileInputStream is = new FileInputStream(png)) {
            copy(is, os);
        } catch (Exception e) {
            a.getContentResolver().delete(uri, null, null);
            throw e;
        }
    }

    private static void copy(InputStream in, OutputStream out) throws java.io.IOException {
        byte[] buffer = new byte[1 << 16];
        for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
    }

    /** Splits on spaces; single or double quotes group words. */
    private static List<String> split(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        boolean has = false;
        for (char c : line.toCharArray()) {
            if (quote != 0) { if (c == quote) quote = 0; else cur.append(c); }
            else if (c == '"' || c == '\'') { quote = c; has = true; }
            else if (Character.isWhitespace(c)) { if (cur.length() > 0 || has) out.add(cur.toString()); cur.setLength(0); has = false; }
            else cur.append(c);
        }
        if (cur.length() > 0 || has) out.add(cur.toString());
        return out;
    }
}
