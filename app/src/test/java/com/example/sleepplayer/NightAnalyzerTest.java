package com.example.sleepplayer;

import static org.junit.Assert.assertEquals;

import com.example.sleepplayer.NightAnalyzer.Night;
import com.example.sleepplayer.NightAnalyzer.Phase;
import com.example.sleepplayer.NightAnalyzer.Stats;
import com.example.sleepplayer.PlaybackHistory.EndReason;
import com.example.sleepplayer.PlaybackHistory.Segment;

import org.junit.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class NightAnalyzerTest {

    private static final ZoneId ZONE = ZoneId.of("Europe/Berlin");
    private static final long MIN = 60_000L;

    private static Segment seg(boolean med, String start, int minutes, String title, EndReason r) {
        long s = LocalDateTime.parse(start).atZone(ZONE).toInstant().toEpochMilli();
        return new Segment(med, s, s + minutes * MIN, title, "x", r);
    }

    private static Segment music(String start, int minutes, String title, EndReason r) {
        return seg(false, start, minutes, title, r);
    }

    @Test
    public void typicalNightIsSplitIntoPhases() {
        List<Night> nights = NightAnalyzer.buildNights(Arrays.asList(
                music("2026-12-01T23:00", 10, "A", EndReason.TRACK_END),
                music("2026-12-01T23:10", 20, "B", EndReason.TIMER),      // gleicher Start
                music("2026-12-01T23:45", 30, "A", EndReason.TIMER),      // noch wach
                music("2026-12-02T03:00", 30, "C", EndReason.TIMER),
                music("2026-12-02T07:00", 5, "C", EndReason.PAUSE)), ZONE);

        assertEquals(1, nights.size());
        Night n = nights.get(0);
        assertEquals(LocalDate.of(2026, 12, 1), n.date);
        assertEquals(4, n.starts());
        assertEquals(2, n.starts(Phase.FALL_ASLEEP));
        assertEquals(1, n.starts(Phase.NIGHT));
        assertEquals(1, n.starts(Phase.MORNING));
        assertEquals(60 * MIN, n.fallAsleepMs());
        assertEquals(11 * 60, n.fallAsleepStartMinute(ZONE));

        Stats st = NightAnalyzer.computeStats(nights, ZONE);
        assertEquals(3, st.timerEnds);
        assertEquals(95 * MIN, st.playedMs);
        assertEquals("A", st.topTracks.get(0).title);
        assertEquals(40 * MIN, st.topTracks.get(0).playedMs);
        assertEquals(1, st.topTracks.get(0).nights);
    }

    @Test
    public void meditationIsNoStartButKeepsFallAsleepPhaseGoing() {
        Night n = NightAnalyzer.buildNights(Arrays.asList(
                music("2026-12-01T23:00", 10, "A", EndReason.MEDITATION),
                seg(true, "2026-12-01T23:35", 5, null, EndReason.COMPLETED),
                music("2026-12-02T00:05", 30, "A", EndReason.TIMER)), ZONE).get(0);
        assertEquals(2, n.starts());
        assertEquals(1, n.meditations());
        assertEquals(40 * MIN, n.fallAsleepMs());
    }

    @Test
    public void afternoonDoesNotCountAsFallingAsleep() {
        Night n = NightAnalyzer.buildNights(Arrays.asList(
                music("2026-12-01T15:00", 20, "A", EndReason.PAUSE),
                music("2026-12-01T23:00", 30, "A", EndReason.TIMER)), ZONE).get(0);
        assertEquals(1, n.starts(Phase.DAY));
        assertEquals(30 * MIN, n.fallAsleepMs());
    }

    @Test
    public void averageStartTimeWorksAcrossMidnightAndNewestNightIsFirst() {
        List<Night> nights = NightAnalyzer.buildNights(Arrays.asList(
                music("2026-12-01T23:30", 30, "A", EndReason.TIMER),
                music("2026-12-03T00:30", 10, "A", EndReason.TIMER)), ZONE);
        assertEquals(LocalDate.of(2026, 12, 2), nights.get(0).date);
        Stats st = NightAnalyzer.computeStats(nights, ZONE);
        assertEquals(12 * 60, st.avgFirstStartMinute); // 00:00 Uhr
        assertEquals(20 * MIN, st.fallAsleepAvgMs);
        assertEquals(10 * MIN, st.fallAsleepMinMs);
        assertEquals(30 * MIN, st.fallAsleepMaxMs);
    }

    @Test
    public void emptyHistory() {
        Stats st = NightAnalyzer.computeStats(
                NightAnalyzer.buildNights(Collections.emptyList(), ZONE), ZONE);
        assertEquals(0, st.starts);
        assertEquals(-1, st.avgFirstStartMinute);
    }
}
