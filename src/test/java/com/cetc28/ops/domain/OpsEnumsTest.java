package com.cetc28.ops.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpsEnumsTest {

    @Test
    void actionLevelParsesCaseInsensitively() {
        assertEquals(OpsEnums.ActionLevel.R3, OpsEnums.ActionLevel.parse("r3"));
        assertEquals(OpsEnums.ActionLevel.R0, OpsEnums.ActionLevel.parse(" R0 "));
    }

    @Test
    void unknownActionLevelDefaultsToR1() {
        assertEquals(OpsEnums.ActionLevel.R1, OpsEnums.ActionLevel.parse("bogus"));
        assertEquals(OpsEnums.ActionLevel.R1, OpsEnums.ActionLevel.parse(null));
        assertEquals(OpsEnums.ActionLevel.R1, OpsEnums.ActionLevel.parse(""));
    }

    @Test
    void rankOrdering() {
        assertTrue(OpsEnums.ActionLevel.R2.atLeast(OpsEnums.ActionLevel.R1));
        assertTrue(OpsEnums.ActionLevel.R2.atLeast(OpsEnums.ActionLevel.R2));
        assertFalse(OpsEnums.ActionLevel.R1.atLeast(OpsEnums.ActionLevel.R2));
        assertTrue(OpsEnums.ActionLevel.R4.rank() > OpsEnums.ActionLevel.R0.rank());
    }

    @Test
    void genericParseFallsBack() {
        assertEquals(OpsEnums.TaskStatus.ACTIVE,
                OpsEnums.parse(OpsEnums.TaskStatus.class, "ACTIVE", OpsEnums.TaskStatus.DRAFT));
        assertEquals(OpsEnums.TaskStatus.DRAFT,
                OpsEnums.parse(OpsEnums.TaskStatus.class, "nope", OpsEnums.TaskStatus.DRAFT));
        assertEquals(OpsEnums.TaskStatus.DRAFT,
                OpsEnums.parse(OpsEnums.TaskStatus.class, null, OpsEnums.TaskStatus.DRAFT));
    }

    @Test
    void severityOrderingExists() {
        assertEquals(4, OpsEnums.Severity.values().length);
        assertEquals(OpsEnums.Severity.P1, OpsEnums.Severity.valueOf("P1"));
    }
}
