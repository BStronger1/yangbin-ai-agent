package com.yangbin.yangbinaiagent.scheduler;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Pure Java 5-field Cron parser (minute hour day-of-month month day-of-week). */
public final class CronExpressionParser {
    private final boolean[] minutes;
    private final boolean[] hours;
    private final boolean[] dom;
    private final boolean[] months;
    private final boolean[] dow;
    private final String normalized;

    private CronExpressionParser(boolean[] minutes, boolean[] hours, boolean[] dom,
                                 boolean[] months, boolean[] dow, String normalized) {
        this.minutes = minutes;
        this.hours = hours;
        this.dom = dom;
        this.months = months;
        this.dow = dow;
        this.normalized = normalized;
    }

    public static CronExpressionParser parse(String expression) {
        if (expression == null || expression.isBlank()) throw new IllegalArgumentException("Cron 表达式不能为空");
        String[] parts = expression.trim().split("\\s+");
        if (parts.length != 5) throw new IllegalArgumentException("Cron 表达式必须包含 5 个字段: min hour dom month dow");
        boolean[] m = parseField(parts[0], 0, 59);
        boolean[] h = parseField(parts[1], 0, 23);
        boolean[] dm = parseField(parts[2], 1, 31);
        boolean[] mo = parseField(parts[3], 1, 12);
        boolean[] dw = parseField(parts[4], 0, 6);
        return new CronExpressionParser(m, h, dm, mo, dw, String.join(" ", parts));
    }

    public String normalized() { return normalized; }

    public List<Long> nextRunsEpochMs(long fromEpochMs, int count) {
        if (count < 1 || count > 20) throw new IllegalArgumentException("预览次数须为 1–20");
        ZonedDateTime cursor = Instant.ofEpochMilli(fromEpochMs).atZone(ZoneOffset.UTC)
                .truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
        List<Long> runs = new ArrayList<>(count);
        // Bounded scan: up to 366 days of minutes (~527k checks max, aborted once count reached).
        for (int iter = 0; iter < 527_040 && runs.size() < count; iter++) {
            int mon = cursor.getMonthValue();
            if (!months[mon]) {
                cursor = cursor.plusMonths(1).withDayOfMonth(1).withHour(0).withMinute(0);
                continue;
            }
            int day = cursor.getDayOfMonth();
            int dayWeek = cursor.getDayOfWeek().getValue() % 7;
            if (!dom[day] || !dow[dayWeek]) {
                cursor = cursor.plusDays(1).withHour(0).withMinute(0);
                continue;
            }
            if (!hours[cursor.getHour()]) {
                cursor = cursor.plusHours(1).withMinute(0);
                continue;
            }
            if (minutes[cursor.getMinute()]) {
                runs.add(cursor.toInstant().toEpochMilli());
            }
            cursor = cursor.plusMinutes(1);
        }
        if (runs.size() < count) throw new IllegalArgumentException("Cron 表达式在一年内无法触发足够的次数");
        return List.copyOf(runs);
    }

    private static boolean[] parseField(String spec, int min, int max) {
        boolean[] flags = new boolean[max + 1];
        for (String token : spec.split(",")) {
            if (token.isBlank()) throw new IllegalArgumentException("非法 Cron 字段: " + spec);
            String[] stepSplit = token.split("/", 2);
            int step = 1;
            if (stepSplit.length == 2) {
                step = Integer.parseInt(stepSplit[1]);
                if (step <= 0 || step > (max - min + 1)) throw new IllegalArgumentException("Cron 步长无效: " + token);
            }
            String range = stepSplit[0];
            int start, end;
            if ("*".equals(range)) {
                start = min;
                end = max;
            } else if (range.contains("-")) {
                String[] bounds = range.split("-", 2);
                start = Integer.parseInt(bounds[0]);
                end = Integer.parseInt(bounds[1]);
            } else {
                start = Integer.parseInt(range);
                end = stepSplit.length == 2 ? max : start;
            }
            if (start < min || end > max || start > end) throw new IllegalArgumentException("Cron 范围越界: " + token);
            for (int v = start; v <= end; v += step) flags[v] = true;
        }
        return flags;
    }
}
