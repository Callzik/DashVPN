package app.dash;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Colours and small view factories shared by the screens. */
final class Ui {
    static int BG, SURFACE, SURFACE2, LINE, LINE2, FG, MUTED, ACCENT, ACCENT_INK,
            ACCENT_TINT, WARN, WARN_TINT, WARN_FG, BAD, BAD_TINT, SECOND;
    static String design;
    static boolean light, pro;
    private static Typeface regular, heavy;

    static String preference(Context c) {
        return c.getSharedPreferences("main", 0).getString("design", "Aurora");
    }

    static void init(android.app.Activity a) {
        design = preference(a);
        light = "Minimal".equals(design);
        pro = "Pro".equals(design);
        BG = color(0xFF0E0E1B, 0xFFF4F6FB, 0xFF081319);
        SURFACE = color(0xFF1A1A2C, 0xFFFFFFFF, 0xFF102129);
        SURFACE2 = color(0xFF222238, 0xFFEDEFFA, 0xFF183039);
        LINE = color(0xFF29293D, 0xFFDDE1ED, 0xFF213941);
        LINE2 = color(0xFF41415D, 0xFFC9CEE0, 0xFF35545D);
        FG = color(0xFFF8F8FF, 0xFF191A31, 0xFFE4FFFA);
        MUTED = color(0xFFADAEC6, 0xFF616577, 0xFF8BA8AF);
        ACCENT = color(0xFFB4A3FF, 0xFF6248CF, 0xFF54E4C4);
        SECOND = color(0xFF65DDCD, 0xFF00765F, 0xFF72BAFF);
        ACCENT_INK = light ? 0xFFFFFFFF : BG;
        ACCENT_TINT = color(0xFF302851, 0xFFEAE6FF, 0xFF123B39);
        WARN = light ? 0xFF925100 : 0xFFF2B544;
        WARN_TINT = light ? 0xFFFFF0D8 : 0xFF2A2213;
        WARN_FG = light ? WARN : 0xFFF1E3C4;
        BAD = light ? 0xFFB72236 : 0xFFF0716B;
        BAD_TINT = light ? 0xFFFFE6EA : 0xFF2C1716;
        if (light) a.getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        if (regular == null) {
            regular = new Typeface.Builder(a.getAssets(), "manrope.ttf").setFontVariationSettings("'wght' 500").build();
            heavy = new Typeface.Builder(a.getAssets(), "manrope.ttf").setFontVariationSettings("'wght' 760").build();
        }
    }

    private static int color(int aurora, int minimal, int technical) {
        return light ? minimal : pro ? technical : aurora;
    }

