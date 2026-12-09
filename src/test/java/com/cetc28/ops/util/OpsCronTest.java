package com.cetc28.ops.util;

import org.junit.jupiter.api.Test;

import java.time.ZonedDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpsCronTest {

    private static final ZoneId SH = ZoneId.of("Asia/Shanghai");

    private static long at(int month, int day, int hour, int minute) {
        return ZonedDateTime.of(2026, month, day, hour, minute, 0, 0, SH).toInstant().toEpochMilli();
    }

    private static long atYear(int year, int month, int day, int hour, int minute) {
        return ZonedDateTime.of(year, month, day, hour, minute, 0, 0, SH).toInstant().toEpochMilli();
    }

    @Test
    void everyFiveMinutesSnapsToNextSlot() {
        long from = at(12, 6, 10, 2);
        long next = OpsCron.next(from, "*/5 * * * *", "Asia/Shanghai");
        assertEquals(at(12, 6, 10, 5), next);
    }

    @Test
    void exactSlotMovesToFollowingSlot() {
        long from = at(12, 6, 10, 5);
        long next = OpsCron.next(from, "*/5 * * * *", "Asia/Shanghai");
        assertEquals(at(12, 6, 10, 10), next);
    }

    @Test
    void dailyJobMovesToNextDay() {
        long from = at(12, 6, 4, 0);
        long next = OpsCron.next(from, "30 3 * * *", "Asia/Shanghai");
        assertEquals(at(12, 7, 3, 30), next);
    }

    @Test
    void monthlyFirstDay() {
        long from = at(12, 6, 10, 0);
        long next = OpsCron.next(from, "0 9 1 * *", "Asia/Shanghai");
        assertEquals(atYear(2027, 1, 1, 9, 0), next);
    }

    @Test
    void invalidExpressions() {
        assertFalse(OpsCron.valid(""));
        assertFalse(OpsCron.valid("* * *"));
        assertFalse(OpsCron.valid("61 * * * *"));
        assertFalse(OpsCron.valid("a b c d e"));
        assertTrue(OpsCron.valid("*/5 * * * *"));
        assertTrue(OpsCron.valid("0 3 * * 1-5"));
    }

    @Test
    void invalidExpressionFallsBackToDefaultDelay() {
        long from = at(12, 6, 10, 0);
        long next = OpsCron.next(from, "not a cron", "Asia/Shanghai");
        assertTrue(next > from);
        assertTrue(next - from <= 61_000L);
    }
}
