package com.example.sleepplayer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

import java.time.ZoneId;
import java.util.Locale;

/**
 * Zeichnet eine Nacht als Zeitachse: oben die Musik-Starts, eingefärbt nach Phase,
 * darunter in einer eigenen schmalen Spur die Meditationen.
 * Alle Nächte erhalten dieselbe Achse, damit sie untereinander vergleichbar sind.
 */
public class NightTimelineView extends View {

    // Palette auf Farbfehlsichtigkeit und Kontrast gegen #1E1E1E geprüft
    static final int COLOR_FALL_ASLEEP = 0xFF338CED;
    static final int COLOR_NIGHT       = 0xFFE76624;
    static final int COLOR_MORNING     = 0xFF00A888;
    static final int COLOR_DAY         = 0xFF8A8A8A;
    static final int COLOR_MEDITATION  = 0xFFD28E05;

    private static final float MUSIC_TOP_DP = 4, MUSIC_HEIGHT_DP = 16;
    private static final float MED_TOP_DP = 23, MED_HEIGHT_DP = 5;
    private static final float GRID_BOTTOM_DP = 32, HEIGHT_DP = 48;

    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint();
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;

    private NightAnalyzer.Night night;
    private ZoneId zone;
    private int axisStart;
    private int axisEnd;

    public NightTimelineView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        gridPaint.setColor(0x22FFFFFF);
        gridPaint.setStrokeWidth(Math.max(1f, density));
        labelPaint.setColor(0xB0FFFFFF);
        labelPaint.setTextSize(10 * getResources().getDisplayMetrics().scaledDensity);
        labelPaint.setTextAlign(Paint.Align.CENTER);
    }

    /** @param axisStart/axisEnd Achsenbereich in Minuten seit 12 Uhr mittags. */
    public void setData(NightAnalyzer.Night night, ZoneId zone, int axisStart, int axisEnd) {
        this.night = night;
        this.zone = zone;
        this.axisStart = axisStart;
        this.axisEnd = axisEnd;
        invalidate();
    }

    static int colorFor(NightAnalyzer.Session s) {
        if (s.meditation) return COLOR_MEDITATION;
        switch (s.phase) {
            case FALL_ASLEEP: return COLOR_FALL_ASLEEP;
            case NIGHT:       return COLOR_NIGHT;
            case MORNING:     return COLOR_MORNING;
            default:          return COLOR_DAY;
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec),
                Math.round(HEIGHT_DP * density));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (night == null || axisEnd <= axisStart) return;

        // Platz für halbe Stunden-Beschriftung an beiden Rändern
        float left = 10 * density;
        float width = getWidth() - 2 * left;
        float perMinute = width / (axisEnd - axisStart);

        int stepMin = (axisEnd - axisStart) > 16 * 60 ? 240 : 120;
        int firstTick = (axisStart + stepMin - 1) / stepMin * stepMin;
        for (int m = firstTick; m <= axisEnd; m += stepMin) {
            float x = left + (m - axisStart) * perMinute;
            canvas.drawLine(x, 0, x, GRID_BOTTOM_DP * density, gridPaint);
            canvas.drawText(String.format(Locale.GERMAN, "%02d", (12 + m / 60) % 24),
                    x, (HEIGHT_DP - 4) * density, labelPaint);
        }

        for (NightAnalyzer.Session s : night.sessions) {
            float x1 = left + (night.minuteOfNight(s.start, zone) - axisStart) * perMinute;
            float x2 = left + (night.minuteOfNight(s.end, zone) - axisStart) * perMinute;
            // Auch sehr kurze Starts müssen sichtbar bleiben
            x2 = Math.max(x2, x1 + 4 * density);
            float top = (s.meditation ? MED_TOP_DP : MUSIC_TOP_DP) * density;
            float height = (s.meditation ? MED_HEIGHT_DP : MUSIC_HEIGHT_DP) * density;
            float radius = Math.min(3 * density, (x2 - x1) / 2);
            barPaint.setColor(colorFor(s));
            canvas.drawRoundRect(x1, top, x2, top + height, radius, radius, barPaint);
        }
    }
}