    static View styles(final android.app.Activity a) {
        LinearLayout row = row(a);
        for (final String name : new String[]{"Aurora", "Minimal", "Pro"}) {
            boolean chosen = name.equals(design);
            LinearLayout option = new LinearLayout(a);
            option.setOrientation(LinearLayout.VERTICAL);
            option.setGravity(Gravity.CENTER_HORIZONTAL);
            option.setSelected(chosen);
            option.setFocusable(true);
            option.setContentDescription(name);
            option.setBackground(round(a, SURFACE, 15, chosen ? ACCENT : LINE));
            option.setPadding(dp(a, 5), dp(a, 5), dp(a, 5), dp(a, 8));

            FrameLayout sample = new FrameLayout(a);
            sample.setBackground(round(a, "Minimal".equals(name) ? 0xFFF0F2FB :
                    "Pro".equals(name) ? 0xFF081319 : 0xFF17152F, 10, 0));
            sample.setClipToOutline(true);
            sample.addView(new ThemeSample(a, name));
            if (chosen) {
                IconView check = new IconView(a, IconView.CHECK, ACCENT_INK);
                check.setBackground(round(a, ACCENT, 10, 0));
                FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(dp(a, 18), dp(a, 18), Gravity.END | Gravity.TOP);
                cp.topMargin = cp.rightMargin = dp(a, 4);
                sample.addView(check, cp);
            }
            option.addView(sample, lp(a, -1, dp(a, 56), 0));
            TextView label = text(a, name, 13, chosen ? ACCENT : FG, true);
            label.setMaxLines(1);
            label.setGravity(Gravity.CENTER);
            label.setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, TypedValue.COMPLEX_UNIT_SP);
            option.addView(label, lp(a, -1, dp(a, 24), 3));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (row.getChildCount() != 0) lp.leftMargin = dp(a, 8);
            row.addView(option, lp);
            option.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (name.equals(design)) return;
                    a.getSharedPreferences("main", 0).edit().putString("design", name).apply();
                    a.recreate();
                }
            });
        }
        return row;
    }

    /** Preview another theme without changing the activity's current palette. */
    private static final class ThemeSample extends View {
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String name;

        ThemeSample(Context c, String name) {
            super(c);
            this.name = name;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            float unit = getHeight() / 56f;
            canvas.translate(getWidth() / 2f, getHeight() / 2f);
            canvas.scale(unit, unit);
            boolean technical = "Pro".equals(name), soft = "Aurora".equals(name);
            pen.setStyle(Paint.Style.FILL);
            if (technical) {
                pen.setColor(0xFF224A54);
                int cols = (int) (getWidth() / unit / 16);
                for (int i = -cols; i <= cols; i++) for (int j = -3; j <= 3; j++)
                    canvas.drawCircle(i * 8, j * 8, 1, pen);
            }
            pen.setColor(technical ? 0xFF102129 : soft ? 0xFF8764F4 : 0xFFFFFFFF);
            canvas.drawCircle(0, 0, 13, pen);
            pen.setStyle(Paint.Style.STROKE);
            pen.setColor(technical ? 0xFF54E4C4 : soft ? 0xFFB4A3FF : 0xFF6248CF);
            canvas.drawCircle(0, 0, 13, pen);
            pen.setAlpha(110);
            canvas.drawCircle(0, 0, 18, pen);
        }
    }

    static final int TONE_NEUTRAL = 0, TONE_OK = 1, TONE_WARN = 2, TONE_BAD = 3;

    private Ui() {}

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    static GradientDrawable round(Context c, int fill, float radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(c, radiusDp));
        if (stroke != 0) g.setStroke(dp(c, 1), stroke);
        return g;
    }

    static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(bold ? heavy : regular);
        return t;
    }

    static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(round(c, SURFACE, 18, LINE));
        l.setPadding(dp(c, 16), dp(c, 12), dp(c, 16), dp(c, 12));
        return l;
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams lp(Context c, int w, int h, float topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = dp(c, topDp);
        return p;
    }

    static LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    }

    static TextView badge(Context c) {
        TextView t = text(c, "", 13, MUTED, true);
        t.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
        t.setGravity(Gravity.CENTER);
        tone(c, t, TONE_NEUTRAL);
        return t;
    }

    static void tone(Context c, TextView badge, int tone) {
        int bg = SURFACE2, fg = MUTED;
        if (tone == TONE_OK) { bg = ACCENT_TINT; fg = ACCENT; }
        else if (tone == TONE_WARN) { bg = WARN_TINT; fg = WARN; }
        else if (tone == TONE_BAD) { bg = BAD_TINT; fg = BAD; }
        badge.setBackground(round(c, bg, 14, 0));
        badge.setTextColor(fg);
    }

    static TextView button(Context c, String label, boolean primary) {
        TextView b = text(c, label, primary ? 17 : 15, primary ? ACCENT_INK : FG, true);
        b.setGravity(Gravity.CENTER);
        b.setBackground(primary ? round(c, ACCENT, 16, 0) : round(c, SURFACE, 14, LINE));
        b.setMinHeight(dp(c, primary ? 56 : 48));
        b.setPadding(dp(c, 16), 0, dp(c, 16), 0);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(LINE);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(c, 1));
        p.topMargin = dp(c, 12);
        p.bottomMargin = dp(c, 12);
        v.setLayoutParams(p);
        return v;
    }
}
