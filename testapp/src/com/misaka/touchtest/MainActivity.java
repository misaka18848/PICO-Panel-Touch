package com.misaka.touchtest;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Bundle;
import android.util.Log;
import android.util.SparseArray;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * Dark full-screen touch visualizer for panel_touch bring-up.
 * Supports up to 10 simultaneous pointers, keeps persistent trails of where
 * every pointer touched, and logs every down/up event to logcat tag
 * "PTTouchTest".
 */
public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        setContentView(new TouchView(this));
        Log.i("PTTouchTest", "TouchTest activity created");
    }

    static final class TouchView extends View {
        static final String TAG = "PTTouchTest";
        static final int[] COLORS = {
                0xFFFF5252, 0xFFFFB300, 0xFFFFEE58, 0xFF66BB6A, 0xFF26C6DA,
                0xFF42A5F5, 0xFF7E57C2, 0xFFEC407A, 0xFF26A69A, 0xFFD4E157
        };
        static final int BG = 0xFF070B10;
        static final int GRID = 0xFF121C28;
        static final int GRID_LABEL = 0xFF2D4054;
        static final int CYAN = 0xFF4DD0E1;

        static final class Ptr {
            int id;
            float x, y, pressure, size;
            int tool;
            long downTime;
            long downMillis;
        }

        static final class Trail {
            int id;
            int color;
            boolean active;
            final ArrayList<float[]> pts = new ArrayList<>();
        }

        final SparseArray<Ptr> active = new SparseArray<>();
        final SparseArray<Trail> activeTrails = new SparseArray<>();
        final ArrayList<Trail> trails = new ArrayList<>();
        final ArrayList<String> logs = new ArrayList<>();
        int totalEvents;
        int maxPointers;
        int maxSeenCount;
        long lastMoveLog;
        long frameNo;

        final Paint bg = new Paint();
        final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint mono = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint pill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        final Path path = new Path();
        final SimpleDateFormat tf = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

        TouchView(Context c) {
            super(c);
            setBackgroundColor(BG);
            bg.setColor(BG);
            grid.setColor(GRID);
            grid.setStrokeWidth(2f);
            text.setColor(Color.WHITE);
            text.setTextSize(30f);
            mono.setColor(0xFFB8D4E8);
            mono.setTextSize(23f);
            mono.setTypeface(android.graphics.Typeface.MONOSPACE);
            pill.setColor(0xCC000000);
            stroke.setStyle(Paint.Style.STROKE);
            fill.setStyle(Paint.Style.FILL);
        }

        void addLog(String s) {
            String line = tf.format(new Date()) + "  " + s;
            logs.add(line);
            while (logs.size() > 40) logs.remove(0);
            Log.i(TAG, s);
        }

        void clearAll() {
            active.clear();
            activeTrails.clear();
            trails.clear();
            logs.clear();
            totalEvents = 0;
            maxPointers = 0;
            maxSeenCount = 0;
            addLog("CLEARED");
            invalidate();
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            int idx = ev.getActionIndex();
            int n = ev.getPointerCount();
            if (n > maxPointers) maxPointers = n;
            if (n > maxSeenCount) maxSeenCount = n;
            totalEvents++;

            if (action == MotionEvent.ACTION_DOWN && getWidth() > 0
                    && ev.getX() >= getWidth() - 190 && ev.getY() <= 82) {
                clearAll();
                return true;
            }

            switch (action) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN: {
                    int id = ev.getPointerId(idx);
                    Ptr p = new Ptr();
                    p.id = id;
                    p.x = ev.getX(idx);
                    p.y = ev.getY(idx);
                    p.pressure = ev.getPressure(idx);
                    p.size = ev.getSize(idx);
                    p.tool = ev.getToolType(idx);
                    p.downTime = ev.getEventTime();
                    p.downMillis = System.currentTimeMillis();
                    active.put(id, p);
                    Trail tr = new Trail();
                    tr.id = id;
                    tr.color = COLORS[id % COLORS.length];
                    tr.active = true;
                    tr.pts.add(new float[]{p.x, p.y});
                    trails.add(tr);
                    if (trails.size() > 160) {
                        // drop an old inactive trail, never the one just added
                        for (int k = 0; k < trails.size() - 1; k++) {
                            if (!trails.get(k).active) { trails.remove(k); break; }
                        }
                    }
                    activeTrails.put(id, tr);
                    addLog("DOWN id=" + id + " (" + (int) p.x + "," + (int) p.y
                            + ") n=" + ev.getPointerCount() + " tool=" + p.tool
                            + " p=" + fmt(p.pressure));
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    for (int i = 0; i < n; i++) {
                        int id = ev.getPointerId(i);
                        Ptr p = active.get(id);
                        if (p == null) {
                            p = new Ptr();
                            p.id = id;
                            p.downTime = ev.getEventTime();
                            p.downMillis = System.currentTimeMillis();
                            active.put(id, p);
                            Trail tr = new Trail();
                            tr.id = id;
                            tr.color = COLORS[id % COLORS.length];
                            tr.active = true;
                            trails.add(tr);
                            activeTrails.put(id, tr);
                        }
                        float nx = ev.getX(i), ny = ev.getY(i);
                        p.x = nx;
                        p.y = ny;
                        p.pressure = ev.getPressure(i);
                        p.size = ev.getSize(i);
                        Trail tr = activeTrails.get(id);
                        if (tr != null) {
                            float[] last = tr.pts.get(tr.pts.size() - 1);
                            float dx = nx - last[0], dy = ny - last[1];
                            if (dx * dx + dy * dy >= 4f) {
                                tr.pts.add(new float[]{nx, ny});
                                if (tr.pts.size() > 900) {
                                    tr.pts.subList(0, 300).clear();
                                }
                            }
                        }
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastMoveLog >= 250) {
                        lastMoveLog = now;
                        StringBuilder sb = new StringBuilder("MOVE n=").append(n).append(":");
                        for (int i = 0; i < n; i++) {
                            sb.append(" id").append(ev.getPointerId(i))
                              .append("=(").append((int) ev.getX(i)).append(',')
                              .append((int) ev.getY(i)).append(')');
                        }
                        Log.i(TAG, sb.toString());
                    }
                    break;
                }
                case MotionEvent.ACTION_POINTER_UP:
                case MotionEvent.ACTION_UP: {
                    int id = ev.getPointerId(idx);
                    Ptr p = active.get(id);
                    active.remove(id);
                    Trail tr = activeTrails.get(id);
                    if (tr != null) {
                        tr.active = false;
                        activeTrails.remove(id);
                    }
                    addLog("UP   id=" + id + " (" + (int) ev.getX(idx) + ","
                            + (int) ev.getY(idx) + ") n=" + active.size());
                    break;
                }
                case MotionEvent.ACTION_CANCEL: {
                    for (int i = 0; i < activeTrails.size(); i++) {
                        activeTrails.valueAt(i).active = false;
                    }
                    active.clear();
                    activeTrails.clear();
                    addLog("CANCEL n=" + n);
                    break;
                }
                default:
                    break;
            }
            invalidate();
            return true;
        }

        static String fmt(float v) {
            return String.format(Locale.US, "%.2f", v);
        }

        @Override
        protected void onDraw(Canvas c) {
            frameNo++;
            int w = getWidth(), h = getHeight();
            c.drawColor(BG);

            // grid every 100 px, labels every 200 px
            grid.setStrokeWidth(2f);
            for (int x = 100; x < w; x += 100) {
                c.drawLine(x, 0, x, h, grid);
            }
            for (int y = 100; y < h; y += 100) {
                c.drawLine(0, y, w, y, grid);
            }
            grid.setColor(GRID_LABEL);
            grid.setStrokeWidth(3f);
            for (int x = 200; x < w; x += 200) {
                c.drawLine(x, 0, x, h, grid);
            }
            for (int y = 200; y < h; y += 200) {
                c.drawLine(0, y, w, y, grid);
            }
            grid.setStrokeWidth(2f);
            grid.setColor(GRID);
            text.setColor(GRID_LABEL);
            text.setTextSize(20f);
            for (int x = 200; x < w; x += 200) {
                c.drawText(String.valueOf(x), x + 6, 24, text);
            }
            for (int y = 200; y < h; y += 200) {
                c.drawText(String.valueOf(y), 6, y - 6, text);
            }

            // persistent trails
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            for (Trail tr : trails) {
                int cnt = tr.pts.size();
                if (cnt == 0) continue;
                path.reset();
                float[] p0 = tr.pts.get(0);
                path.moveTo(p0[0], p0[1]);
                for (int i = 1; i < cnt; i++) {
                    float[] p = tr.pts.get(i);
                    path.lineTo(p[0], p[1]);
                }
                stroke.setColor(tr.color);
                stroke.setAlpha(tr.active ? 255 : 150);
                stroke.setStrokeWidth(tr.active ? 9f : 5f);
                c.drawPath(path, stroke);
                float[] last = tr.pts.get(cnt - 1);
                fill.setColor(tr.color);
                fill.setAlpha(tr.active ? 255 : 120);
                c.drawCircle(last[0], last[1], tr.active ? 8f : 5f, fill);
            }

            // active pointers
            for (int i = 0; i < active.size(); i++) {
                Ptr p = active.valueAt(i);
                int color = COLORS[p.id % COLORS.length];
                float rad = 34f + p.pressure * 22f;
                fill.setColor(color);
                fill.setAlpha(55);
                c.drawCircle(p.x, p.y, rad, fill);
                stroke.setColor(color);
                stroke.setAlpha(255);
                stroke.setStrokeWidth(6f);
                c.drawCircle(p.x, p.y, rad, stroke);
                c.drawLine(p.x - rad - 14, p.y, p.x + rad + 14, p.y, stroke);
                c.drawLine(p.x, p.y - rad - 14, p.x, p.y + rad + 14, stroke);
                fill.setColor(color);
                fill.setAlpha(255);
                c.drawCircle(p.x, p.y, 7f, fill);

                String label = "id=" + p.id + " (" + (int) p.x + "," + (int) p.y + ")";
                text.setColor(Color.WHITE);
                text.setTextSize(26f);
                text.setFakeBoldText(true);
                float tw = text.measureText(label);
                float lx = p.x + rad + 16;
                float ly = p.y - rad - 12;
                if (lx + tw + 20 > w) lx = p.x - rad - 16 - tw - 20;
                if (ly - 30 < 0) ly = p.y + rad + 36;
                r.set(lx, ly - 30, lx + tw + 20, ly + 8);
                pill.setColor(color);
                pill.setAlpha(210);
                c.drawRoundRect(r, 8, 8, pill);
                text.setColor(0xFF05070A);
                c.drawText(label, lx + 10, ly - 3, text);
                text.setFakeBoldText(false);
            }

            // HUD
            text.setColor(Color.WHITE);
            text.setTextSize(36f);
            text.setFakeBoldText(true);
            c.drawText("10-Finger Touch Test", 28, 52, text);
            text.setFakeBoldText(false);
            text.setTextSize(27f);
            text.setColor(CYAN);
            c.drawText("active=" + active.size() + "   max_now=" + maxPointers
                    + "   max_seen=" + maxSeenCount + "   events=" + totalEvents,
                    28, 94, text);
            text.setColor(0xFF9FB3C8);
            text.setTextSize(22f);
            c.drawText("display=" + w + "x" + h + "   dark test surface for panel_touch",
                    28, 128, text);

            // clear button
            r.set(w - 180, 20, w - 20, 76);
            fill.setColor(0xFF152230);
            fill.setAlpha(235);
            c.drawRoundRect(r, 12, 12, fill);
            stroke.setColor(CYAN);
            stroke.setAlpha(255);
            stroke.setStrokeWidth(3f);
            c.drawRoundRect(r, 12, 12, stroke);
            text.setColor(CYAN);
            text.setTextSize(26f);
            text.setFakeBoldText(true);
            String clr = "清空 CLEAR";
            float cw = text.measureText(clr);
            c.drawText(clr, (w - 180 + w - 20) / 2f - cw / 2f, 56, text);
            text.setFakeBoldText(false);

            // latest event log panel (bottom-left)
            int show = Math.min(10, logs.size());
            if (show > 0) {
                float lh = 30f;
                float boxH = 16 + lh * (show + 1);
                r.set(16, h - boxH - 16, 760, h - 16);
                fill.setColor(0xD80A1118);
                c.drawRoundRect(r, 10, 10, fill);
                stroke.setColor(0xFF24405A);
                stroke.setStrokeWidth(2f);
                c.drawRoundRect(r, 10, 10, stroke);
                mono.setColor(CYAN);
                c.drawText("EVENT LOG (latest first)  frame=" + frameNo, 30, h - boxH + 12, mono);
                for (int i = 0; i < show; i++) {
                    String line = logs.get(logs.size() - 1 - i);
                    mono.setColor(i == 0 ? Color.WHITE : 0xFF9FB3C8);
                    c.drawText(line, 30, h - boxH + 12 + lh * (i + 1), mono);
                }
            }
            if (active.size() == 0 && trails.isEmpty()) {
                text.setColor(0xFF546E7A);
                text.setTextSize(34f);
                c.drawText("touch anywhere with up to 10 fingers", 28, h / 2f + 20, text);
            }
        }
    }
}
