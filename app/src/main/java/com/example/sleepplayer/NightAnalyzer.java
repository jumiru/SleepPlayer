package com.example.sleepplayer;

import com.example.sleepplayer.PlaybackHistory.EndReason;
import com.example.sleepplayer.PlaybackHistory.Segment;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Leitet aus den gespeicherten Segmenten Nächte, Starts und Statistik ab.
 * Reine Java-Logik ohne Android-Abhängigkeiten (siehe NightAnalyzerTest).
 *
 * Eine Nacht reicht von 12 Uhr bis 12 Uhr und trägt das Datum des Abends.
 */
public final class NightAnalyzer {

    /** Pausen bis zu dieser Länge zählen nicht als neuer Start. */
    static final long SESSION_GAP_MS = 2 * 60_000L;
    /** Wer so schnell nach dem Ende neu startet, war vermutlich noch wach → gleiche Einschlafphase. */
    static final long FALL_ASLEEP_GAP_MS = 30 * 60_000L;
    static final int EVENING_START_HOUR = 20;
    static final int MORNING_START_HOUR = 5;
    private static final int NIGHT_SPLIT_HOUR = 12;

    public enum Phase { FALL_ASLEEP, NIGHT, MORNING, DAY }

    /** Ein Start des Players (mehrere Titel am Stück) oder eine Meditation. */
    public static class Session {
        public final boolean meditation;
        public final List<Segment> segments = new ArrayList<>();
        public Phase phase;
        public long start;
        public long end;
        public long playedMs;

        Session(Segment first) {
            meditation = first.meditation;
            start = first.start;
            add(first);
        }

        void add(Segment s) {
            segments.add(s);
            end = Math.max(end, s.end);
            playedMs += s.end - s.start;
        }

        public EndReason endReason() {
            return segments.get(segments.size() - 1).endReason;
        }
    }

    public static class Night {
        public final LocalDate date;
        public final List<Session> sessions = new ArrayList<>();

        Night(LocalDate date) {
            this.date = date;
        }

        /** Anzahl Musik-Starts (ohne Meditation). */
        public int starts() {
            int n = 0;
            for (Session s : sessions) if (!s.meditation) n++;
            return n;
        }

        public int starts(Phase phase) {
            int n = 0;
            for (Session s : sessions) if (!s.meditation && s.phase == phase) n++;
            return n;
        }

        public int meditations() {
            return sessions.size() - starts();
        }

        public long playedMs() {
            long sum = 0;
            for (Session s : sessions) if (!s.meditation) sum += s.playedMs;
            return sum;
        }

        /** Gespielte Musik in der Einschlafphase; 0 wenn es keine gab. */
        public long fallAsleepMs() {
            long sum = 0;
            for (Session s : sessions) {
                if (!s.meditation && s.phase == Phase.FALL_ASLEEP) sum += s.playedMs;
            }
            return sum;
        }

        /** Beginn der Einschlafphase in Minuten seit 12 Uhr, -1 wenn es keine gab. */
        public int fallAsleepStartMinute(ZoneId zone) {
            for (Session s : sessions) {
                if (s.phase == Phase.FALL_ASLEEP) return minuteOfNight(s.start, zone);
            }
            return -1;
        }

        /** Uhrzeit als Minuten seit 12 Uhr mittags am Datum dieser Nacht. */
        public int minuteOfNight(long timeMs, ZoneId zone) {
            return (int) Duration.between(date.atTime(NIGHT_SPLIT_HOUR, 0),
                    local(timeMs, zone)).toMinutes();
        }
    }

    public static class TrackTotal {
        public final String title;
        public long playedMs;
        public int nights;
        private LocalDate lastNight;

        TrackTotal(String title) {
            this.title = title;
        }
    }

    public static class Stats {
        public int nightsUsed;
        public int starts;
        public int timerEnds;
        public int nightsWithNightStart;
        public int nightStarts;
        public int nightsWithMorningStart;
        public int morningStarts;
        public int meditations;
        public long playedMs;
        /** Anzahl Nächte, aus denen die Einschlaf-Werte stammen. */
        public int fallAsleepNights;
        public long fallAsleepAvgMs;
        public long fallAsleepMinMs;
        public long fallAsleepMaxMs;
        /** Minuten seit 12 Uhr mittags, -1 = keine Daten. */
        public int avgFirstStartMinute = -1;
        public final List<TrackTotal> topTracks = new ArrayList<>();
    }

    private NightAnalyzer() {}

