package com.fantstudios.normalcamera;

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
 * Swipe or tap the thumbnails to move between photos, pinch or double-tap to zoom, tap to hide the controls,
 * rotate (remembered per photo, the file is not changed), see details, or delete.
 */
class Gallery extends FrameLayout {
    static final int READ_REQUEST = 4, WRITE_REQUEST = 3;
    private String folder = "DCIM/RawCam/";   // The chosen save folder, read again on every refresh
    private static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    private static final int ACCENT = 0xff4f8ef7, INK = 0xfff2f4f8, MUTED = 0xff9aa4b8, SHEET = 0xff0e121b, DANGER = 0xffff8a7e;
    private static final int LEFT_TURN = 0, RIGHT_TURN = 1, INFO = 2, TRASH_CAN = 3, CROSS = 4, APERTURE = 5, SUN = 6;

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
    private final TextView title, subtitle, badge, fileLine, status, hint;
    private final LinearLayout top, bottom, detailRows;
    private final Filmstrip strip;
    private final TextView shutterValue, isoValue;
    // Held sideways: file info and shutter / ISO (small) on the left, the buttons on the right. Held upright: all of it at the bottom.
    private LinearLayout sideLeft, sideRight, actionsRow, landSettings;
    private TextView landName, landMeta, landShutter, landIso;
    private boolean landscape, settingsOn;
    private final java.util.Map<Uri, DngInfo.Info> infos = new java.util.concurrent.ConcurrentHashMap<>();   // What each DNG says about itself
    private final LinearLayout settingsRow;   // Shutter and ISO cards: only shown for a DNG
    private final FrameLayout detailsPanel, deletePanel;
    private final TextView deleteName;
    private final android.content.SharedPreferences turns;   // Quarter turns chosen by hand, by file name
    private float chrome = 1;                                // 1 = controls shown, 0 = picture only
    private android.animation.ValueAnimator fade;

    private Photo pending;          // Photo waiting for the system to allow a change
    private boolean pendingPermanent;

