package com.ainvr.web.service;

import com.ainvr.store.MotionZone;
import com.ainvr.store.PresenceSettings;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

final class PresenceTracker {

    record Alert(String type, long durationSec, Map<String, Object> detection) {}

    private static final int MIN_FRAMES = 3;
    private final List<Track> tracks = new ArrayList<>();
    private final List<MotionZone> exclusions;
    private long lastCaptureMs = -1;

    PresenceTracker() {
        this(List.of());
    }

    PresenceTracker(List<MotionZone> exclusions) {
        this.exclusions = List.copyOf(exclusions);
    }

    synchronized List<Alert> update(long capturedAtMs, List<Map<String, Object>> detections,
                                    PresenceSettings settings) {
        if (capturedAtMs <= lastCaptureMs) {
            return List.of();
        }
        lastCaptureMs = capturedAtMs;
        if (!settings.enabled()) {
            tracks.clear();
            return List.of();
        }
        long maxGapMs = settings.sampleSec() * 2500L;
        tracks.removeIf(track -> capturedAtMs - track.lastSeenMs > maxGapMs);

        List<Person> people = new ArrayList<>();
        for (Map<String, Object> detection : detections) {
            Person person = Person.parse(detection);
            if (person != null && exclusions.stream().noneMatch(person::inside)) {
                people.add(person);
            }
        }
        List<Match> matches = new ArrayList<>();
        for (Track track : tracks) {
            for (int index = 0; index < people.size(); index++) {
                double similarity = track.last.similarity(people.get(index));
                if (similarity > 0) {
                    matches.add(new Match(track, index, similarity));
                }
            }
        }
        matches.sort(Comparator.comparingDouble(Match::similarity).reversed());
        List<Alert> alerts = new ArrayList<>();
        boolean[] taken = new boolean[people.size()];
        for (Match match : matches) {
            if (taken[match.index] || match.track.lastSeenMs == capturedAtMs) {
                continue;
            }
            taken[match.index] = true;
            match.track.observe(capturedAtMs, people.get(match.index), settings, alerts);
        }
        tracks.removeIf(track -> track.lastSeenMs != capturedAtMs && ++track.misses > 1);
        for (int index = 0; index < people.size(); index++) {
            if (!taken[index]) {
                tracks.add(new Track(capturedAtMs, people.get(index)));
            }
        }
        return alerts;
    }

    private record Match(Track track, int index, double similarity) {}

    private record Person(double top, double left, double bottom, double right, Map<String, Object> detection) {
        static Person parse(Map<String, Object> detection) {
            if (detection == null || !"person".equals(detection.get("type"))
                    || !(detection.get("score") instanceof Number score)
                    || !(score.doubleValue() > 0 && score.doubleValue() <= 1)
                    || !(detection.get("box") instanceof List<?> box) || box.size() != 4) {
                return null;
            }
            for (Object value : box) {
                if (!(value instanceof Number coordinate)
                        || !(coordinate.doubleValue() >= 0 && coordinate.doubleValue() <= 1)) {
                    return null;
                }
            }
            double top = ((Number) box.get(0)).doubleValue();
            double left = ((Number) box.get(1)).doubleValue();
            double bottom = ((Number) box.get(2)).doubleValue();
            double right = ((Number) box.get(3)).doubleValue();
            return top < bottom && left < right ? new Person(top, left, bottom, right, detection) : null;
        }

        boolean inside(MotionZone zone) {
            return zone.contains((left + right) / 2, (top + bottom) / 2);
        }

        double distance(Person other) {
            return Math.hypot(left + right - other.left - other.right,
                    top + bottom - other.top - other.bottom) / 2;
        }

        double area() {
            return (right - left) * (bottom - top);
        }

        double overlap(Person other) {
            double width = Math.max(0, Math.min(right, other.right) - Math.max(left, other.left));
            double height = Math.max(0, Math.min(bottom, other.bottom) - Math.max(top, other.top));
            double intersection = width * height;
            return intersection / (area() + other.area() - intersection);
        }

        double similarity(Person other) {
            double sizeRatio = Math.min(area(), other.area()) / Math.max(area(), other.area());
            double maxDistance = Math.min(0.22, Math.max(0.08, (bottom - top) * 0.65));
            double shift = distance(other);
            if (sizeRatio < 0.4 || shift > maxDistance) {
                return 0;
            }
            return overlap(other) + sizeRatio * 0.25 + (1 - shift / maxDistance);
        }

        boolean stationaryNear(Person other) {
            double tolerance = Math.min(0.04, Math.max(0.015, (right - left) * 0.15));
            return distance(other) <= tolerance && overlap(other) >= 0.55;
        }
    }

    private static final class Track {
        private final long firstSeenMs;
        private long lastSeenMs;
        private long stationarySinceMs;
        private Person last;
        private Person anchor;
        private int frames = 1;
        private int stationaryFrames = 1;
        private int misses;
        private boolean stationaryReported;
        private boolean loiteringReported;

        Track(long now, Person person) {
            firstSeenMs = lastSeenMs = stationarySinceMs = now;
            last = anchor = person;
        }

        void observe(long now, Person person, PresenceSettings settings, List<Alert> alerts) {
            last = person;
            lastSeenMs = now;
            misses = 0;
            frames++;
            if (!anchor.stationaryNear(person)) {
                anchor = person;
                stationarySinceMs = now;
                stationaryFrames = 0;
                stationaryReported = false;
            }
            stationaryFrames++;
            long stationarySec = (now - stationarySinceMs) / 1000;
            long presentSec = (now - firstSeenMs) / 1000;
            if (settings.stationaryEnabled() && !stationaryReported && stationaryFrames >= MIN_FRAMES
                    && stationarySec >= settings.stationarySec()) {
                alerts.add(new Alert("stationary", stationarySec, person.detection));
                stationaryReported = true;
            }
            if (settings.loiteringEnabled() && !loiteringReported && frames >= MIN_FRAMES
                    && presentSec >= settings.loiteringSec()) {
                alerts.add(new Alert("loitering", presentSec, person.detection));
                loiteringReported = true;
            }
        }
    }
}
