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
    private long last;

    RateCard(Context c, String label, int color) {
        super(c);
        setOrientation(VERTICAL);
        setBackground(Ui.round(c, Ui.SURFACE, 18, Ui.LINE));
        int pad = Ui.dp(c, 14);
        setPadding(pad, pad, pad, pad);
        addView(Ui.text(c, label, 13, color, true));
        value = Ui.text(c, "—", 22, Ui.FG, true);
        if (Ui.pro) value.setTypeface(android.graphics.Typeface.MONOSPACE);
        value.setSingleLine();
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
        value.setText(available ? Stats.mbit(rate) : "—");
        if (!available) {
            count = 0;
            invalidate();
        } else if (!Ui.light && (count == 0 || SystemClock.elapsedRealtime() - last >= 900)) {
            last = SystemClock.elapsedRealtime();
            if (count == points.length) System.arraycopy(points, 1, points, 0, --count);
            points[count++] = rate;
            invalidate();
        }
    }

    @Override protected void onDraw(Canvas c) {
        if (count < 2) return;
        long max = 1;
        for (int i = 0; i < count; i++) max = Math.max(max, points[i]);
        path.reset();
        float base = getHeight() - getPaddingBottom();
        float height = Math.min(Ui.dp(getContext(), 24), base - getChildAt(2).getBottom() - 3);
        if (height <= 0) return;
        float step = (getWidth() - 2f * getPaddingLeft()) / (count - 1);
        float prev = 0;
        for (int i = 0; i < count; i++) {
            float x = getPaddingLeft() + step * i;
            float y = base - height * points[i] / max;
            if (i == 0) path.moveTo(x, y);
            else path.cubicTo(x - step/2, prev, x - step/2, y, x, y);
            prev = y;
        }
        c.drawPath(path, line);
        path.lineTo(getWidth() - getPaddingRight(), base);
        path.lineTo(getPaddingLeft(), base);
        path.close();
        fill.setShader(new android.graphics.LinearGradient(0, base - height, 0, base,
                (line.getColor() & 0xffffff) | 0x55000000, line.getColor() & 0xffffff,
                android.graphics.Shader.TileMode.CLAMP));
        c.drawPath(path, fill);
    }
}
