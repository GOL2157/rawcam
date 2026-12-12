package com.joshua.rawcam;

import android.Manifest;
import android.app.Activity;
import android.app.RecoverableSecurityException;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.IntentSender;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.Size;
import android.view.*;
import android.widget.*;

import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Full-screen viewer for every image directly inside DCIM/RawCam (subfolders such as _Trash are left out).
 * Swipe to move between photos, pinch or double-tap to zoom, see details, or delete.
 */
class Gallery extends FrameLayout {
    static final int READ_REQUEST = 2, WRITE_REQUEST = 3;
    private static final String FOLDER = "DCIM/RawCam/", TRASH = "DCIM/RawCam/_Trash/";
    private static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;

    private static final class Photo {
        Uri uri;
        String name;
        long size, time;   // Bytes, milliseconds
        int width, height;
    }

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService loader = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final List<Photo> photos = new ArrayList<>();
    private int index, listing;
    private volatile int showing;   // Read by the loader, to skip pictures already swiped past
    private boolean asked;

    private final Zoom picture;
    private final TextView title, subtitle, count, status, hint, details;
    private final ScrollView detailsPanel;
    private final FrameLayout deletePanel;
    private final TextView deleteName;

    private Photo pending;          // Photo waiting for the system to allow a change
    private boolean pendingPermanent;

