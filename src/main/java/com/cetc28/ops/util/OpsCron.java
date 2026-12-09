package com.cetc28.ops.util;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.BitSet;

/**
 * 极简 5 段 cron 解析器（分 时 日 月 周），支持 {@code *}、{@code *&#47;n}、{@code a-b}、
 * {@code a-b/n}、{@code a,b}、单值；周 0/7 均表示周日，日与周同时限定时按 Vixie 的"或"语义。
 *
 * <p>刻意不引第三方库：项目已有依赖里没有 cron 实现，而这里只需要"下一次触发时间"。
 */
public final class OpsCron {

    private static final int MAX_LOOKAHEAD_MINUTES = 366 * 24 * 60;

    private OpsCron() {
    }

    public static long next(long fromMillis, String expression, String timezone) {
        if (!valid(expression)) {
            // 调度器不允许因一条坏表达式整轮 tick 抛异常：保守地按 1 分钟退避
            return fromMillis + 60_000L;
        }
        String[] fields = split(expression);
        BitSet minute = bits(fields[0], 0, 59);
        BitSet hour = bits(fields[1], 0, 23);
        BitSet dom = bits(fields[2], 1, 31);
        BitSet month = bits(fields[3], 1, 12);
        BitSet dow = dowBits(fields[4]);
        boolean domRestricted = !fields[2].trim().equals("*");
        boolean dowRestricted = !fields[4].trim().equals("*");

        ZoneId zone = zoneOf(timezone);
        ZonedDateTime cursor = Instant.ofEpochMilli(fromMillis).atZone(zone)
                .withSecond(0).withNano(0).plusMinutes(1);
        for (int i = 0; i < MAX_LOOKAHEAD_MINUTES; i++) {
            if (!month.get(cursor.getMonthValue())) {
                cursor = cursor.withDayOfMonth(1).withHour(0).withMinute(0).plusMonths(1);
                continue;
            }
            boolean domOk = dom.get(cursor.getDayOfMonth());
            boolean dowOk = dow.get(cursor.getDayOfWeek().getValue() % 7);
            boolean dayOk = domRestricted && dowRestricted ? (domOk || dowOk)
                    : (!domRestricted || domOk) && (!dowRestricted || dowOk);
            if (!dayOk) {
                cursor = cursor.plusDays(1).withHour(0).withMinute(0);
                continue;
            }
            if (!hour.get(cursor.getHour())) {
                cursor = cursor.withMinute(0).plusHours(1);
                continue;
            }
            if (!minute.get(cursor.getMinute())) {
                cursor = cursor.plusMinutes(1);
                continue;
            }
            return cursor.toInstant().toEpochMilli();
        }
        return 0L;
    }

    /** 校验表达式是否可解析。 */
    public static boolean valid(String expression) {
        try {
            String[] fields = split(expression);
            bits(fields[0], 0, 59);
            bits(fields[1], 0, 23);
            bits(fields[2], 1, 31);
            bits(fields[3], 1, 12);
            dowBits(fields[4]);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static ZoneId zoneOf(String timezone) {
        try {
            return timezone == null || timezone.isBlank() ? ZoneId.systemDefault() : ZoneId.of(timezone);
        } catch (RuntimeException e) {
            return ZoneId.systemDefault();
        }
    }

    private static String[] split(String expression) {
        if (expression == null) {
            throw new IllegalArgumentException("cron 为空");
        }
        String[] fields = expression.trim().split("\\s+");
        if (fields.length != 5) {
            throw new IllegalArgumentException("cron 需要 5 段: " + expression);
        }
        return fields;
    }

    private static BitSet dowBits(String text) {
        BitSet set = new BitSet(7);
        for (int v : parse(text, 0, 7)) {
            set.set(v == 7 ? 0 : v);
        }
        return set;
    }

    private static BitSet bits(String text, int min, int max) {
        BitSet set = new BitSet(max + 1);
        for (int v : parse(text, min, max)) {
            set.set(v);
        }
        return set;
    }

    private static int[] parse(String text, int min, int max) {
        String field = text.trim();
        if (field.isEmpty()) {
            throw new IllegalArgumentException("cron 字段为空");
        }
        if (field.startsWith("*")) {
            int step = field.contains("/") ? Integer.parseInt(field.substring(field.indexOf('/') + 1)) : 1;
            int[] values = new int[(max - min) / step + 1];
            int n = 0;
            for (int v = min; v <= max; v += step) {
                values[n++] = v;
            }
            return java.util.Arrays.copyOf(values, n);
        }
        java.util.List<Integer> values = new java.util.ArrayList<>();
        for (String part : field.split(",")) {
            String p = part.trim();
            int step = 1;
            if (p.contains("/")) {
                String[] pieces = p.split("/");
                p = pieces[0];
                step = Integer.parseInt(pieces[1]);
                if (step <= 0) throw new IllegalArgumentException("cron 步长非法: " + part);
            }
            int start;
            int end;
            if (p.equals("*")) {
                start = min;
                end = max;
            } else if (p.contains("-")) {
                String[] ranges = p.split("-");
                start = Integer.parseInt(ranges[0]);
                end = Integer.parseInt(ranges[1]);
            } else {
                start = Integer.parseInt(p);
                end = start;
            }
            if (start < min || end > max || start > end) {
                throw new IllegalArgumentException("cron 取值越界: " + part);
            }
            for (int v = start; v <= end; v += step) {
                values.add(v);
            }
        }
        return values.stream().mapToInt(Integer::intValue).sorted().distinct().toArray();
    }
}
