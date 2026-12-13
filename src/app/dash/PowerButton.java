package app.dash;

import android.animation.ValueAnimator;
import android.content.Context;
import android.view.MotionEvent;
import android.graphics.*;
import android.view.View;

public class PowerButton extends View {
    private int state = -1;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path wave = new Path();

    private final ValueAnimator change = ValueAnimator.ofFloat(0f, 1f);
    private float progress = 1f;
    private int previous = AppState.OFF;
    private int cachedAccent, cachedShade;
    private Shader halo, face;

    public PowerButton(Context c) {
        super(c);
        setFocusable(true);
        change.setDuration(920);
        change.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                progress = a.getAnimatedFraction();
                invalidate();
            }
        });
        setState(AppState.OFF);
    }

    public void setState(int s) {
        if (state == s) return;
        change.cancel();
        previous = state;
        state = s;
        progress = 1f;
        if (isShown() && isLaidOut() && ValueAnimator.areAnimatorsEnabled()) {
            progress = 0f;
            change.start();
        }
        setContentDescription(s == AppState.OFF ? "Подключить VPN" : "Отключить VPN");
        invalidate();
    }

    @Override public CharSequence getAccessibilityClassName() {
        return android.widget.Button.class.getName();
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        float dx = event.getX() - getWidth() / 2f, dy = event.getY() - getHeight() / 2f;
        float radius = Math.min(getWidth(), getHeight()) * (Ui.pro ? 64 : 77) / 240f;
        if (dx * dx + dy * dy > radius * radius) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) return false;
            MotionEvent cancel = MotionEvent.obtain(event);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            super.onTouchEvent(cancel);
            cancel.recycle();
            return true;
        }
        return super.onTouchEvent(event);
    }

    @Override protected void onDetachedFromWindow() {
        change.cancel();
        progress = 1f;
        super.onDetachedFromWindow();
    }

    private static int blend(int from, int to, float t) {
        return Color.rgb(Math.round(Color.red(from) * (1-t) + Color.red(to) * t),
                Math.round(Color.green(from) * (1-t) + Color.green(to) * t),
                Math.round(Color.blue(from) * (1-t) + Color.blue(to) * t));
    }

    private static int glow(int s) {
        if (s == AppState.WAITING) return Ui.WARN;
        if (Ui.pro) return s == AppState.OFF ? Ui.SECOND : Ui.ACCENT;
        return s == AppState.ON ? Ui.SECOND : Ui.ACCENT;
    }

    private static int shade(int s) {
        return s == AppState.ON ? 0xFF087579 : s == AppState.WAITING ? 0xFF974816 : 0xFF5032CD;
    }

    @Override protected void onDraw(Canvas c) {
        float x = getWidth() / 2f, y = getHeight() / 2f;
        float unit = Math.min(x, y) / 120f;
        c.translate(x, y);
        c.scale(unit, unit);
        float edge = x / unit;
        boolean moving = ValueAnimator.areAnimatorsEnabled();
        boolean connecting = state == AppState.CONNECTING;
        boolean confirmed = previous == AppState.CONNECTING && state == AppState.ON;
        float mix = Math.min(1f, progress * 2);
        int accent = blend(glow(previous), glow(state), mix);
        int dark = blend(shade(previous), shade(state), mix);
        float phase = moving && connecting
                ? (float) Math.sin(android.os.SystemClock.uptimeMillis() % 4200 * Math.PI / 2100)
                : confirmed ? (float) Math.sin(progress * Math.PI) : 0;
        p.setColor(accent);
        if (Ui.pro) {
            p.setStyle(Paint.Style.FILL);
            for (float i = 0; i < edge; i += 13) {
                for (int j = -104; j <= 104; j += 13) {
                    p.setAlpha(Math.max(0, Math.round(61 * (1 - i*i/(edge*edge) - j*j/12000f))));
                    c.drawCircle(i, j, 1, p);
                    if (i > 0) c.drawCircle(-i, j, 1, p);
                }
            }
        } else if (!Ui.light) {
            p.setStyle(Paint.Style.FILL);
            if (halo == null || cachedAccent != accent || cachedShade != dark) {
                cachedAccent = accent;
                cachedShade = dark;
                halo = new RadialGradient(0, 0, 120, (accent & 0xffffff) | 0x78000000, Ui.BG, Shader.TileMode.CLAMP);
                face = new LinearGradient(-35, -77, 35, 77,
                        blend(accent, Color.WHITE, .24f), dark, Shader.TileMode.CLAMP);
            }
            p.setShader(halo);
            c.drawCircle(0, 0, 120, p);
            p.setShader(null);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(.95f);
            for (int sign = -1; sign <= 1; sign += 2) {
                float scale = sign + .35f * phase;
                p.setColor(sign == 1 ? accent : Ui.SECOND);
                for (int i = 0; i < 18; i++) {
                    p.setAlpha(24 + i * 4);
                    wave.reset();
                    wave.moveTo(-edge, scale * (25 + i*4));
                    wave.cubicTo(-edge * .52f, -scale * (150 - i*3), edge * .52f,
                            scale * (148 - i*3), edge, -scale * (24 + i*4));
                    c.drawPath(wave, p);
                }
            }
        }
        if (isPressed()) c.scale(.94f, .94f);
        float r = Ui.pro ? 64 : 77;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1);
        p.setColor(accent);
        for (int i = 1; i <= (Ui.light || Ui.pro ? 1 : 2); i++) {
            p.setAlpha(92 - i * 24);
            c.drawCircle(0, 0, r + i * 11, p);
        }
        p.setStyle(Paint.Style.FILL);
        if (Ui.pro) {
            c.save();
            for (int i = 0; i < 60; i++) {
                p.setAlpha(i % 5 == 0 ? 190 : 100);
                c.drawRect(-.65f, -97, .65f, i % 5 == 0 ? -86 : -91, p);
                c.rotate(6);
            }
            c.restore();
        }
        if (!Ui.light && confirmed && progress < 1f) {
            p.setStyle(Paint.Style.STROKE);
            p.setAlpha(Math.round(190 * (1-progress)));
            c.drawCircle(0, 0, r + progress * 40, p);
            p.setStyle(Paint.Style.FILL);
        }
        p.setColor(Ui.SURFACE);
        boolean gradient = !Ui.light && !Ui.pro;
        if (gradient) p.setShader(face);
        c.drawCircle(0, 0, r, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setColor(accent);
        p.setStrokeWidth(Ui.pro ? 2 : 1);
        c.drawCircle(0, 0, r, p);
        if (isFocused() && !isInTouchMode()) {
            p.setColor(Ui.FG);
            p.setStrokeWidth(2);
            c.drawCircle(0, 0, r + 5, p);
            p.setColor(accent);
        }
        if (state == AppState.CONNECTING) {
            p.setStrokeWidth(3);
            float a = moving ? android.os.SystemClock.uptimeMillis() % 1200 * .3f : -90;
            c.drawArc(-r-11, -r-11, r+11, r+11, a, 96, false, p);
            if (moving) postInvalidateOnAnimation();
        }
        if (gradient) p.setColor(Color.WHITE);
        p.setStrokeWidth(5);
        c.drawArc(-23, -21, 23, 25, -53, 286, false, p);
        c.drawLine(0, -26, 0, 1, p);
    }
}
