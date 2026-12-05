package com.cetc28.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一次对话内的引用收集器。
 *
 * <p>顶层自动 RAG 先产生 K1..Kn；编排模式下的 worker 通过 {@code searchKnowledge}
 * 继续命中片段时，必须沿用同一套编号，否则正文里的 [K3] 与最终 sources 对不上。
 * 本类按 chunkId 去重，并保证并发调用下编号稳定。
 */
public final class CitationCollector {

    public static final String KEY = "citationCollector";

    private static final int MAX_SNIPPET = 160;

    private final CopyOnWriteArrayList<Citation> citations = new CopyOnWriteArrayList<>();
    private final Map<String, String> idsByKey = new ConcurrentHashMap<>();
    private final AtomicInteger sequence = new AtomicInteger();

    public CitationCollector(List<Citation> seed) {
        if (seed == null) return;
        for (Citation citation : seed) {
            if (citation == null) continue;
            citations.add(citation);
            idsByKey.putIfAbsent(dedupeKey(citation), citation.id());
            sequence.accumulateAndGet(parseId(citation.id()), Math::max);
        }
    }

    /**
     * 登记一条命中。若同一 chunk 已存在，返回已有编号，不重复追加。
     *
     * @return 正文中应使用的引用编号，例如 K3
     */
    public String add(String chunkId, String filename, String location, double score, String snippet) {
        Citation probe = new Citation("", chunkId, filename, location, score, snippet);
        String key = dedupeKey(probe);
        String existing = idsByKey.get(key);
        if (existing != null) return existing;

        synchronized (this) {
            existing = idsByKey.get(key);
            if (existing != null) return existing;
            String id = "K" + sequence.incrementAndGet();
            Citation citation = new Citation(id, chunkId, filename, location, score, truncate(snippet));
            citations.add(citation);
            idsByKey.put(key, id);
            return id;
        }
    }

    public List<Citation> snapshot() {
        return List.copyOf(new ArrayList<>(citations));
    }

    public int size() {
        return citations.size();
    }

    private static String dedupeKey(Citation citation) {
        if (citation.chunkId() != null && !citation.chunkId().isBlank()) {
            return "c:" + citation.chunkId();
        }
        return "f:" + nz(citation.filename()) + "|" + nz(citation.location());
    }

    private static int parseId(String id) {
        if (id == null || id.length() < 2 || id.charAt(0) != 'K') return 0;
        try {
            return Integer.parseInt(id.substring(1));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String truncate(String snippet) {
        if (snippet == null) return "";
        String clean = snippet.trim().replaceAll("\\s+", " ");
        return clean.length() <= MAX_SNIPPET ? clean : clean.substring(0, MAX_SNIPPET) + "…";
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }
}
