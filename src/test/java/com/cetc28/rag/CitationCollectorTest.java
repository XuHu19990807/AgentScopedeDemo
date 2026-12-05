package com.cetc28.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CitationCollectorTest {

    @Test
    void dedupesByChunkIdAndKeepsSeedNumbering() {
        CitationCollector collector = new CitationCollector(List.of(
                new Citation("K3", "chunk-a", "a.txt", "L1", 0.9, "seed")));

        String first = collector.add("chunk-a", "a.txt", "L1", 0.8, "again");
        String second = collector.add("chunk-b", "b.txt", "L2", 0.7, "new");

        assertEquals("K3", first);
        assertEquals("K4", second);
        assertEquals(2, collector.size());
        assertEquals("K3", collector.snapshot().get(0).id());
        assertEquals("K4", collector.snapshot().get(1).id());
    }

    @Test
    void startsFromK1WhenNoSeed() {
        CitationCollector collector = new CitationCollector(null);
        assertEquals("K1", collector.add("c1", "1.txt", "L1", 0.5, "snippet"));
        assertEquals(1, collector.size());
        assertTrue(collector.snapshot().get(0).snippet().length() <= 160);
    }
}
