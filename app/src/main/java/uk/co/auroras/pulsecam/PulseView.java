package uk.co.auroras.pulsecam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/** Draws the live pulse waveform. */
final class PulseView extends View {

    private final float[] data = new float[150];   // ~5 s at 30 fps
    private int n;
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint();
    private final Path path = new Path();

    PulseView(Context c) {
        super(c);
        line.setColor(Color.rgb(255, 72, 96));
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(5 * getResources().getDisplayMetrics().density / 2f);
        line.setStrokeJoin(Paint.Join.ROUND);
        grid.setColor(Color.argb(40, 255, 255, 255));
        grid.setStrokeWidth(1);
    }

    void update(PulseDetector d) {
        n = d.copyWave(data);
        invalidate();
    }

    void clear() {
        n = 0;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        for (int i = 1; i < 4; i++) c.drawLine(0, h * i / 4f, w, h * i / 4f, grid);
        if (n < 2) return;
        float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) { min = Math.min(min, data[i]); max = Math.max(max, data[i]); }
        float range = Math.max(max - min, 1e-3f);
        float pad = h * 0.1f;
        float step = w / (float) (data.length - 1);
        float x0 = w - (n - 1) * step;
        path.reset();
        for (int i = 0; i < n; i++) {
            float x = x0 + i * step;
            float y = h - pad - (data[i] - min) / range * (h - 2 * pad);
            if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
        }
        c.drawPath(path, line);
    }
}
