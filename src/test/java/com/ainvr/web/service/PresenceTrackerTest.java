package com.ainvr.web.service;

import com.ainvr.store.PresenceSettings;
import com.ainvr.web.service.PresenceTracker.Alert;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PresenceTrackerTest {

    private static final PresenceSettings BOTH = new PresenceSettings(true, true, 10, 15, 5, List.of());
    private static final PresenceSettings STATIONARY = new PresenceSettings(true, false, 10, 10, 5, List.of());
    private static final PresenceSettings LOITERING = new PresenceSettings(false, true, 10, 10, 5, List.of());
    private final PresenceTracker tracker = new PresenceTracker();

    private static Map<String, Object> person(double left) {
        return Map.of("type", "person", "score", 0.95, "box", List.of(0.2, left, 0.7, left + 0.2));
    }

    @Test
    void reportsOncePerStationaryPeriodAndOncePerContinuousPresence() {
        assertTrue(tracker.update(0, List.of(person(0.1)), BOTH).isEmpty());
        assertTrue(tracker.update(5000, List.of(person(0.11)), BOTH).isEmpty());
        assertEquals(List.of(new Alert("stationary", 10, person(0.09))),
                tracker.update(10000, List.of(person(0.09)), BOTH));
        assertEquals(List.of(new Alert("loitering", 15, person(0.2))),
                tracker.update(15000, List.of(person(0.2)), BOTH));
        assertTrue(tracker.update(20000, List.of(person(0.2)), BOTH).isEmpty());
        assertEquals(List.of(new Alert("stationary", 10, person(0.2))),
                tracker.update(25000, List.of(person(0.2)), BOTH));
        assertTrue(tracker.update(30000, List.of(person(0.2)), BOTH).isEmpty());
    }

    @Test
    void gradualMovementCountsOnlyForLoitering() {
        tracker.update(0, List.of(person(0.1)), BOTH);
        tracker.update(5000, List.of(person(0.12)), BOTH);
        assertTrue(tracker.update(10000, List.of(person(0.14)), BOTH).isEmpty());
        assertEquals(List.of(new Alert("loitering", 15, person(0.16))),
                tracker.update(15000, List.of(person(0.16)), BOTH));
    }

    @Test
    void associatesEachPersonOnlyOnceEvenWhenDetectionOrderChanges() {
        tracker.update(0, List.of(person(0.1), person(0.25)), LOITERING);
        tracker.update(5000, List.of(person(0.25), person(0.1)), LOITERING);
        assertEquals(List.of(new Alert("loitering", 10, person(0.24))),
                tracker.update(10000, List.of(person(0.24)), LOITERING));
        assertEquals(List.of(new Alert("loitering", 15, person(0.1))),
                tracker.update(15000, List.of(person(0.1), person(0.24)), LOITERING));
    }

    @Test
    void refusesDuplicateAndOlderTimestampsAndNeedsThreeObservedFrames() {
        var people = List.of(person(0.1));
        tracker.update(0, people, STATIONARY);
        tracker.update(5000, List.of(), STATIONARY);
        assertTrue(tracker.update(10000, people, STATIONARY).isEmpty());
        assertTrue(tracker.update(10000, people, STATIONARY).isEmpty());
        assertTrue(tracker.update(9000, people, STATIONARY).isEmpty());
        assertEquals(List.of(new Alert("stationary", 15, people.get(0))),
                tracker.update(15000, people, STATIONARY));
    }

    @Test
    void resetsAfterTwoMissesEvenWhenNextCaptureIsWithinGapLimit() {
        var people = List.of(person(0.1));
        tracker.update(0, people, STATIONARY);
        tracker.update(5000, people, STATIONARY);
        tracker.update(9000, List.of(), STATIONARY);
        tracker.update(13000, List.of(), STATIONARY);
        assertTrue(tracker.update(17000, people, STATIONARY).isEmpty());
        assertTrue(tracker.update(22000, people, STATIONARY).isEmpty());
        assertEquals(List.of(new Alert("stationary", 10, people.get(0))),
                tracker.update(27000, people, STATIONARY));
    }

    @Test
    void resetsAfterGapOrDistantReplacement() {
        var people = List.of(person(0.1));
        tracker.update(0, people, LOITERING);
        tracker.update(5000, people, LOITERING);
        assertTrue(tracker.update(17501, people, LOITERING).isEmpty());
        assertTrue(tracker.update(22501, people, LOITERING).isEmpty());
        assertTrue(tracker.update(27501, List.of(person(0.7)), LOITERING).isEmpty());
    }

    @Test
    void rejectsInvalidScoresMalformedBoxesAndOtherTypes() {
        List<Map<String, Object>> invalid = List.of(
                Map.of("type", "vehicle", "score", 0.8, "box", List.of(0, 0, 1, 1)),
                Map.of("type", "person", "score", Double.NaN, "box", List.of(0, 0, 1, 1)),
                Map.of("type", "person", "score", 0.8, "box", List.of(0, 0, 0, 1)),
                Map.of("type", "person", "score", 0.8, "box", List.of(0, -0.1, 1, 1)),
                Map.of("type", "person", "score", 0.8, "box", List.of(0, "bad", 1, 1)),
                Map.of("type", "person"));
        for (long now = 0; now <= 20000; now += 5000) {
            assertTrue(tracker.update(now, invalid, BOTH).isEmpty());
        }
    }
}
