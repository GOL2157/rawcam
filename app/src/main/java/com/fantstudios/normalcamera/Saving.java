package com.fantstudios.normalcamera;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Where photos are saved and how they are named. */
final class Saving {
    static final String[] BASES = {"DCIM", "Pictures"};                 // The only places Android lets an app publish images
    static final String DEFAULT_FOLDER = "RawCam";
    private static final String[] PATTERNS = {"yyyyMMdd_HHmmss_SSS", "yyyyMMdd_HHmmss", "yyyy-MM-dd_HH-mm-ss"};
    static final int NUMBER = 3;                                        // The format after the date patterns: 0001, 0002, ...

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("saving", Context.MODE_PRIVATE); }

    static int base(Context c) { return Math.max(0, Math.min(BASES.length - 1, prefs(c).getInt("base", 0))); }
    static String sub(Context c) { return prefs(c).getString("folder", DEFAULT_FOLDER); }
    static String prefix(Context c) { return prefs(c).getString("prefix", ""); }
    static int format(Context c) { return Math.max(0, Math.min(NUMBER, prefs(c).getInt("format", 0))); }

    /** For example DCIM/RawCam, without a slash at the end. */
    static String folder(Context c) { return BASES[base(c)] + "/" + sub(c); }

    static void store(Context c, int base, String folder, String prefix, int format) {
        prefs(c).edit().putInt("base", base).putString("folder", cleanFolder(folder))
                .putString("prefix", clean(prefix)).putInt("format", format).apply();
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

    static String cleanFolder(String s) {
        StringBuilder out = new StringBuilder();
        for (String part : s.split("/")) {
            String p = clean(part).trim();
            if (p.isEmpty()) continue;
            if (out.length() > 0) out.append('/');
            out.append(p);
        }
        return out.length() == 0 ? DEFAULT_FOLDER : out.toString();
    }

    /** Makes text safe for SQL LIKE ... ESCAPE '\', so that _ and % are ordinary characters. */
    static String like(String s) { return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_"); }
}
