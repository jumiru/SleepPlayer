package com.example.sleepplayer;

import android.graphics.Typeface;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.card.MaterialCardView;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Schlaf-Verlauf: Statistik über einen Zeitraum und darunter eine Zeitachse pro Nacht. */
public class HistoryActivity extends AppCompatActivity {

    private static final int TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int TEXT_SECONDARY = 0xB0FFFFFF;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.GERMAN);
    private static final DateTimeFormatter EVENING = DateTimeFormatter.ofPattern("EE d. MMM", Locale.GERMAN);
    private static final DateTimeFormatter NEXT_DAY = DateTimeFormatter.ofPattern("EE d. MMM yyyy", Locale.GERMAN);

    private final ZoneId zone = ZoneId.systemDefault();
    private final HistoryAdapter adapter = new HistoryAdapter();
    /** Aufgeklappte Nächte – überlebt Zeitraumwechsel und Neuladen. */
    private final Set<LocalDate> expanded = new HashSet<>();

    private List<NightAnalyzer.Night> allNights = new ArrayList<>();
    private List<NightAnalyzer.Night> nights = new ArrayList<>();
    private NightAnalyzer.Stats stats = new NightAnalyzer.Stats();
    private long nightsInRange = 0;
    private int axisStart;
    private int axisEnd;

    private MaterialButtonToggleGroup rangeGroup;
    private RecyclerView recyclerView;
    private TextView tvEmpty;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_history);

        rangeGroup = findViewById(R.id.rangeGroup);
        recyclerView = findViewById(R.id.rvHistory);
        tvEmpty = findViewById(R.id.tvHistoryEmpty);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));
        recyclerView.setAdapter(adapter);

        findViewById(R.id.btnHistoryBack).setOnClickListener(v -> finish());
        rangeGroup.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (isChecked) applyRange();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        PlaybackHistory.getInstance(this).load(segments -> {
            if (isDestroyed()) return;
            allNights = NightAnalyzer.buildNights(segments, zone);
            applyRange();
        });
    }

    private void applyRange() {
        int checked = rangeGroup.getCheckedButtonId();
        LocalDate current = NightAnalyzer.nightOf(System.currentTimeMillis(), zone);
        LocalDate from;
        if (checked == R.id.btnRange7) {
            from = current.minusDays(6);
        } else if (checked == R.id.btnRange30) {
            from = current.minusDays(29);
        } else if (checked == R.id.btnRange90) {
            from = current.minusDays(89);
        } else {
            from = LocalDate.MIN;
        }
        // Vor Beginn der Aufzeichnung gibt es keine Daten → solche Nächte nicht als ungenutzt zählen
        if (!allNights.isEmpty()) {
            LocalDate oldest = allNights.get(allNights.size() - 1).date;
            if (from.isBefore(oldest)) from = oldest;
        }

        nights = new ArrayList<>();
        for (NightAnalyzer.Night n : allNights) {
            if (!n.date.isBefore(from)) nights.add(n);
        }
        nightsInRange = nights.isEmpty() ? 0
                : Math.max(nights.size(), ChronoUnit.DAYS.between(from, current) + 1);
        stats = NightAnalyzer.computeStats(nights, zone);

        // Gemeinsame Achse: 20–10 Uhr, bei Bedarf auf volle Stunden erweitert
        axisStart = 8 * 60;
        axisEnd = 22 * 60;
        for (NightAnalyzer.Night n : nights) {
            for (NightAnalyzer.Session s : n.sessions) {
                axisStart = Math.min(axisStart, n.minuteOfNight(s.start, zone) / 60 * 60);
                axisEnd = Math.max(axisEnd, (n.minuteOfNight(s.end, zone) + 59) / 60 * 60);
            }
        }

        tvEmpty.setText(allNights.isEmpty()
                ? R.string.history_empty : R.string.history_empty_range);
        tvEmpty.setVisibility(nights.isEmpty() ? View.VISIBLE : View.GONE);
        recyclerView.setVisibility(nights.isEmpty() ? View.GONE : View.VISIBLE);
        adapter.notifyDataSetChanged();
    }

    // ===== Statistik-Kopf =====

    private void fillHeader(LinearLayout root) {
        root.removeAllViews();
        addTileRow(root,
                tile("Ø Einschlaf-Spielzeit",
                        stats.fallAsleepNights > 0 ? duration(stats.fallAsleepAvgMs) : "–",
                        stats.fallAsleepNights > 0
                                ? duration(stats.fallAsleepMinMs) + " bis " + duration(stats.fallAsleepMaxMs)
                                : "keine Daten"),
                tile("Ø Einschlaf-Start",
                        stats.avgFirstStartMinute >= 0 ? clock(stats.avgFirstStartMinute) : "–",
                        "erster Start am Abend"));
        addTileRow(root,
                tile("Starts", String.valueOf(stats.starts),
                        String.format(Locale.GERMAN, "Ø %.1f pro genutzter Nacht",
                                stats.starts / (float) Math.max(1, stats.nightsUsed))),
                tile("Genutzte Nächte", stats.nightsUsed + " von " + nightsInRange,
                        "Spielzeit " + duration(stats.playedMs)));
        addTileRow(root,
                tile("Nachts erneut", nightCount(stats.nightsWithNightStart),
                        stats.nightStarts + "× gestartet"),
                tile("Morgens", nightCount(stats.nightsWithMorningStart),
                        stats.morningStarts + "× gestartet"));
        addTileRow(root,
                tile("Vom Timer beendet", stats.timerEnds + " von " + stats.starts,
                        "Starts bis zum Ende gelaufen"),
                tile("Meditationen", String.valueOf(stats.meditations), "4-7-8 Atemübung"));

        if (!stats.topTracks.isEmpty()) {
            root.addView(heading("Am längsten gehört"));
            for (NightAnalyzer.TrackTotal t : stats.topTracks) {
                TextView tv = text("", 13, TEXT_PRIMARY);
                SpannableStringBuilder sb = new SpannableStringBuilder(t.title);
                appendColored(sb, "  " + duration(t.playedMs) + " · "
                        + nightCount(t.nights), TEXT_SECONDARY);
                tv.setText(sb);
                tv.setPadding(dp(4), dp(3), dp(4), dp(3));
                root.addView(tv);
            }
        }

        root.addView(heading("Nächte"));
        SpannableStringBuilder legend = new SpannableStringBuilder();
        appendLegend(legend, "Einschlafen", NightTimelineView.COLOR_FALL_ASLEEP);
        appendLegend(legend, "Nachts", NightTimelineView.COLOR_NIGHT);
        appendLegend(legend, "Morgens", NightTimelineView.COLOR_MORNING);
        appendLegend(legend, "Tagsüber", NightTimelineView.COLOR_DAY);
        appendLegend(legend, "Meditation", NightTimelineView.COLOR_MEDITATION);
        TextView tvLegend = text("", 12, TEXT_SECONDARY);
        tvLegend.setText(legend);
        tvLegend.setPadding(dp(4), 0, dp(4), dp(4));
        root.addView(tvLegend);
        TextView hint = text("Nacht antippen für Titel und Uhrzeiten", 12, TEXT_SECONDARY);
        hint.setPadding(dp(4), 0, dp(4), dp(6));
        root.addView(hint);
    }

    private void addTileRow(LinearLayout root, View left, View right) {
        LinearLayout row = new LinearLayout(this);
        row.setBaselineAligned(false);
        for (View v : new View[]{left, right}) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            p.setMargins(dp(4), dp(4), dp(4), dp(4));
            row.addView(v, p);
        }
        root.addView(row);
    }

    private View tile(String label, String value, String sub) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        box.addView(text(label, 12, TEXT_SECONDARY));
        TextView tvValue = text(value, 20, TEXT_PRIMARY);
        tvValue.setTypeface(null, Typeface.BOLD);
        box.addView(tvValue);
        box.addView(text(sub, 12, TEXT_SECONDARY));
        MaterialCardView card = card();
        card.addView(box);
        return card;
    }

    private TextView heading(String s) {
        TextView tv = text(s, 16, TEXT_PRIMARY);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(dp(4), dp(16), dp(4), dp(4));
        return tv;
    }

    // ===== Nacht-Karte =====

    private String nightTitle(NightAnalyzer.Night n) {
        return EVENING.format(n.date) + " → " + NEXT_DAY.format(n.date.plusDays(1));
    }

    private String nightSummary(NightAnalyzer.Night n) {
        List<String> parts = new ArrayList<>();
        if (n.starts() > 0) parts.add(n.starts() == 1 ? "1 Start" : n.starts() + " Starts");
        if (n.fallAsleepMs() > 0) parts.add("Einschlafen " + duration(n.fallAsleepMs()));
        if (n.starts(NightAnalyzer.Phase.NIGHT) > 0) {
            parts.add("nachts " + n.starts(NightAnalyzer.Phase.NIGHT) + "×");
        }
        if (n.starts(NightAnalyzer.Phase.MORNING) > 0) {
            parts.add("morgens " + n.starts(NightAnalyzer.Phase.MORNING) + "×");
        }
        if (n.starts(NightAnalyzer.Phase.DAY) > 0) {
            parts.add("tagsüber " + n.starts(NightAnalyzer.Phase.DAY) + "×");
        }
        if (n.meditations() > 0) parts.add("Meditation " + n.meditations() + "×");
        return String.join(" · ", parts);
    }

    private CharSequence nightDetails(NightAnalyzer.Night n) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        for (NightAnalyzer.Session s : n.sessions) {
            if (sb.length() > 0) sb.append("\n\n");
            appendColored(sb, "● ", NightTimelineView.colorFor(s));
            sb.append(time(s.start)).append(" – ").append(time(s.end))
                    .append("  ").append(s.meditation ? "Meditation" : phaseName(s.phase));
            appendColored(sb, "\n" + duration(s.playedMs) + " · " + reasonText(s.endReason()),
                    TEXT_SECONDARY);
            if (s.meditation) continue;
            for (PlaybackHistory.Segment seg : s.segments) {
                String artist = seg.artist == null || seg.artist.isEmpty()
                        || seg.artist.startsWith("<") ? "" : " – " + seg.artist;
                sb.append("\n").append(time(seg.start)).append("  ")
                        .append(seg.title != null ? seg.title : "Unbekannter Titel");
                appendColored(sb, artist + " (" + duration(seg.end - seg.start) + ")", TEXT_SECONDARY);
            }
        }
        return sb;
    }

    private static String phaseName(NightAnalyzer.Phase phase) {
        switch (phase) {
            case FALL_ASLEEP: return "Einschlafen";
            case NIGHT:       return "Nachts";
            case MORNING:     return "Morgens";
            default:          return "Tagsüber";
        }
    }

    private static String reasonText(PlaybackHistory.EndReason reason) {
        switch (reason) {
            case OPEN:           return "läuft gerade";
            case TIMER:          return "Timer abgelaufen";
            case PAUSE:          return "von Hand beendet";
            case STOP:           return "gestoppt";
            case OUTPUT_REMOVED: return "Kopfhörer getrennt";
            case FOCUS_LOSS:     return "von anderer App unterbrochen";
            case MEDITATION:     return "Wechsel zur Meditation";
            case COMPLETED:      return "vollständig";
            case ERROR:          return "Wiedergabefehler";
            case ABORTED:        return "App wurde beendet";
            default:             return "Titel zu Ende";
        }
    }

    // ===== Hilfsmethoden =====

    private String time(long ms) {
        return TIME.format(Instant.ofEpochMilli(ms).atZone(zone));
    }

    private static String clock(int minutesSinceNoon) {
        int m = (minutesSinceNoon + 12 * 60) % (24 * 60);
        return String.format(Locale.GERMAN, "%02d:%02d", m / 60, m % 60);
    }

    private static String duration(long ms) {
        if (ms < 60_000L) return ms / 1000 + "\u00A0s";
        long min = Math.round(ms / 60_000.0);
        return min < 60 ? min + "\u00A0min" : String.format(Locale.GERMAN, "%d:%02d\u00A0h", min / 60, min % 60);
    }

    private static String nightCount(int n) {
        return n == 1 ? "1 Nacht" : n + " Nächte";
    }

    private static void appendColored(SpannableStringBuilder sb, String s, int color) {
        int from = sb.length();
        sb.append(s);
        sb.setSpan(new ForegroundColorSpan(color), from, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private static void appendLegend(SpannableStringBuilder sb, String label, int color) {
        if (sb.length() > 0) sb.append("   ");
        appendColored(sb, "●\u00A0", color);
        sb.append(label);
    }

    private TextView text(String s, int sp, int color) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        return tv;
    }

    private MaterialCardView card() {
        MaterialCardView card = new MaterialCardView(this);
        card.setCardBackgroundColor(getColor(R.color.surface));
        card.setRadius(dp(12));
        card.setStrokeWidth(0);
        return card;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ===== Adapter: Position 0 = Statistik, danach eine Karte pro Nacht =====

    private class HistoryAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        @Override
        public int getItemCount() {
            return nights.isEmpty() ? 0 : nights.size() + 1;
        }

        @Override
        public int getItemViewType(int position) {
            return position == 0 ? 0 : 1;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            if (viewType == 0) {
                LinearLayout root = new LinearLayout(HistoryActivity.this);
                root.setOrientation(LinearLayout.VERTICAL);
                root.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerView.ViewHolder(root) {};
            }
            return new NightHolder(card());
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            if (position == 0) {
                fillHeader((LinearLayout) holder.itemView);
            } else {
                ((NightHolder) holder).bind(nights.get(position - 1));
            }
        }
    }

    private class NightHolder extends RecyclerView.ViewHolder {
        private final TextView tvTitle = text("", 14, TEXT_PRIMARY);
        private final TextView tvSummary = text("", 12, TEXT_SECONDARY);
        private final TextView tvDetails = text("", 13, TEXT_PRIMARY);
        private final NightTimelineView timeline = new NightTimelineView(HistoryActivity.this);

        NightHolder(MaterialCardView card) {
            super(card);
            RecyclerView.LayoutParams p = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.setMargins(dp(4), dp(4), dp(4), dp(4));
            card.setLayoutParams(p);

            LinearLayout box = new LinearLayout(HistoryActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(12), dp(10), dp(12), dp(8));
            tvTitle.setTypeface(null, Typeface.BOLD);
            tvSummary.setPadding(0, dp(2), 0, dp(8));
            tvDetails.setPadding(0, dp(8), 0, dp(6));
            tvDetails.setLineSpacing(dp(2), 1f);
            box.addView(tvTitle);
            box.addView(tvSummary);
            box.addView(timeline);
            box.addView(tvDetails);
            card.addView(box);
        }

        void bind(NightAnalyzer.Night n) {
            tvTitle.setText(nightTitle(n));
            tvSummary.setText(nightSummary(n));
            timeline.setData(n, zone, axisStart, axisEnd);
            boolean open = expanded.contains(n.date);
            tvDetails.setVisibility(open ? View.VISIBLE : View.GONE);
            tvDetails.setText(open ? nightDetails(n) : "");
            itemView.setOnClickListener(v -> {
                if (!expanded.remove(n.date)) expanded.add(n.date);
                int pos = getAdapterPosition();
                if (pos != RecyclerView.NO_POSITION) adapter.notifyItemChanged(pos);
            });
        }
    }
}