    public static LocalDate nightOf(long timeMs, ZoneId zone) {
        return local(timeMs, zone).minusHours(NIGHT_SPLIT_HOUR).toLocalDate();
    }

    /** @param segments chronologisch sortiert. Ergebnis: neueste Nacht zuerst. */
    public static List<Night> buildNights(List<Segment> segments, ZoneId zone) {
        List<Session> sessions = new ArrayList<>();
        Session lastMusic = null;
        for (Segment s : segments) {
            if (!s.meditation && lastMusic != null && s.start - lastMusic.end <= SESSION_GAP_MS) {
                lastMusic.add(s);
                continue;
            }
            Session session = new Session(s);
            sessions.add(session);
            if (!s.meditation) lastMusic = session;
        }

        TreeMap<LocalDate, Night> nights = new TreeMap<>(Collections.reverseOrder());
        for (Session s : sessions) {
            nights.computeIfAbsent(nightOf(s.start, zone), Night::new).sessions.add(s);
        }
        for (Night night : nights.values()) assignPhases(night, zone);
        return new ArrayList<>(nights.values());
    }

    private static void assignPhases(Night night, ZoneId zone) {
        boolean asleepPhaseSeen = false;
        long asleepPhaseEnd = 0;
        for (Session s : night.sessions) {
            int hour = local(s.start, zone).getHour();
            boolean evening = hour >= EVENING_START_HOUR;
            boolean beforeMorning = hour < MORNING_START_HOUR;
            if (asleepPhaseSeen ? s.start - asleepPhaseEnd <= FALL_ASLEEP_GAP_MS
                    : evening || beforeMorning) {
                s.phase = Phase.FALL_ASLEEP;
                asleepPhaseSeen = true;
                asleepPhaseEnd = Math.max(asleepPhaseEnd, s.end);
            } else if (evening || beforeMorning) {
                s.phase = Phase.NIGHT;
            } else if (hour < NIGHT_SPLIT_HOUR) {
                s.phase = Phase.MORNING;
            } else {
                s.phase = Phase.DAY;
            }
        }
    }

    public static Stats computeStats(List<Night> nights, ZoneId zone) {
        Stats st = new Stats();
        long asleepSum = 0;
        long firstStartSum = 0;
        int firstStartCount = 0;
        Map<String, TrackTotal> tracks = new HashMap<>();

        for (Night night : nights) {
            st.nightsUsed++;
            st.starts += night.starts();
            st.meditations += night.meditations();
            st.playedMs += night.playedMs();

            int inNight = night.starts(Phase.NIGHT);
            int inMorning = night.starts(Phase.MORNING);
            st.nightStarts += inNight;
            st.morningStarts += inMorning;
            if (inNight > 0) st.nightsWithNightStart++;
            if (inMorning > 0) st.nightsWithMorningStart++;

            long asleep = night.fallAsleepMs();
            if (asleep > 0) {
                asleepSum += asleep;
                st.fallAsleepMinMs = st.fallAsleepNights == 0
                        ? asleep : Math.min(st.fallAsleepMinMs, asleep);
                st.fallAsleepMaxMs = Math.max(st.fallAsleepMaxMs, asleep);
                st.fallAsleepNights++;
            }
            int first = night.fallAsleepStartMinute(zone);
            if (first >= 0) {
                firstStartSum += first;
                firstStartCount++;
            }

            for (Session s : night.sessions) {
                if (s.meditation) continue;
                if (s.endReason() == EndReason.TIMER) st.timerEnds++;
                for (Segment seg : s.segments) {
                    if (seg.title == null) continue;
                    TrackTotal t = tracks.computeIfAbsent(
                            seg.title + "\u0000" + seg.artist, k -> new TrackTotal(seg.title));
                    t.playedMs += seg.end - seg.start;
                    if (!night.date.equals(t.lastNight)) {
                        t.lastNight = night.date;
                        t.nights++;
                    }
                }
            }
        }
        if (st.fallAsleepNights > 0) st.fallAsleepAvgMs = asleepSum / st.fallAsleepNights;
        if (firstStartCount > 0) st.avgFirstStartMinute = (int) (firstStartSum / firstStartCount);

        st.topTracks.addAll(tracks.values());
        st.topTracks.sort((a, b) -> Long.compare(b.playedMs, a.playedMs));
        if (st.topTracks.size() > 5) st.topTracks.subList(5, st.topTracks.size()).clear();
        return st;
    }

    private static LocalDateTime local(long timeMs, ZoneId zone) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(timeMs), zone);
    }
}
