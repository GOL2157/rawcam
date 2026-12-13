package com.fantstudios.normalcamera;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Where photos are saved and how they are named. */
final class Saving {
    static final String DEFAULT_FOLDER = "DCIM/Normal Camera";
    private static final String[] PATTERNS = {"yyyyMMdd_HHmmss_SSS", "yyyyMMdd_HHmmss", "yyyy-MM-dd_HH-mm-ss"};
    static final int NUMBER = 3;                                        // The format after the date patterns: 0001, 0002, ...

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("saving", Context.MODE_PRIVATE); }

    static String prefix(Context c) { return prefs(c).getString("prefix", ""); }
    static int format(Context c) { return Math.max(0, Math.min(NUMBER, prefs(c).getInt("format", 0))); }
    /** For example DCIM/Normal Camera, without a slash at the end. */
    static String folder(Context c) { return prefs(c).getString("dir", DEFAULT_FOLDER); }

    static void storeFolder(Context c, String folder) { prefs(c).edit().putString("dir", folder).apply(); }
    static void storePrefix(Context c, String prefix) { prefs(c).edit().putString("prefix", clean(prefix)).apply(); }
    static void storeFormat(Context c, int format) { prefs(c).edit().putInt("format", format).apply(); }

    /**
     * The folder chosen in Files, as a MediaStore path, or null when photos cannot be saved there. The id looks like
     * "primary:DCIM/Trip". Android only lets an app publish images inside DCIM and Pictures.
     */
    static String fromTree(String id) {
        if (id == null || !id.startsWith("primary:")) return null;
        String path = id.substring("primary:".length());
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        boolean allowed = path.equals("DCIM") || path.equals("Pictures") || path.startsWith("DCIM/") || path.startsWith("Pictures/");
        return allowed ? path : null;
    }

    /** The name, without extension, for the next photo. */
    static synchronized String nextName(Context c) {
        int format = format(c);
        int number = 0;
        if (format == NUMBER) {
            number = prefs(c).getInt("count", 0) + 1;
            prefs(c).edit().putInt("count", number).apply();
        }
        return name(prefix(c), format, new Date(), number);
    }

    static String name(String prefix, int format, Date date, int number) {
        String stem = format == NUMBER ? String.format(Locale.US, "%04d", number)
                : new SimpleDateFormat(PATTERNS[format], Locale.US).format(date);
        String p = clean(prefix);
        if (p.isEmpty()) return stem;
        return p + (p.endsWith("_") || p.endsWith("-") || p.endsWith(" ") ? "" : "_") + stem;
    }

    /** Drops characters a file name cannot have, and leading dots (they would hide the file). */
    static String clean(String s) {
        String out = s.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "").replaceAll("^[.\\s]+", "");
        return out.length() > 40 ? out.substring(0, 40) : out;
    }

    /** Makes text safe for SQL LIKE ... ESCAPE '\', so that _ and % are ordinary characters. */
    static String like(String s) { return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_"); }
}