    Gallery(Activity a) {
        super(a);
        activity = a;
        turns = a.getSharedPreferences("rotation", Activity.MODE_PRIVATE);
        setBackgroundColor(Color.BLACK);
        setClickable(true);   // Nothing falls through to the camera controls

        picture = new Zoom(a);
        addView(picture, new LayoutParams(-1, -1));

        status = text(15, MUTED);
        status.setGravity(Gravity.CENTER);
        addView(status, new LayoutParams(-2, -2, Gravity.CENTER));

        // Top: close, when it was taken, format
        top = new LinearLayout(a);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(16), dp(14), dp(16), dp(22));
        top.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xd9000000, 0}));
        top.addView(new Icon(a, CROSS, "Close", v -> close()), new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout when = new LinearLayout(a);
        when.setOrientation(LinearLayout.VERTICAL);
        title = text(19, INK);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        subtitle = text(13, MUTED);
        when.addView(title);
        when.addView(subtitle);
        LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(0, -2, 1);
        wl.setMargins(dp(14), 0, dp(10), 0);
        top.addView(when, wl);
        badge = text(12, INK);
        badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        badge.setPadding(dp(11), dp(5), dp(11), dp(5));
        top.addView(badge);
        addView(top, new LayoutParams(-1, -2, Gravity.TOP));

        // Bottom: file name, thumbnails, actions
        bottom = new LinearLayout(a);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(0, dp(18), 0, dp(14));
        bottom.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0xf2000000, 0xb3000000, 0}));
        hint = text(12, INK);
        hint.setText("Some photos may be hidden. Tap to allow all photos.");
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(14), dp(8), dp(14), dp(8));
        hint.setBackground(box(0xcc1b2744, ACCENT, 99));
        hint.setOnClickListener(v -> requestRead());
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(-2, -2);
        hl.gravity = Gravity.CENTER_HORIZONTAL;
        hl.bottomMargin = dp(10);
        bottom.addView(hint, hl);
        fileLine = text(12, MUTED);
        fileLine.setTypeface(Typeface.MONOSPACE);
        fileLine.setGravity(Gravity.CENTER);
        fileLine.setPadding(dp(16), 0, dp(16), 0);
        bottom.addView(fileLine, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout settings = new LinearLayout(a);
        settingsRow = settings;
        settings.setPadding(dp(16), dp(6), dp(16), 0);
        settings.setVisibility(GONE);
        shutterValue = setting(settings, APERTURE, "SHUTTER", 0xff4f8ef7);
        isoValue = setting(settings, SUN, "ISO", 0xffffd24a);
        bottom.addView(settings, new LinearLayout.LayoutParams(-1, -2));
        strip = new Filmstrip(a, false);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-1, dp(60));
        sl.setMargins(0, dp(12), 0, dp(12));
        bottom.addView(strip, sl);
        LinearLayout actions = new LinearLayout(a);
        actionsRow = actions;
        actions.setPadding(dp(12), 0, dp(12), 0);
        action(actions, LEFT_TURN, "Rotate left", INK, () -> rotate(-1));
        action(actions, RIGHT_TURN, "Rotate right", INK, () -> rotate(1));
        action(actions, INFO, "Details", INK, this::openDetails);
        action(actions, TRASH_CAN, "Delete", DANGER, this::askDelete);
        bottom.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        addView(bottom, new LayoutParams(-1, -2, Gravity.BOTTOM));

        // Phone held sideways: small file info on the left, the buttons on the right, so the picture is left alone
        sideLeft = new LinearLayout(a);
        sideLeft.setOrientation(LinearLayout.VERTICAL);
        sideLeft.setPadding(dp(8), dp(6), dp(8), dp(6));
        sideLeft.setBackground(box(0x33000000, 0, 12));   // Semi-transparent: the picture shows through
        landName = text(8, Color.WHITE);   // White, with a faint shadow so it reads over any photo
        landName.setTypeface(Typeface.MONOSPACE);
        landName.setShadowLayer(dp(2), 0, 0, 0x99000000);
        landMeta = text(8, Color.WHITE);
        landMeta.setTypeface(Typeface.MONOSPACE);
        landMeta.setShadowLayer(dp(2), 0, 0, 0x99000000);
        sideLeft.addView(landName, new LinearLayout.LayoutParams(dp(92), -2));
        sideLeft.addView(landMeta, new LinearLayout.LayoutParams(dp(92), -2));
        landSettings = new LinearLayout(a);
        landSettings.setOrientation(LinearLayout.VERTICAL);
        landSettings.setPadding(0, dp(6), 0, 0);
        landShutter = tiny(landSettings, "SHUTTER", 0xff4f8ef7);
        landIso = tiny(landSettings, "ISO", 0xffffd24a);
        sideLeft.addView(landSettings, new LinearLayout.LayoutParams(-2, -2));
        LayoutParams ll = new LayoutParams(-2, -2, Gravity.START | Gravity.CENTER_VERTICAL);
        ll.leftMargin = dp(8);
        addView(sideLeft, ll);
        fileLine.addTextChangedListener(watch(t -> {
            int nl = t.indexOf('\n');
            landName.setText((nl < 0 ? t : t.substring(0, nl)).replace("_", "_\u200b"));   // May wrap after each underscore
            landMeta.setText(nl < 0 ? "" : t.substring(nl + 1).replace(" · ", "\n"));
        }));
        shutterValue.addTextChangedListener(watch(t -> landShutter.setText(t)));
        isoValue.addTextChangedListener(watch(t -> landIso.setText(t)));
        // Held sideways, the right edge holds the buttons and, beside them, the thumbnails scrolling up and down
        LinearLayout buttons = new LinearLayout(a);
        buttons.setOrientation(LinearLayout.VERTICAL);
        sideButton(buttons, LEFT_TURN, "Rotate left", INK, () -> rotate(-1));
        sideButton(buttons, RIGHT_TURN, "Rotate right", INK, () -> rotate(1));
        sideButton(buttons, INFO, "Details", INK, this::openDetails);
        sideButton(buttons, TRASH_CAN, "Delete", DANGER, this::askDelete);
        vstrip = new Filmstrip(a, true);
        vstrip.setBackground(box(0x33000000, 0, 12));
        sideRight = new LinearLayout(a);
        sideRight.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-2, -2);
        bl.gravity = Gravity.CENTER_VERTICAL;
        sideRight.addView(buttons, bl);
        LinearLayout.LayoutParams vl = new LinearLayout.LayoutParams(dp(64), -1);
        vl.leftMargin = dp(6);
        sideRight.addView(vstrip, vl);
        LayoutParams rl = new LayoutParams(-2, -1, Gravity.END);
        rl.rightMargin = dp(8);
        rl.topMargin = dp(8);       // The thumbnails run right up to the top; the file-type badge sits beside them
        rl.bottomMargin = dp(8);
        addView(sideRight, rl);
        applyLayout();
        OnLayoutChangeListener moved = (v, l, t, r, b, ol, ot, or, ob) -> picture.invalidate();
        top.addOnLayoutChangeListener(moved);
        bottom.addOnLayoutChangeListener(moved);
        sideLeft.addOnLayoutChangeListener(moved);
        sideRight.addOnLayoutChangeListener(moved);

        // Sheets that rise from the bottom
        LinearLayout info = sheetCard("Details");
        detailRows = new LinearLayout(a);
        detailRows.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(a);
        scroll.addView(detailRows);
        info.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
        detailsPanel = sheet(info, -2);

        LinearLayout card = sheetCard("Delete this photo?");
        deleteName = text(12, MUTED);
        deleteName.setTypeface(Typeface.MONOSPACE);
        card.addView(deleteName);
        choice(card, "Delete temporarily", "Moves it to the _Trash folder, so you can restore it", false, () -> delete(false));
        choice(card, "Delete permanently", "Removes it from storage. This can’t be undone", true, () -> delete(true));
        choice(card, "Cancel", null, false, () -> { });
        deletePanel = sheet(card, -2);

        setVisibility(GONE);
    }

    /** A card with a tinted icon, a small caption and the value. */
    private TextView setting(LinearLayout row, int icon, String caption, int tint) {
        LinearLayout card = new LinearLayout(getContext());
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(6), dp(4), dp(8), dp(4));
        card.setBackground(box(0x1affffff, (tint & 0xffffff) | 0x55000000, 12));
        FrameLayout badge = new FrameLayout(getContext());
        badge.setBackground(box((tint & 0xffffff) | 0x26000000, 0, 99));
        badge.addView(new Icon(activity, icon, tint), new LayoutParams(dp(14), dp(14), Gravity.CENTER));
        card.addView(badge, new LinearLayout.LayoutParams(dp(24), dp(24)));
        LinearLayout words = new LinearLayout(getContext());
        words.setOrientation(LinearLayout.VERTICAL);
        TextView small = text(8, MUTED);
        small.setText(caption);
        small.setLetterSpacing(.12f);
        TextView value = text(13, INK);
        value.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        value.setSingleLine(true);
        words.addView(small);
        words.addView(value);
        LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(0, -2, 1);
        wl.leftMargin = dp(7);
        card.addView(words, wl);
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, -2, 1);
        l.setMargins(dp(4), 0, dp(4), 0);
        row.addView(card, l);
        return value;
    }

    /**
     * Camera data of a photo, or null. A PNG taken before it was tagged borrows the data of its DNG, if that was saved.
     * Called off the main thread.
     */
    private ExifInterface exif(Photo p, List<Photo> all) {
        ExifInterface own = read(p);
        if (own != null && own.getAttribute(ExifInterface.TAG_EXPOSURE_TIME) != null) return own;
        String twin = p.name.substring(0, p.name.lastIndexOf('.') + 1) + "dng";
        for (Photo other : all)
            if (other != p && other.name.equalsIgnoreCase(twin)) return read(other);
        return own;
    }

    private ExifInterface read(Photo p) {
        try (ParcelFileDescriptor fd = activity.getContentResolver().openFileDescriptor(p.uri, "r")) {
            return new ExifInterface(fd.getFileDescriptor());
        } catch (Throwable t) { return null; }
    }

    /**
     * What a DNG says about itself (shutter, ISO, orientation), read by DngInfo from anywhere in the file. Null for other files.
     * Called off the main thread.
     */
    private DngInfo.Info dngInfo(Photo p) {
        if (!isDng(p)) return null;
        DngInfo.Info known = infos.get(p.uri);
        if (known != null) return known;
        try (ParcelFileDescriptor fd = activity.getContentResolver().openFileDescriptor(p.uri, "r");
             java.io.FileInputStream in = new java.io.FileInputStream(fd.getFileDescriptor())) {
            DngInfo.Info got = DngInfo.read(in.getChannel());
            if (got != null) infos.put(p.uri, got);
            return got;
        } catch (Throwable t) { return null; }
    }

    /**
     * Angle to show a picture at: the turns you chose by hand, plus the file's own orientation for a DNG
     * (the system decoders show a DNG as the sensor saw it). Skipped when the decoder already turned the picture.
     */
    private int angle(Photo p, Bitmap b) {
        int hand = turns.getInt(p.name, 0) * 90;
        DngInfo.Info i = infos.get(p.uri);
        int own = i == null ? 0 : i.degrees();
        if (b != null && (own == 90 || own == 270) && p.width > 0 && p.height > 0
                && (b.getWidth() > b.getHeight()) != (p.width > p.height) && b.getWidth() != b.getHeight()) own = 0;
        return hand + own;
    }

    private static String shutterText(ExifInterface e) {
        return shutterText(e == null ? 0 : e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0));
    }

    private static String shutterText(double t) {
        if (t <= 0) return "—";
        return t >= .3 ? String.format(Locale.US, "%.1f s", t) : "1/" + Math.round(1 / t) + " s";
    }

    private static boolean isDng(Photo p) { return p.name != null && p.name.toLowerCase(Locale.ROOT).endsWith(".dng"); }

    private void loadSettings(Photo p, int mine) {
        // Shutter and ISO are shown for DNG files only; for anything else the cards are hidden
        if (!isDng(p)) { settingsShown(false); return; }
        settingsShown(true);
        shutterValue.setText("…");
        isoValue.setText("…");
        final List<Photo> all = new ArrayList<>(photos);
        new Thread(() -> {
            DngInfo.Info d = dngInfo(p);
            String shutter, iso;
            if (d != null && (d.exposure > 0 || d.iso > 0)) {
                shutter = shutterText(d.exposure);
                iso = d.iso > 0 ? String.valueOf(d.iso) : null;
            } else {
                ExifInterface e = exif(p, all);
                shutter = shutterText(e);
                iso = e == null ? null : e.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS);
            }
            main.post(() -> {
                if (mine != showing) return;
                shutterValue.setText(shutter);
                isoValue.setText(iso == null ? "—" : iso);
            });
        }).start();
    }

    private void action(LinearLayout row, int icon, String label, int color, Runnable run) {
        LinearLayout b = new LinearLayout(getContext());
        b.setOrientation(LinearLayout.VERTICAL);
        b.setGravity(Gravity.CENTER_HORIZONTAL);
        b.setPadding(0, dp(9), 0, dp(8));
        b.setBackground(box(0x17ffffff, 0, 18));
        b.setContentDescription(label);
        b.addView(new Icon(activity, icon, color), new LinearLayout.LayoutParams(dp(26), dp(26)));
        TextView t = text(11, color);
        t.setText(label);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(4), 0, 0);
        b.addView(t);
        b.setOnClickListener(v -> run.run());
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, -2, 1);
        l.setMargins(dp(4), 0, dp(4), 0);
        row.addView(b, l);
    }

    /** Icon-only button for the column on the right when the phone is held sideways. */
    private void sideButton(LinearLayout column, int icon, String label, int color, Runnable run) {
        FrameLayout b = new FrameLayout(getContext());
        b.setBackground(box(0x40000000, 0, 14));
        b.setContentDescription(label);
        b.addView(new Icon(activity, icon, color), new LayoutParams(dp(22), dp(22), Gravity.CENTER));
        b.setOnClickListener(v -> run.run());
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(dp(44), dp(44));
        l.setMargins(0, dp(3), 0, dp(3));
        column.addView(b, l);
    }

    /** A tiny caption over a small value, for the left panel when the phone is held sideways. */
    private TextView tiny(LinearLayout column, String caption, int tint) {
        TextView c = text(7, tint);
        c.setText(caption);
        c.setLetterSpacing(.12f);
        TextView v = text(11, INK);
        v.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        v.setSingleLine(true);
        column.addView(c);
        column.addView(v);
        return v;
    }

    private static android.text.TextWatcher watch(java.util.function.Consumer<String> to) {
        return new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable e) { to.accept(e.toString()); }
        };
    }

    /** Upright: file info, shutter / ISO and the buttons at the bottom. Sideways: they move to the left and right edges. */
    private void applyLayout() {
        placeBadge();
        fileLine.setVisibility(landscape ? GONE : VISIBLE);
        settingsRow.setVisibility(!landscape && settingsOn ? VISIBLE : GONE);
        actionsRow.setVisibility(landscape ? GONE : VISIBLE);
        landSettings.setVisibility(landscape && settingsOn ? VISIBLE : GONE);
        sidesVisible(chrome > 0);
    }

    /**
     * Upright, the file-type badge (RAW, PNG...) is at the right end of the top bar. Sideways it moves out of the bar
     * to sit above the buttons, same size, so the thumbnails can run up to the top edge.
     */
    private void placeBadge() {
        if (landscape) {
            if (badge.getParent() == top) {
                top.removeView(badge);
                LayoutParams bl = new LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
                bl.rightMargin = dp(78);   // Left of the thumbnail strip (8 + 64 + 6): right above the buttons
                bl.topMargin = dp(24);     // In line with the close button
                addView(badge, bl);
            }
        } else if (badge.getParent() != top) {
            removeView(badge);
            // New layout params: the sideways margins would carry over and push it left and down, out of the corner
            top.addView(badge, new LinearLayout.LayoutParams(-2, -2));
            badge.setAlpha(1f);
            badge.setVisibility(VISIBLE);
        }
    }

    private void sidesVisible(boolean shown) {
        if (landscape) badge.setVisibility(shown ? VISIBLE : INVISIBLE);
        int v = landscape ? (shown ? VISIBLE : INVISIBLE) : GONE;
        sideLeft.setVisibility(v);
        sideRight.setVisibility(v);
    }

    private void settingsShown(boolean on) { settingsOn = on; applyLayout(); }

    private LinearLayout sheetCard(String heading) {
        LinearLayout card = new Sheet(getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        card.setPadding(dp(20), dp(12), dp(20), dp(18));
        GradientDrawable d = box(SHEET, 0, 0);
        float r = dp(24);
        d.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        card.setBackground(d);
        View grip = new View(getContext());
        grip.setBackground(box(0x40ffffff, 0, 2));
        LinearLayout.LayoutParams gl = new LinearLayout.LayoutParams(dp(38), dp(4));
        gl.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(grip, gl);
        TextView h = text(18, INK);
        h.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        h.setText(heading);
        h.setPadding(0, dp(14), 0, dp(8));
        card.addView(h);
        return card;
    }

    /** A card at the bottom over a dimmed screen; tapping outside closes it. */
    private FrameLayout sheet(View card, int height) {
        FrameLayout panel = new FrameLayout(getContext());
        panel.setBackgroundColor(0x99000000);
        panel.setOnClickListener(v -> panel.setVisibility(GONE));
        LayoutParams l = new LayoutParams(-1, height, Gravity.BOTTOM);
        l.topMargin = dp(80);   // Always leaves something to tap above the card
        panel.addView(card, l);
        panel.setVisibility(GONE);
        addView(panel, new LayoutParams(-1, -1));
        return panel;
    }

    /** The card slides up from below in one piece while the screen behind it dims. */
    private void rise(FrameLayout panel) {
        View card = panel.getChildAt(0);
        panel.animate().cancel();
        card.animate().cancel();
        card.animate().withEndAction(null);
        panel.setAlpha(1);
        panel.setVisibility(VISIBLE);
        card.setTranslationY(getHeight());   // Out of sight until its height is known
        android.animation.ObjectAnimator.ofInt(panel.getBackground().mutate(), "alpha", 0, 255).setDuration(220).start();
        card.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                card.getViewTreeObserver().removeOnPreDrawListener(this);
                card.setTranslationY(card.getHeight());
                card.animate().translationY(0).setDuration(240).setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
                return true;
            }
        });
    }

    private void showControls(boolean on) {
        if (fade != null) fade.cancel();
        if (on) { top.setVisibility(VISIBLE); bottom.setVisibility(VISIBLE); sidesVisible(true); }
        fade = android.animation.ValueAnimator.ofFloat(chrome, on ? 1 : 0).setDuration(200);
        fade.addUpdateListener(v -> {
            chrome = (float) v.getAnimatedValue();
            top.setAlpha(chrome);
            bottom.setAlpha(chrome);
            sideLeft.setAlpha(chrome);
            sideRight.setAlpha(chrome);
            if (landscape) badge.setAlpha(chrome);   // Upright it fades with the top bar it sits in
            if (!on && chrome == 0) { top.setVisibility(INVISIBLE); bottom.setVisibility(INVISIBLE); sidesVisible(false); }
            picture.invalidate();
        });
        fade.start();
    }

    /** Sideways there is little height, so the thumbnails make way for the picture. */
    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        post(() -> strip.setVisibility(w > h ? GONE : VISIBLE));
    }

    // ---------- open / close ----------

    boolean isOpen() { return getVisibility() == VISIBLE; }

    /** Opens on the newest photo. */
    void open() {
        settle();
        setVisibility(VISIBLE);
        detailsPanel.setVisibility(GONE);
        deletePanel.setVisibility(GONE);
        showControls(true);
        photos.clear();
        index = 0;
        show();
        status.setText("Opening…");
        if (!canReadAll() && !asked) requestRead();
        refresh();
    }

    void close() {
        settle();
        setVisibility(GONE);
        showing++;
        listing++;
        picture.set(null, 0);
    }

    private boolean leaving;   // Sliding away, back to the camera

    /** Slides the whole gallery off to the left (as the phone is held), uncovering the camera, then closes it. */
    private void leave() {
        if (leaving) return;
        leaving = true;
        double a = Math.toRadians(getRotation());
        animate().translationX((float) (-Math.cos(a) * getWidth())).translationY((float) (-Math.sin(a) * getWidth()))
                .setDuration(250).setInterpolator(new android.view.animation.DecelerateInterpolator()).withEndAction(this::close).start();
    }

    /** Stops a leaving animation and puts the gallery back in place. */
    private void settle() {
        animate().cancel();
        leaving = false;
        setTranslationX(0);
        setTranslationY(0);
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
        if (side != landscape) { landscape = side; applyLayout(); }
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
        folder = Saving.folder(activity) + "/";
        final String wanted = Saving.like(folder);
        new Thread(() -> {
            List<Photo> found = new ArrayList<>();
            String[] columns = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT,
                    MediaStore.MediaColumns.DATE_ADDED};
            // LIKE without a wildcard: exactly this folder, so nothing from a subfolder
            try (Cursor c = r.query(IMAGES, columns, MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? ESCAPE '\\'", new String[]{wanted}, null)) {
                while (c != null && c.moveToNext()) {
                    Photo p = new Photo();
                    p.uri = ContentUris.withAppendedId(IMAGES, c.getLong(0));
                    p.name = String.valueOf(c.getString(1));
                    p.size = c.getLong(2);
                    // A file still being written may have no modified time yet: it is new, not old
                    p.time = (c.getLong(3) > 0 ? c.getLong(3) : c.getLong(6)) * 1000;
                    p.width = c.getInt(4);
                    p.height = c.getInt(5);
                    found.add(p);
                }
            } catch (Throwable t) { main.post(() -> note("Cannot read the folder: " + t.getMessage())); }
            // Oldest first; files from the same second keep the order they were added in (a DNG, then its PNG)
            Collections.sort(found, (a, b) -> a.time != b.time ? Long.compare(a.time, b.time)
                    : Long.compare(ContentUris.parseId(a.uri), ContentUris.parseId(b.uri)));
            main.post(() -> {
                if (mine != listing || !isOpen()) return;
                Uri was = index < photos.size() ? photos.get(index).uri : null;
                photos.clear();
                photos.addAll(found);
                int at = -1;
                for (int i = 0; i < photos.size(); i++) if (photos.get(i).uri.equals(was)) at = i;
                boolean same = at >= 0 && picture.has();
                // A newly opened gallery starts on the newest photo
                index = at >= 0 ? at : Math.max(0, was == null ? photos.size() - 1 : Math.min(index, photos.size() - 1));
                if (same) { labels(); stripsCenter(); } else show();
                if (was == null) { strip.jumpToCurrent(); if (vstrip != null) vstrip.jumpToCurrent(); }
            });
        }).start();
    }

    // ---------- showing a photo ----------

    private void step(int d) {
        if (index + d < 0) return;   // Stops at the oldest
        if (index + d >= photos.size()) { leave(); return; }   // Past the newest: back to the camera
        index += d;
        show();
        slide(d);
    }

    private void jump(int to) {
        if (to == index) return;
        int d = to > index ? 1 : -1;
        index = to;
        show();
        slide(d);
    }

    private void slide(int d) {
        picture.setTranslationX(d * getWidth() * .3f);
        picture.setAlpha(0);
        picture.animate().translationX(0).alpha(1).setDuration(220).setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }

    private void rotate(int d) {
        if (photos.isEmpty()) return;
        String name = photos.get(index).name;
        turns.edit().putInt(name, (turns.getInt(name, 0) + d + 4) % 4).apply();
        picture.turnBy(d * 90);
        stripsInvalidate();
    }

    private void labels() {
        Photo p = photos.get(index);
        Date date = new Date(p.time);
        title.setText(new SimpleDateFormat("EEE, MMM d · h:mm a", Locale.getDefault()).format(date));
        subtitle.setText((index + 1) + " of " + photos.size());
        boolean raw = isRaw(p.name);
        badge.setText(raw ? "RAW" : extension(p.name));
        badge.setTextColor(raw ? 0xff1a1400 : INK);
        badge.setBackground(box(raw ? 0xffffd24a : 0x26ffffff, 0, 8));
        fileLine.setText(p.name + "\n" + String.format(Locale.US, "%.1f MB", p.size / 1048576.0)
                + (p.width > 0 && p.height > 0 ? " · " + p.width + " × " + p.height : ""));
        stripsInvalidate();
    }

    private void show() {
        final int mine = ++showing;
        picture.set(null, 0);
        if (photos.isEmpty()) {
            title.setText("Gallery");
            subtitle.setText("");
            badge.setText("");
            badge.setBackground(null);
            fileLine.setText("");
            settingsShown(false);
            shutterValue.setText("—");
            isoValue.setText("—");
            stripsInvalidate();
            status.setText("No photos in " + Saving.folder(activity));
            return;
        }
        labels();
        stripsCenter();
        loadSettings(photos.get(index), mine);
        final Photo p = photos.get(index);
        Bitmap small = strip.cached(p);   // Something to look at straight away (its DNG orientation was read with it)
        if (small != null) picture.set(small, angle(p, small));
        status.setText(small == null ? "Opening…" : "");
        final ContentResolver r = activity.getContentResolver();
        loader.execute(() -> {
            if (mine != showing) return;
            dngInfo(p);   // The DNG's orientation, before anything is drawn
            // A small preview first, then the full picture
            try {
                Bitmap quick = r.loadThumbnail(p.uri, new Size(1024, 1024), null);
                main.post(() -> { if (mine == showing) { picture.set(quick, angle(p, quick)); status.setText(""); } });
            } catch (Throwable ignored) { }
            try { Thread.sleep(150); } catch (InterruptedException ignored) { }
            if (mine != showing) return;   // Flipping through: don't develop pictures nobody is looking at
            try {
                Bitmap full = ImageDecoder.decodeBitmap(ImageDecoder.createSource(r, p.uri), (decoder, info, source) -> {
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight(), longest = Math.max(w, h);
                    if (longest > 4096) decoder.setTargetSize(Math.max(1, w * 4096 / longest), Math.max(1, h * 4096 / longest));
                });
                main.post(() -> { if (mine == showing) { picture.set(full, angle(p, full)); status.setText(""); } });
            } catch (Throwable t) {
                main.post(() -> { if (mine == showing && !picture.has()) status.setText("No preview\n" + p.name); });
            }
        });
    }

    // ---------- details ----------

    private void openDetails() {
        if (photos.isEmpty()) return;
        final Photo p = photos.get(index);
        final List<Photo> all = new ArrayList<>(photos);
        new Thread(() -> {   // Everything is read first, so the sheet opens at its final size
            final List<String[]> rows = new ArrayList<>();
            row(rows, "Name", p.name);
            row(rows, "Format", extension(p.name));
            row(rows, "Date", java.text.DateFormat.getDateTimeInstance().format(new Date(p.time)));
            row(rows, "Size", String.format(Locale.US, "%.2f MB", p.size / 1048576.0));
            if (p.width > 0 && p.height > 0) row(rows, "Resolution", p.width + " × " + p.height);
            row(rows, "Folder", Saving.folder(activity));
            ExifInterface e = exif(p, all);
            DngInfo.Info d = dngInfo(p);
            if (e != null) {
                String make = e.getAttribute(ExifInterface.TAG_MAKE), model = e.getAttribute(ExifInterface.TAG_MODEL);
                row(rows, "Camera", ((make == null ? "" : make + " ") + (model == null ? "" : model)).trim());
                row(rows, "Date taken", e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
                double t = e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0);
                if (t <= 0 && d != null) t = d.exposure;
                if (t > 0) row(rows, "Shutter speed", shutterText(t));
                double f = e.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0);
                if (f > 0) row(rows, "Aperture", String.format(Locale.US, "f/%.1f", f));
                String isoText = e.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS);
                if (isoText == null && d != null && d.iso > 0) isoText = String.valueOf(d.iso);
                row(rows, "ISO", isoText);
                double mm = e.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0);
                if (mm > 0) row(rows, "Focal length", String.format(Locale.US, "%.1f mm", mm));
                int flash = e.getAttributeInt(ExifInterface.TAG_FLASH, -1);
                if (flash >= 0) row(rows, "Flash", (flash & 1) != 0 ? "Fired" : "Did not fire");
                float[] gps = new float[2];
                if (e.getLatLong(gps)) row(rows, "GPS", String.format(Locale.US, "%.5f, %.5f", gps[0], gps[1]));
                row(rows, "Software", e.getAttribute(ExifInterface.TAG_SOFTWARE));
            } else if (d != null) {   // The standard reader could not open it: show what the DNG itself holds
                if (d.exposure > 0) row(rows, "Shutter speed", shutterText(d.exposure));
                if (d.iso > 0) row(rows, "ISO", String.valueOf(d.iso));
            }
            main.post(() -> {
                if (!isOpen() || index >= photos.size() || photos.get(index) != p) return;
                detailRows.removeAllViews();
                for (String[] row : rows) addRow(row[0], row[1]);
                rise(detailsPanel);
            });
        }).start();
    }

    private static void row(List<String[]> rows, String key, String value) {
        if (value != null && !value.isEmpty()) rows.add(new String[]{key, value});
    }

    private void addRow(String key, String value) {
        LinearLayout line = new LinearLayout(getContext());
        line.setPadding(0, dp(11), 0, dp(11));
        TextView k = text(13, MUTED), v = text(14, INK);
        k.setText(key);
        v.setText(value);
        v.setGravity(Gravity.RIGHT);
        line.addView(k, new LinearLayout.LayoutParams(dp(110), -2));
        line.addView(v, new LinearLayout.LayoutParams(0, -2, 1));
        detailRows.addView(line);
        View rule = new View(getContext());
        rule.setBackgroundColor(0x1affffff);
        detailRows.addView(rule, new LinearLayout.LayoutParams(-1, 1));
    }

    // ---------- delete ----------

    private void askDelete() {
        if (photos.isEmpty()) return;
        deleteName.setText(photos.get(index).name);
        rise(deletePanel);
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
            note((permanent ? "Deleted permanently: " : "Moved to Trash: ") + p.name);
            refresh();
            int gone = photos.indexOf(p);
            if (gone >= 0) {
                photos.remove(gone);
                if (gone < index || index >= photos.size()) index = Math.max(0, index - 1);
                show();
            }
        } catch (SecurityException e) {
            if (!mayAsk) { note("Not allowed to change this photo"); return; }
            try {
                IntentSender ask;
                if (Build.VERSION.SDK_INT >= 30) ask = MediaStore.createWriteRequest(r, Collections.singletonList(p.uri)).getIntentSender();
                else if (e instanceof RecoverableSecurityException) ask = ((RecoverableSecurityException) e).getUserAction().getActionIntent().getIntentSender();
                else throw e;
                pending = p;
                pendingPermanent = permanent;
                activity.startIntentSenderForResult(ask, WRITE_REQUEST, null, 0, 0, 0);
            } catch (Exception x) { note("Could not delete: " + x.getMessage()); }
        } catch (Exception e) { note("Could not delete: " + e.getMessage()); }
    }

    /** Never overwrites: a name already in _Trash gets a number. */
    private void moveToTrash(ContentResolver r, Photo p) {
        int dot = p.name.lastIndexOf('.');
        String stem = dot < 0 ? p.name : p.name.substring(0, dot), end = dot < 0 ? "" : p.name.substring(dot);
        for (int n = 1; ; n++) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, folder + "_Trash/");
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
    private void note(String s) { android.util.Log.i("RawCam", String.valueOf(s)); }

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

    /** A bottom card that follows the finger downwards and closes when pulled far or flicked. */
    private final class Sheet extends LinearLayout {
        private float fromX, fromY;
        private long fromTime;

        Sheet(android.content.Context c) { super(c); }

        private boolean pulledDown(MotionEvent e) {
            float dy = e.getY() + getTranslationY() - fromY, dx = e.getX() - fromX;
            return dy > ViewConfiguration.get(getContext()).getScaledTouchSlop() && dy > Math.abs(dx);
        }

        private void start(MotionEvent e) {
            animate().cancel();
            fromX = e.getX();
            fromY = e.getY() + getTranslationY();   // Measured against the screen, not the moving card
            fromTime = e.getEventTime();
        }

        /** A list that is scrolled down scrolls back up first. */
        private boolean listAtTop() {
            for (int i = 0; i < getChildCount(); i++)
                if (getChildAt(i) instanceof ScrollView && getChildAt(i).canScrollVertically(-1)) return false;
            return true;
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) start(e);
            return e.getActionMasked() == MotionEvent.ACTION_MOVE && pulledDown(e) && listAtTop();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float dy = e.getY() + getTranslationY() - fromY;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    start(e);
                    break;
                case MotionEvent.ACTION_MOVE:
                    setTranslationY(Math.max(0, dy));
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    boolean flick = dy > dp(30) && dy / Math.max(1, e.getEventTime() - fromTime) > getResources().getDisplayMetrics().density * .5f;
                    if (e.getActionMasked() == MotionEvent.ACTION_UP && (dy > Math.min(dp(120), getHeight() / 3f) || flick)) {
                        View panel = (View) getParent();
                        panel.animate().alpha(0).setDuration(180).start();
                        animate().translationY(getHeight()).setDuration(180).withEndAction(() -> panel.setVisibility(GONE)).start();
                    } else animate().translationY(0).setDuration(160).start();
                    break;
                }
                default:
            }
            return true;
        }
    }

    /** A line icon on a 24 x 24 grid; with a click listener it is a round button. */
    private static final class Icon extends View {
        private final int kind, color;
        private final boolean round;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Icon(Activity a, int kind, String label, OnClickListener click) {
            super(a);
            this.kind = kind;
            color = INK;
            round = true;
            setContentDescription(label);
            setOnClickListener(click);
        }

        Icon(Activity a, int kind, int color) {
            super(a);
            this.kind = kind;
            this.color = color;
            round = false;
        }

        @Override protected void onDraw(Canvas c) {
            float size = getWidth();
            if (round) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0x26ffffff);
                c.drawCircle(size / 2, getHeight() / 2f, size / 2, paint);
                c.translate(size / 4, size / 4);
                size /= 2;
            }
            c.scale(size / 24, size / 24);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.8f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(color);
            Path p = new Path();
            if (kind == CROSS) {
                p.moveTo(6.5f, 6.5f); p.lineTo(17.5f, 17.5f);
                p.moveTo(17.5f, 6.5f); p.lineTo(6.5f, 17.5f);
            } else if (kind == TRASH_CAN) {
                p.moveTo(4, 7); p.lineTo(20, 7);
                p.moveTo(9.5f, 7); p.lineTo(9.5f, 4.8f); p.lineTo(14.5f, 4.8f); p.lineTo(14.5f, 7);
                p.moveTo(6.5f, 7); p.lineTo(7.4f, 20); p.lineTo(16.6f, 20); p.lineTo(17.5f, 7);
                p.moveTo(10, 11); p.lineTo(10, 16.5f);
                p.moveTo(14, 11); p.lineTo(14, 16.5f);
            } else if (kind == INFO) {
                p.addCircle(12, 12, 8.5f, Path.Direction.CW);
                p.moveTo(12, 11); p.lineTo(12, 16.5f);
                p.moveTo(12, 7.8f); p.lineTo(12.01f, 7.8f);
            } else if (kind == APERTURE) {
                p.addCircle(12, 12, 9, Path.Direction.CW);
                for (int i = 0; i < 6; i++) {   // Six blades
                    double a = Math.toRadians(i * 60), b = a + Math.toRadians(105);
                    p.moveTo(12 + 9 * (float) Math.cos(a), 12 + 9 * (float) Math.sin(a));
                    p.lineTo(12 + 3.6f * (float) Math.cos(b), 12 + 3.6f * (float) Math.sin(b));
                }
            } else if (kind == SUN) {
                p.addCircle(12, 12, 4, Path.Direction.CW);
                for (int i = 0; i < 8; i++) {
                    double a = Math.toRadians(i * 45);
                    p.moveTo(12 + 7 * (float) Math.cos(a), 12 + 7 * (float) Math.sin(a));
                    p.lineTo(12 + 9.5f * (float) Math.cos(a), 12 + 9.5f * (float) Math.sin(a));
                }
            } else {   // Turn arrow; the left one is the right one mirrored
                if (kind == LEFT_TURN) c.scale(-1, 1, 12, 12);
                p.addArc(4.5f, 5, 19.5f, 20, -30, 300);
                p.moveTo(18.5f, 3.8f); p.lineTo(18.5f, 8.8f); p.lineTo(13.5f, 8.8f);
            }
            c.drawPath(p, paint);
        }
    }

    /** The row of thumbnails: only what is on screen is loaded and drawn. */
    /** Thumbnails shared by both filmstrips (the bottom one held upright, the one on the right held sideways). */
    private final android.util.LruCache<Uri, Bitmap> thumbs = new android.util.LruCache<Uri, Bitmap>(24 << 20) {
        @Override protected int sizeOf(Uri key, Bitmap value) { return value.getByteCount(); }
    };
    private final Set<Uri> wanted = new HashSet<>();
    private final java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newFixedThreadPool(2);
    private Filmstrip vstrip;   // Held sideways: runs top to bottom on the right

    private void stripsInvalidate() { strip.invalidate(); if (vstrip != null) vstrip.invalidate(); }
    private void stripsCenter() { strip.center(); if (vstrip != null) vstrip.center(); }

    /** The row of thumbnails, oldest to newest: left to right along the bottom, or top to bottom when sideways (vertical). */
    private final class Filmstrip extends View {
        private final boolean vertical;
        private final OverScroller scroller;
        private final GestureDetector gestures;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private float scroll;   // Along the strip: 0 = the oldest photo at the start (left edge upright, top sideways)

        Filmstrip(Activity a, boolean vertical) {
            super(a);
            this.vertical = vertical;
            scroller = new OverScroller(a);
            gestures = new GestureDetector(a, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent e) { scroller.forceFinished(true); return true; }
                @Override public boolean onScroll(MotionEvent from, MotionEvent to, float dx, float dy) {
                    scroll = Math.max(0, Math.min(end(), vertical ? scroll + dy : scroll + dx));
                    invalidate();
                    return true;
                }
                @Override public boolean onFling(MotionEvent from, MotionEvent to, float vx, float vy) {
                    scroller.fling((int) scroll, 0, (int) (vertical ? -vy : -vx), 0, 0, (int) end(), 0, 0);
                    invalidate();
                    return true;
                }
                @Override public boolean onSingleTapUp(MotionEvent e) {
                    int i = Math.round(((vertical ? e.getY() : e.getX()) - at(0)) / cell());
                    if (i >= 0 && i < photos.size()) jump(i);
                    return true;
                }
            });
        }

        private int cell() { return dp(58); }
        private float row() { return Math.max(0, photos.size() - 1) * cell() + dp(52); }   // All thumbnails in a line
        private int wide() {   // Length of the strip on screen
            int own = vertical ? getHeight() : getWidth();
            return own > 0 ? own : vertical ? getResources().getDisplayMetrics().heightPixels : getResources().getDisplayMetrics().widthPixels;
        }
        private float end() { return Math.max(0, row() + dp(32) - wide()); }
        /** Position along the strip of the middle of thumbnail i. */
        private float at(int i) {
            float start = Math.max(dp(16), (wide() - row()) / 2) + dp(26) + i * cell();
            return start - scroll;
        }

        /** Glides so the current photo sits in the middle, without leaving a gap at either end. */
        void center() {
            scroller.forceFinished(true);
            scroller.startScroll((int) scroll, 0, (int) (middle() - scroll), 0, 250);
            invalidate();
        }

        private float middle() { return Math.max(0, Math.min(end(), scroll + at(index) - wide() / 2f)); }

        void jumpToCurrent() {
            scroller.forceFinished(true);
            scroll = middle();
            invalidate();
        }

        /** A strip that has just appeared or changed length is already in place, with no glide from the oldest end. */
        @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            if (!photos.isEmpty()) jumpToCurrent();
        }

        Bitmap cached(Photo p) { return thumbs.get(p.uri); }

        private Bitmap thumb(Photo p) {
            Bitmap b = thumbs.get(p.uri);
            if (b == null && wanted.add(p.uri)) {
                final ContentResolver r = activity.getContentResolver();
                worker.execute(() -> {
                    Bitmap made = null;
                    dngInfo(p);   // A DNG thumbnail is turned by the file's own orientation when drawn
                    try { made = r.loadThumbnail(p.uri, new Size(256, 256), null); } catch (Throwable ignored) { }
                    final Bitmap ready = made;
                    main.post(() -> {
                        if (ready == null) return;   // Stays in "wanted", so a broken file is tried only once
                        thumbs.put(p.uri, ready);
                        wanted.remove(p.uri);
                        stripsInvalidate();
                    });
                });
            }
            return b;
        }

        @Override public void computeScroll() {
            if (scroller.computeScrollOffset()) { scroll = scroller.getCurrX(); postInvalidateOnAnimation(); }
        }

        @Override protected void onDraw(Canvas c) {
            float half = dp(26), across = (vertical ? getWidth() : getHeight()) / 2f, len = vertical ? getHeight() : getWidth();
            for (int i = 0; i < photos.size(); i++) {
                float m = at(i);
                if (m < -cell() || m > len + cell()) continue;
                float x = vertical ? across : m, y = vertical ? m : across;
                Photo p = photos.get(i);
                RectF box = new RectF(x - half, y - half, x + half, y + half);
                Path clip = new Path();
                clip.addRoundRect(box, dp(10), dp(10), Path.Direction.CW);
                c.save();
                c.clipPath(clip);
                c.drawColor(0xff1a1f2b);
                Bitmap b = thumb(p);
                if (b != null) {
                    c.rotate(angle(p, b), x, y);
                    int side = Math.min(b.getWidth(), b.getHeight()), left = (b.getWidth() - side) / 2, up = (b.getHeight() - side) / 2;
                    paint.setStyle(Paint.Style.FILL);
                    paint.setAlpha(i == index ? 255 : 140);
                    c.drawBitmap(b, new Rect(left, up, left + side, up + side), box, paint);
                }
                c.restore();
                if (i == index) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(dp(2));
                    paint.setColor(ACCENT);
                    c.drawRoundRect(box, dp(10), dp(10), paint);
                    paint.setColor(Color.BLACK);
                }
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            gestures.onTouchEvent(e);
            return true;
        }
    }

    /**
     * The picture: fits between the controls; pinch or double-tap zooms (up to 6x), drag pans, swipe changes photo,
     * a tap hides or shows the controls;
     * swiping left past the newest photo goes back to the camera. A soft wash of its own colours fills the space around it.
     */
    private final class Zoom extends View {
        private Bitmap bitmap, wash;
        private float z = 1, tx, ty, angle, downX, downY, lastX, lastY;
        private boolean multi;
        private android.animation.ValueAnimator turning;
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
                @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                    showControls(chrome < .5f);
                    return true;
                }
            });
        }

        /** A sharper version of the same photo keeps the zoom; null clears it, so the next one starts fitted. */
        void set(Bitmap b, int degrees) {
            if (turning != null) turning.cancel();
            if (b == null) { z = 1; tx = ty = 0; wash = null; }
            else if (wash == null) {
                int w = 24, h = Math.max(1, Math.round(24f * b.getHeight() / b.getWidth()));
                wash = Bitmap.createScaledBitmap(b, w, h, true);
            }
            bitmap = b;
            angle = degrees;
            invalidate();
        }

        boolean has() { return bitmap != null; }

        void turnBy(int degrees) {
            if (turning != null) turning.end();
            z = 1;
            tx = ty = 0;
            turning = android.animation.ValueAnimator.ofFloat(angle, angle + degrees).setDuration(250);
            turning.addUpdateListener(v -> { angle = (float) v.getAnimatedValue(); invalidate(); });
            turning.start();
        }

        /** Width taken by the left and right panels while they are shown (held sideways only), so they never cover the picture. */
        private float[] sides() {
            // Nothing is kept free any more: the picture fills the screen and the side panels float over it
            return new float[]{0, 0};
        }

        /** How far the picture's middle sits right of the screen's middle, to stay between the panels. */
        private float shiftX() { float[] s = sides(); return (s[0] - s[1]) / 2f; }

        /** Width and height the picture takes up, before scaling, at the current angle. */
        private float[] span() {
            double a = Math.toRadians(angle);
            float cos = (float) Math.abs(Math.cos(a)), sin = (float) Math.abs(Math.sin(a));
            return new float[]{bitmap.getWidth() * cos + bitmap.getHeight() * sin, bitmap.getWidth() * sin + bitmap.getHeight() * cos};
        }

        /** Scale that fits the whole screen (between the side panels when sideways). Showing the controls never changes it. */
        private float fit() {
            float[] s = span();
            float[] sd = sides();
            return Math.min(Math.max(1, getWidth() - sd[0] - sd[1]) / s[0], Math.max(1, getHeight()) / s[1]);
        }

        private void zoomTo(float to, float x, float y) {
            to = Math.max(1, Math.min(6, to));
            float fx = x - getWidth() / 2f - shiftX(), fy = y - getHeight() / 2f;
            tx = fx - (fx - tx) * to / z;
            ty = fy - (fy - ty) * to / z;
            z = to;
            clamp();
            invalidate();
        }

        /** The picture can't be dragged off the screen. */
        private void clamp() {
            if (bitmap == null || z <= 1) { tx = ty = 0; return; }
            float[] s = span();
            float scale = fit() * z, w = s[0] * scale, h = s[1] * scale;
            float[] sd = sides();
            float mx = Math.max(0, (w - (getWidth() - sd[0] - sd[1])) / 2);
            tx = Math.max(-mx, Math.min(mx, tx));
            if (h <= getHeight()) ty = 0;
            else ty = Math.max(getHeight() / 2f - h / 2, Math.min(h / 2 - getHeight() / 2f, ty));
        }

        @Override protected void onDraw(Canvas c) {
            if (bitmap == null) return;
            if (wash != null && chrome > 0) {
                paint.setAlpha((int) (70 * chrome));
                float s = Math.max(getWidth() / (float) wash.getWidth(), getHeight() / (float) wash.getHeight());
                float w = wash.getWidth() * s, h = wash.getHeight() * s;
                c.drawBitmap(wash, null, new RectF((getWidth() - w) / 2, (getHeight() - h) / 2, (getWidth() + w) / 2, (getHeight() + h) / 2), paint);
                paint.setAlpha(255);
            }
            float scale = fit() * z;
            c.translate(getWidth() / 2f + shiftX() + tx, getHeight() / 2f + ty);
            c.rotate(angle);
            c.scale(scale, scale);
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
                    if (!multi && z == 1 && Math.abs(dx) > dp(60) && Math.abs(dx) > Math.abs(dy)) step(dx > 0 ? -1 : 1);
                    break;
                }
                default:
            }
            return true;
        }
    }
}
