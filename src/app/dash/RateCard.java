package app.dash;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.widget.LinearLayout;
import android.widget.TextView;

final class RateCard extends LinearLayout {
    private final TextView value;
    private final long[] points = new long[30];
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private int count;
    private long last, session;

    RateCard(Context c, String label, int color) {
        super(c);
        setOrientation(VERTICAL);
        setBackground(Ui.round(c, Ui.SURFACE, 18, Ui.LINE));
        setGravity(android.view.Gravity.CENTER_VERTICAL);
        int pad = Ui.dp(c, 14);
        setPadding(pad, pad, pad, pad);
        TextView heading = Ui.text(c, label, 13, color, true);
        heading.setMaxLines(1);
        heading.setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        addView(heading, Ui.lp(c, -1, Ui.dp(c, 22), 0));
        value = Ui.text(c, "—", 22, Ui.FG, true);
        if (Ui.pro) value.setTypeface(android.graphics.Typeface.MONOSPACE);
        value.setFontFeatureSettings("tnum");
        value.setMaxLines(1);
        value.setAutoSizeTextTypeUniformWithConfiguration(12, 22, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        addView(value, Ui.lp(c, -1, Ui.dp(c, 34), 4));
        addView(Ui.text(c, "Мбит/с", 12, Ui.MUTED, false));
        line.setColor(color);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeJoin(Paint.Join.ROUND);
        line.setStrokeWidth(Ui.dp(c, 2));
        setWillNotDraw(false);
    }

    void update(boolean available, long rate) {
        String number = available ? Stats.mbit(rate).replace('.', ',') : "—";
        if (!number.contentEquals(value.getText())) value.setText(number);
        long now = SystemClock.elapsedRealtime();
        if (session != AppState.since || now - last > 3000) count = 0;
        session = AppState.since;
        setVerticalGravity(available && !Ui.light ? android.view.Gravity.TOP : android.view.Gravity.CENTER_VERTICAL);
        if (!available) {
            count = 0;
            invalidate();
        } else if (!Ui.light && (count == 0 || now - last >= 900)) {
            last = now;
            if (count == points.length) System.arraycopy(points, 1, points, 0, --count);
            points[count++] = rate;
            invalidate();
        }
    }

    @Override protected void onDraw(Canvas c) {
        if (count == 0) return;
        long max = 1;
        for (int i = 0; i < count; i++) max = Math.max(max, points[i]);
        path.reset();
        float base = getHeight() - getPaddingBottom();
        float height = Math.min(Ui.dp(getContext(), 28), base - getChildAt(2).getBottom() - Ui.dp(getContext(), 6));
        if (height <= 0) return;
        // Keep the newest sample at the right edge, even before the buffer fills.
        float right = getWidth() - getPaddingRight();
        float step = (right - getPaddingLeft()) / (points.length - 1);
        float start = right - step * (count - 1);
        fill.setShader(null);
        fill.setColor(Ui.LINE);
        c.drawRect(getPaddingLeft(), base, right, base + Ui.dp(getContext(), 1), fill);
        float prev = 0;
        for (int i = 0; i < count; i++) {
            float x = start + step * i;
            float y = base - height * points[i] / max;
            if (i == 0) path.moveTo(x, y);
            else path.cubicTo(x - step/2, prev, x - step/2, y, x, y);
            prev = y;
        }
        c.drawPath(path, line);
        fill.setColor(line.getColor());
        c.drawCircle(right, prev, Ui.dp(getContext(), 3), fill);
        path.lineTo(right, base);
        path.lineTo(start, base);
        path.close();
        fill.setShader(new android.graphics.LinearGradient(0, base - height, 0, base,
                (line.getColor() & 0xffffff) | 0x55000000, line.getColor() & 0xffffff,
                android.graphics.Shader.TileMode.CLAMP));
        c.drawPath(path, fill);
    }
}
