package app.dash;

import android.content.Context;
import android.graphics.*;
import android.view.View;

public class PowerButton extends View {
    private int state = -1;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path wave = new Path();

    public PowerButton(Context c) {
        super(c);
        setState(AppState.OFF);
    }

    public void setState(int s) {
        if (state == s) return;
        state = s;
        setContentDescription(s == AppState.OFF ? "Подключить VPN" : "Отключить VPN");
        invalidate();
    }


    @Override protected void onDraw(Canvas c) {
        float x = getWidth() / 2f, y = getHeight() / 2f;
        float unit = Math.min(x, y) / 120f;
        c.translate(x, y);
        c.scale(unit, unit);
        float edge = x / unit;
        int accent = state == AppState.WAITING ? Ui.WARN : state == AppState.ON
                ? (Ui.pro ? Ui.ACCENT : Ui.SECOND) : Ui.ACCENT;
        p.setColor(accent);
        if (Ui.pro) {
            p.setAlpha(45);
            p.setStyle(Paint.Style.FILL);
            for (float i = 0; i < edge; i += 13) {
                for (int j = -104; j <= 104; j += 13) {
                    c.drawCircle(i, j, 1, p);
                    if (i > 0) c.drawCircle(-i, j, 1, p);
                }
            }
        } else if (!Ui.light) {
            p.setStyle(Paint.Style.FILL);
            p.setShader(new RadialGradient(0, 0, 120, (accent & 0xffffff) | 0x58000000, Ui.BG, Shader.TileMode.CLAMP));
            c.drawCircle(0, 0, 120, p);
            p.setShader(null);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(.8f);
            for (int i = 0; i < 16; i++) {
                p.setAlpha(20 + i * 4);
                wave.reset();
                wave.moveTo(-edge, -35 + i * 4);
                wave.cubicTo(-edge / 2, 95 - i * 3, edge / 2, -105 + i * 3, edge, 30 - i * 4);
                c.drawPath(wave, p);
            }
        }
        float r = Ui.pro ? 64 : 77;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1);
        p.setColor(accent);
        for (int i = 1; i <= 3; i++) {
            p.setAlpha(92 - i * 24);
            c.drawCircle(0, 0, r + i * 11, p);
        }
        p.setStyle(Paint.Style.FILL);
        p.setColor(Ui.SURFACE);
        boolean gradient = !Ui.light && !Ui.pro;
        if (gradient) p.setShader(new LinearGradient(-r, -r, r, r, accent,
                state == AppState.ON ? 0xFF087F80 : 0xFF5032CD, Shader.TileMode.CLAMP));
        c.drawCircle(0, 0, r, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setColor(accent);
        p.setStrokeWidth(Ui.pro ? 2 : 1);
        c.drawCircle(0, 0, r, p);
        if (state == AppState.CONNECTING) {
            p.setStrokeWidth(3);
            float a = android.os.SystemClock.uptimeMillis() % 1200 * .3f;
            c.drawArc(-r-11, -r-11, r+11, r+11, a, 96, false, p);
            postInvalidateOnAnimation();
        }
        if (gradient) p.setColor(Color.WHITE);
        p.setStrokeWidth(5);
        c.drawArc(-23, -21, 23, 25, -53, 286, false, p);
        c.drawLine(0, -26, 0, 1, p);
    }
}