    Gallery(Activity a) {
        super(a);
        activity = a;
        setBackgroundColor(Color.BLACK);
        setClickable(true);   // Nothing falls through to the camera controls

        picture = new Zoom(a);
        addView(picture, new LayoutParams(-1, -1));

        status = text(15, 0xff9a9a9a);
        status.setGravity(Gravity.CENTER);
        addView(status, new LayoutParams(-2, -2, Gravity.CENTER));

        LinearLayout bar = new LinearLayout(a);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(10), dp(12), dp(16));
        bar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xbb000000, 0}));
        bar.addView(new Icon(a, 0, "Close", v -> close()), new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout names = new LinearLayout(a);
        names.setOrientation(LinearLayout.VERTICAL);
        title = text(15, 0xfff2f2f2);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        subtitle = text(12, 0xb3ffffff);
        subtitle.setSingleLine(true);
        subtitle.setEllipsize(TextUtils.TruncateAt.END);
        names.addView(title);
        names.addView(subtitle);
        LinearLayout.LayoutParams nl = new LinearLayout.LayoutParams(0, -2, 1);
        nl.setMargins(dp(10), 0, dp(8), 0);
        bar.addView(names, nl);
        bar.addView(new Icon(a, 1, "Delete", v -> askDelete()), new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout.LayoutParams il = new LinearLayout.LayoutParams(dp(40), dp(40));
        il.leftMargin = dp(6);
        bar.addView(new Icon(a, 2, "Details", v -> toggleDetails()), il);
        count = text(12, 0xffbbbbbb);
        count.setPadding(dp(8), 0, 0, 0);
        bar.addView(count);
        addView(bar, new LayoutParams(-1, -2, Gravity.TOP));

        hint = text(12, 0xfff2f2f2);
        hint.setText("Only photos this install may read are shown. Tap to allow all photos.");
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(14), dp(8), dp(14), dp(8));
        hint.setBackground(box(0xcc1b2030, 0, 99));
        hint.setOnClickListener(v -> requestRead());
        LayoutParams hl = new LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hl.setMargins(dp(16), 0, dp(16), dp(20));
        addView(hint, hl);

        details = text(14, 0xfff2f2f2);
        details.setPadding(dp(18), dp(8), dp(18), dp(18));
        detailsPanel = new ScrollView(a);
        detailsPanel.setBackgroundColor(0xee111111);
        detailsPanel.setClickable(true);
        detailsPanel.addView(details);
        detailsPanel.setVisibility(GONE);
        LayoutParams pl = new LayoutParams(dp(260), -1, Gravity.RIGHT);
        pl.topMargin = dp(68);
        addView(detailsPanel, pl);

        deletePanel = new FrameLayout(a);
        deletePanel.setBackgroundColor(0xaa000000);
        deletePanel.setOnClickListener(v -> deletePanel.setVisibility(GONE));
        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        card.setPadding(dp(18), dp(16), dp(18), dp(18));
        card.setBackground(box(0xff0d1016, 0xff2d3748, 16));
        TextView heading = text(18, 0xfff2f2f2);
        heading.setText("Delete this photo?");
        card.addView(heading);
        deleteName = text(12, 0xff9a9a9a);
        deleteName.setPadding(0, dp(2), 0, dp(6));
        card.addView(deleteName);
        choice(card, "Delete temporarily", "Moves it to the _Trash folder, so you can restore it", false, () -> delete(false));
        choice(card, "Delete permanently", "Removes it from storage. This can’t be undone", true, () -> delete(true));
        choice(card, "Cancel", null, false, () -> { });
        deletePanel.addView(card, new LayoutParams(dp(300), -2, Gravity.CENTER));
        deletePanel.setVisibility(GONE);
        addView(deletePanel, new LayoutParams(-1, -1));

        setVisibility(GONE);
    }

    // ---------- open / close ----------

    boolean isOpen() { return getVisibility() == VISIBLE; }

    /** Opens on the newest photo. */
    void open() {
        setVisibility(VISIBLE);
        detailsPanel.setVisibility(GONE);
        deletePanel.setVisibility(GONE);
        photos.clear();
        index = 0;
        show();
        status.setText("Opening…");
        if (!canReadAll() && !asked) requestRead();
        refresh();
    }

    void close() {
        setVisibility(GONE);
        showing++;
        listing++;
        picture.set(null);
    }

    /** Back button: closes the top-most layer. */
    void back() {
        if (deletePanel.getVisibility() == VISIBLE) deletePanel.setVisibility(GONE);
        else if (detailsPanel.getVisibility() == VISIBLE) detailsPanel.setVisibility(GONE);
        else close();
    }

    /** Turns the gallery to match how the phone is held (the activity itself stays in portrait). */
    void turn(int held, int w, int h) {
        boolean side = held == 90 || held == 270;
        setLayoutParams(side ? new LayoutParams(h, w, Gravity.CENTER) : new LayoutParams(-1, -1));
        setRotation(-held);
    }

    private boolean canReadAll() {
        String p = Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE;
        return activity.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRead() {
        asked = true;
        String[] p = Build.VERSION.SDK_INT >= 34
                ? new String[]{Manifest.permission.READ_MEDIA_IMAGES, "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"}
                : new String[]{Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE};
        activity.requestPermissions(p, READ_REQUEST);
    }

    /** Reads the folder again, staying on the current photo (or its neighbour if it is gone). */
    void refresh() {
        if (!isOpen()) return;
        hint.setVisibility(canReadAll() ? GONE : VISIBLE);
        final int mine = ++listing;
        final ContentResolver r = activity.getContentResolver();
        new Thread(() -> {
            List<Photo> found = new ArrayList<>();
            String[] columns = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT};
            // LIKE without a wildcard: exactly this folder, so nothing from a subfolder
            try (Cursor c = r.query(IMAGES, columns, MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", new String[]{FOLDER},
                    MediaStore.MediaColumns.DATE_MODIFIED + " DESC, " + MediaStore.MediaColumns.DISPLAY_NAME + " DESC")) {
                while (c != null && c.moveToNext()) {
                    Photo p = new Photo();
                    p.uri = ContentUris.withAppendedId(IMAGES, c.getLong(0));
                    p.name = String.valueOf(c.getString(1));
                    p.size = c.getLong(2);
                    p.time = c.getLong(3) * 1000;
                    p.width = c.getInt(4);
                    p.height = c.getInt(5);
                    found.add(p);
                }
            } catch (Throwable t) { main.post(() -> toast("Cannot read the folder: " + t.getMessage())); }
            main.post(() -> {
                if (mine != listing || !isOpen()) return;
                Uri was = index < photos.size() ? photos.get(index).uri : null;
                photos.clear();
                photos.addAll(found);
                int at = -1;
                for (int i = 0; i < photos.size(); i++) if (photos.get(i).uri.equals(was)) at = i;
                boolean same = at >= 0 && picture.has();
                index = at >= 0 ? at : Math.max(0, Math.min(index, photos.size() - 1));
                if (same) labels(); else show();
            });
        }).start();
    }

    // ---------- showing a photo ----------

    private void step(int d) {
        if (photos.size() < 2) return;
        index = (index + d + photos.size()) % photos.size();
        show();
    }

    private void labels() {
        Photo p = photos.get(index);
        title.setText((isRaw(p.name) ? "RAW · " : "") + p.name);
        subtitle.setText(new SimpleDateFormat("EEE, MMM d yyyy · h:mm a", Locale.getDefault()).format(new Date(p.time))
                + " · " + extension(p.name) + " · " + String.format(Locale.US, "%.1f MB", p.size / 1048576.0));
        count.setText((index + 1) + " / " + photos.size());
    }

    private void show() {
        final int mine = ++showing;
        picture.set(null);
        if (photos.isEmpty()) {
            title.setText("");
            subtitle.setText("");
            count.setText("");
            details.setText("");
            status.setText("No photos in DCIM/RawCam");
            return;
        }
        labels();
        status.setText("Opening…");
        if (detailsPanel.getVisibility() == VISIBLE) loadDetails();
        final Photo p = photos.get(index);
        final ContentResolver r = activity.getContentResolver();
        loader.execute(() -> {
            if (mine != showing) return;
            // A small preview first, then the full picture
            try {
                Bitmap quick = r.loadThumbnail(p.uri, new Size(1024, 1024), null);
                main.post(() -> { if (mine == showing) { picture.set(quick); status.setText(""); } });
            } catch (Throwable ignored) { }
            try { Thread.sleep(150); } catch (InterruptedException ignored) { }
            if (mine != showing) return;   // Flipping through: don't develop pictures nobody is looking at
            try {
                Bitmap full = ImageDecoder.decodeBitmap(ImageDecoder.createSource(r, p.uri), (decoder, info, source) -> {
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight(), longest = Math.max(w, h);
                    if (longest > 4096) decoder.setTargetSize(Math.max(1, w * 4096 / longest), Math.max(1, h * 4096 / longest));
                });
                main.post(() -> { if (mine == showing) { picture.set(full); status.setText(""); } });
            } catch (Throwable t) {
                main.post(() -> { if (mine == showing && !picture.has()) status.setText("No preview\n" + p.name); });
            }
        });
    }

    // ---------- details ----------

    private void toggleDetails() {
        boolean open = detailsPanel.getVisibility() != VISIBLE && !photos.isEmpty();
        detailsPanel.setVisibility(open ? VISIBLE : GONE);
        if (open) loadDetails();
    }

    private void loadDetails() {
        final Photo p = photos.get(index);
        final ContentResolver r = activity.getContentResolver();
        details.setText("Reading…");
        new Thread(() -> {
            final android.text.SpannableStringBuilder s = new android.text.SpannableStringBuilder();
            row(s, "Name", p.name);
            row(s, "Format", extension(p.name));
            row(s, "Date", java.text.DateFormat.getDateTimeInstance().format(new Date(p.time)));
            row(s, "Size", String.format(Locale.US, "%.2f MB", p.size / 1048576.0));
            if (p.width > 0 && p.height > 0) row(s, "Resolution", p.width + " × " + p.height);
            row(s, "Folder", "DCIM/RawCam");
            try (ParcelFileDescriptor fd = r.openFileDescriptor(p.uri, "r")) {
                ExifInterface e = new ExifInterface(fd.getFileDescriptor());
                String make = e.getAttribute(ExifInterface.TAG_MAKE), model = e.getAttribute(ExifInterface.TAG_MODEL);
                row(s, "Camera", ((make == null ? "" : make + " ") + (model == null ? "" : model)).trim());
                row(s, "Date taken", e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
                double t = e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0);
                if (t > 0) row(s, "Shutter speed", t >= 1 ? String.format(Locale.US, "%.1f s", t) : "1/" + Math.round(1 / t) + " s");
                double f = e.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0);
                if (f > 0) row(s, "Aperture", String.format(Locale.US, "f/%.1f", f));
                row(s, "ISO", e.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS));
                double mm = e.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0);
                if (mm > 0) row(s, "Focal length", String.format(Locale.US, "%.1f mm", mm));
                int flash = e.getAttributeInt(ExifInterface.TAG_FLASH, -1);
                if (flash >= 0) row(s, "Flash", (flash & 1) != 0 ? "Fired" : "Did not fire");
                float[] gps = new float[2];
                if (e.getLatLong(gps)) row(s, "GPS", String.format(Locale.US, "%.5f, %.5f", gps[0], gps[1]));
                row(s, "Software", e.getAttribute(ExifInterface.TAG_SOFTWARE));
            } catch (Throwable ignored) { }
            main.post(() -> { if (index < photos.size() && photos.get(index) == p) details.setText(s); });
        }).start();
    }

    private static void row(android.text.SpannableStringBuilder s, String key, String value) {
        if (value == null || value.isEmpty()) return;
        int from = s.length();
        s.append(s.length() == 0 ? "" : "\n\n").append(key);
        s.setSpan(new android.text.style.ForegroundColorSpan(0xff9a9a9a), from, s.length(), 0);
        s.append('\n').append(value);
    }

    // ---------- delete ----------

    private void askDelete() {
        if (photos.isEmpty()) return;
        deleteName.setText(photos.get(index).name);
        deletePanel.setVisibility(VISIBLE);
    }

    private void delete(boolean permanent) {
        if (photos.isEmpty()) return;
        apply(photos.get(index), permanent, true);
    }

    /** Photos from an earlier install or another app need the system's permission: ask once, then run again. */
    private void apply(Photo p, boolean permanent, boolean mayAsk) {
        ContentResolver r = activity.getContentResolver();
        try {
            if (permanent) {
                if (r.delete(p.uri, null, null) == 0) throw new IllegalStateException("file not found");
            } else moveToTrash(r, p);
            toast((permanent ? "Deleted permanently: " : "Moved to Trash: ") + p.name);
            refresh();
            int gone = photos.indexOf(p);
            if (gone >= 0) {
                photos.remove(gone);
                if (gone < index || index >= photos.size()) index = Math.max(0, index - 1);
                show();
            }
        } catch (SecurityException e) {
            if (!mayAsk) { toast("Not allowed to change this photo"); return; }
            try {
                IntentSender ask;
                if (Build.VERSION.SDK_INT >= 30) ask = MediaStore.createWriteRequest(r, Collections.singletonList(p.uri)).getIntentSender();
                else if (e instanceof RecoverableSecurityException) ask = ((RecoverableSecurityException) e).getUserAction().getActionIntent().getIntentSender();
                else throw e;
                pending = p;
                pendingPermanent = permanent;
                activity.startIntentSenderForResult(ask, WRITE_REQUEST, null, 0, 0, 0);
            } catch (Exception x) { toast("Could not delete: " + x.getMessage()); }
        } catch (Exception e) { toast("Could not delete: " + e.getMessage()); }
    }

    /** Never overwrites: a name already in _Trash gets a number. */
    private void moveToTrash(ContentResolver r, Photo p) {
        int dot = p.name.lastIndexOf('.');
        String stem = dot < 0 ? p.name : p.name.substring(0, dot), end = dot < 0 ? "" : p.name.substring(dot);
        for (int n = 1; ; n++) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, TRASH);
            if (n > 1) v.put(MediaStore.MediaColumns.DISPLAY_NAME, stem + " (" + n + ")" + end);
            try {
                if (r.update(p.uri, v, null, null) == 0) throw new IllegalStateException("file not found");
                return;
            } catch (SecurityException e) {
                throw e;
            } catch (RuntimeException e) {
                if (n >= 20) throw e;
            }
        }
    }

    void writeAnswered(boolean allowed) {
        Photo p = pending;
        pending = null;
        if (p != null && allowed) apply(p, pendingPermanent, false);
    }

    // ---------- small parts ----------

    private static boolean isRaw(String name) { return extension(name).equals("DNG"); }
    private static String extension(String name) { return name.substring(name.lastIndexOf('.') + 1).toUpperCase(Locale.US); }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    private void toast(String s) { Toast.makeText(activity, s, Toast.LENGTH_SHORT).show(); }

    private TextView text(int sp, int color) {
        TextView t = new TextView(getContext());
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private GradientDrawable box(int fill, int line, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        if (line != 0) d.setStroke(dp(1), line);
        d.setCornerRadius(dp(radius));
        return d;
    }

    private void choice(LinearLayout card, String label, String note, boolean danger, Runnable action) {
        android.text.SpannableStringBuilder s = new android.text.SpannableStringBuilder(label);
        if (note != null) {
            s.append('\n').append(note);
            s.setSpan(new android.text.style.RelativeSizeSpan(.8f), label.length(), s.length(), 0);
            s.setSpan(new android.text.style.ForegroundColorSpan(0xff9a9a9a), label.length(), s.length(), 0);
        }
        TextView b = text(15, danger ? 0xffff8a7e : 0xfff2f2f2);
        b.setText(s);
        b.setGravity(note == null ? Gravity.CENTER : Gravity.LEFT);
        b.setPadding(dp(14), dp(11), dp(14), dp(11));
        b.setBackground(box(danger ? 0x1aff6f61 : 0x0dffffff, danger ? 0x55ff6f61 : 0xff2d3748, 12));
        b.setOnClickListener(v -> { deletePanel.setVisibility(GONE); action.run(); });
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-1, -2);
        l.topMargin = dp(8);
        card.addView(b, l);
    }

    /** Round button with a line icon: 0 = close, 1 = trash, 2 = info. */
    private static final class Icon extends View {
        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Icon(Activity a, int kind, String label, OnClickListener click) {
            super(a);
            this.kind = kind;
            setContentDescription(label);
            setOnClickListener(click);
        }

        @Override protected void onDraw(Canvas c) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x26ffffff);
            c.drawCircle(getWidth() / 2f, getHeight() / 2f, getWidth() / 2f, paint);
            c.translate(getWidth() / 4f, getHeight() / 4f);
            c.scale(getWidth() / 48f, getHeight() / 48f);   // The icon is drawn on a 24 x 24 grid
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.7f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(0xfff2f2f2);
            Path p = new Path();
            if (kind == 0) {
                p.moveTo(6.5f, 6.5f); p.lineTo(17.5f, 17.5f);
                p.moveTo(17.5f, 6.5f); p.lineTo(6.5f, 17.5f);
            } else if (kind == 1) {
                p.moveTo(4, 7); p.lineTo(20, 7);
                p.moveTo(9.5f, 7); p.lineTo(9.5f, 4.8f); p.lineTo(14.5f, 4.8f); p.lineTo(14.5f, 7);
                p.moveTo(6.5f, 7); p.lineTo(7.4f, 20); p.lineTo(16.6f, 20); p.lineTo(17.5f, 7);
                p.moveTo(10, 11); p.lineTo(10, 16.5f);
                p.moveTo(14, 11); p.lineTo(14, 16.5f);
            } else {
                p.addCircle(12, 12, 8.5f, Path.Direction.CW);
                p.moveTo(12, 11); p.lineTo(12, 16.5f);
                p.moveTo(12, 7.8f); p.lineTo(12.01f, 7.8f);
            }
            c.drawPath(p, paint);
        }
    }

    /** The picture: fits the screen; pinch or double-tap zooms (up to 6x), drag pans, swipe changes photo. */
    private final class Zoom extends View {
        private Bitmap bitmap;
        private float z = 1, tx, ty, downX, downY, lastX, lastY;
        private boolean multi;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final ScaleGestureDetector pinch;
        private final GestureDetector taps;

        Zoom(Activity a) {
            super(a);
            pinch = new ScaleGestureDetector(a, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector d) {
                    zoomTo(z * d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                    return true;
                }
            });
            pinch.setQuickScaleEnabled(false);
            taps = new GestureDetector(a, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDoubleTap(MotionEvent e) {
                    zoomTo(z > 1 ? 1 : 2.5f, e.getX(), e.getY());
                    return true;
                }
            });
        }

        /** A sharper version of the same photo keeps the zoom; a new photo starts fitted. */
        void set(Bitmap b) {
            if (b == null) { z = 1; tx = ty = 0; }
            bitmap = b;
            invalidate();
        }

        boolean has() { return bitmap != null; }

        private void zoomTo(float to, float x, float y) {
            to = Math.max(1, Math.min(6, to));
            float fx = x - getWidth() / 2f, fy = y - getHeight() / 2f;
            tx = fx - (fx - tx) * to / z;
            ty = fy - (fy - ty) * to / z;
            z = to;
            clamp();
            invalidate();
        }

        /** The picture can't be dragged off the screen. */
        private void clamp() {
            if (bitmap == null || z <= 1) { tx = ty = 0; return; }
            float s = fit() * z;
            float mx = Math.max(0, (bitmap.getWidth() * s - getWidth()) / 2), my = Math.max(0, (bitmap.getHeight() * s - getHeight()) / 2);
            tx = Math.max(-mx, Math.min(mx, tx));
            ty = Math.max(-my, Math.min(my, ty));
        }

        private float fit() { return Math.min(getWidth() / (float) bitmap.getWidth(), getHeight() / (float) bitmap.getHeight()); }

        @Override protected void onDraw(Canvas c) {
            if (bitmap == null) return;
            float s = fit() * z;
            c.translate(getWidth() / 2f + tx, getHeight() / 2f + ty);
            c.scale(s, s);
            c.drawBitmap(bitmap, -bitmap.getWidth() / 2f, -bitmap.getHeight() / 2f, paint);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            pinch.onTouchEvent(e);
            taps.onTouchEvent(e);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = lastX = e.getX();
                    downY = lastY = e.getY();
                    multi = false;
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    multi = true;   // After a pinch, the remaining finger never swipes
                    break;
                case MotionEvent.ACTION_POINTER_UP: {
                    int stays = e.getActionIndex() == 0 ? 1 : 0;
                    lastX = e.getX(stays);
                    lastY = e.getY(stays);
                    break;
                }
                case MotionEvent.ACTION_MOVE:
                    if (z > 1 && !pinch.isInProgress() && e.getPointerCount() == 1) {
                        tx += e.getX() - lastX;
                        ty += e.getY() - lastY;
                        clamp();
                        invalidate();
                    }
                    lastX = e.getX();
                    lastY = e.getY();
                    break;
                case MotionEvent.ACTION_UP: {
                    float dx = e.getX() - downX, dy = e.getY() - downY;
                    if (!multi && z == 1 && Math.abs(dx) > dp(60) && Math.abs(dx) > Math.abs(dy)) step(dx < 0 ? 1 : -1);
                    break;
                }
                default:
            }
            return true;
        }
    }
}
