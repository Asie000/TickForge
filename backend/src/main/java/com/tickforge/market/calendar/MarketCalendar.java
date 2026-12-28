package com.tickforge.market.calendar;

import com.tickforge.domain.Market;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 交易日历与开闭市状态机（按交易所本地时区判断）。
 * 支持周末、内置主要法定节假日休市日以及外部配置补充的休市日期（tickforge.calendar.holidays，格式 YYYY-MM-DD 逗号分隔）。
 */
@Component
public class MarketCalendar {

    public record MarketSession(Market market, String status, boolean open, String zone, long evaluatedAtMs) {
    }

    private static final ZoneId CN_ZONE = ZoneId.of("Asia/Shanghai");
    private static final ZoneId HK_ZONE = ZoneId.of("Asia/Hong_Kong");
    private static final ZoneId US_ZONE = ZoneId.of("America/New_York");

    // 中国 2026-2027 常见法定节假日休市日（精确调休安排可通过 tickforge.calendar.holidays 覆盖扩展）
    private static final Set<String> CN_HOLIDAYS = Set.of(
            "2026-01-01", "2026-01-02",
            "2026-02-16", "2026-02-17", "2026-02-18", "2026-02-19", "2026-02-20", "2026-02-23",
            "2026-04-06",
            "2026-05-01", "2026-05-04", "2026-05-05",
            "2026-06-19",
            "2026-09-25",
            "2026-10-01", "2026-10-02", "2026-10-05", "2026-10-06", "2026-10-07",
            "2027-01-01",
            "2027-02-05", "2027-02-08", "2027-02-09", "2027-02-10", "2027-02-11",
            "2027-05-03", "2027-05-04", "2027-05-05",
            "2027-10-01", "2027-10-04", "2027-10-05", "2027-10-06", "2027-10-07"
    );

    // 港股主要休市节日（佛诞/复活节等具体日期以外部配置补充）
    private static final Set<String> HK_HOLIDAYS = Set.of(
            "2026-01-01", "2026-04-03", "2026-04-06", "2026-04-07", "2026-05-01",
            "2026-12-25", "2026-12-26",
            "2027-01-01", "2027-03-26", "2027-03-29", "2027-12-25"
    );

    // 美股纽交所/纳斯达克常见全天休市日（不含感恩节次日提前收盘等细节）
    private static final Set<String> US_HOLIDAYS = Set.of(
            "2026-01-01", "2026-01-19", "2026-02-16", "2026-04-03", "2026-05-25",
            "2026-06-19", "2026-07-03", "2026-09-07", "2026-11-26", "2026-12-25",
            "2027-01-01", "2027-01-18", "2027-02-15", "2027-05-31", "2027-06-18",
            "2027-07-05", "2027-09-06", "2027-11-25", "2027-12-24"
    );

    private final Set<String> extraHolidays;

    public MarketCalendar() {
        this("");
    }

    public MarketCalendar(@Value("${tickforge.calendar.holidays:}") String extraHolidaysConfig) {
        this.extraHolidays = new HashSet<>(Arrays.stream(extraHolidaysConfig.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList());
    }

    public boolean isHoliday(Market market, LocalDate date) {
        String d = date.toString();
        if (extraHolidays.contains(d)) return true;
        return switch (market) {
            case CN_A, CN_ETF -> CN_HOLIDAYS.contains(d);
            case HK -> HK_HOLIDAYS.contains(d);
            case US -> US_HOLIDAYS.contains(d);
        };
    }

    public boolean isTradingDay(Market market, LocalDate date) {
        DayOfWeek dow = date.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) return false;
        return !isHoliday(market, date);
    }

    public MarketSession evaluate(Market market, Instant now) {
        ZoneId zone = zoneOf(market);
        ZonedDateTime zt = now.atZone(zone);
        LocalDate date = zt.toLocalDate();
        DayOfWeek dow = zt.getDayOfWeek();
        String status;
        boolean open = false;
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) {
            status = "WEEKEND_CLOSED";
        } else if (isHoliday(market, date)) {
            status = "HOLIDAY_CLOSED";
        } else {
            LocalTime t = zt.toLocalTime();
            switch (market) {
                case CN_A, CN_ETF -> {
                    if (between(t, 9, 15, 9, 30)) {
                        status = "PRE_OPEN";
                    } else if (between(t, 9, 30, 11, 30) || between(t, 13, 0, 15, 0)) {
                        status = "OPEN";
                        open = true;
                    } else if (between(t, 11, 30, 13, 0)) {
                        status = "LUNCH_BREAK";
                    } else {
                        status = "CLOSED";
                    }
                }
                case HK -> {
                    if (between(t, 9, 0, 9, 30)) {
                        status = "PRE_OPEN";
                    } else if (between(t, 9, 30, 12, 0) || between(t, 13, 0, 16, 0)) {
                        status = "OPEN";
                        open = true;
                    } else if (between(t, 12, 0, 13, 0)) {
                        status = "LUNCH_BREAK";
                    } else {
                        status = "CLOSED";
                    }
                }
                case US -> {
                    if (between(t, 9, 30, 16, 0)) {
                        status = "OPEN";
                        open = true;
                    } else {
                        status = "CLOSED";
                    }
                }
                default -> status = "CLOSED";
            }
        }
        return new MarketSession(market, status, open, zone.getId(), now.toEpochMilli());
    }

    public MarketSession evaluateNow(Market market) {
        return evaluate(market, Instant.now());
    }

    private ZoneId zoneOf(Market market) {
        return switch (market) {
            case CN_A, CN_ETF -> CN_ZONE;
            case HK -> HK_ZONE;
            case US -> US_ZONE;
        };
    }

    private boolean between(LocalTime t, int h1, int m1, int h2, int m2) {
        return !t.isBefore(LocalTime.of(h1, m1)) && t.isBefore(LocalTime.of(h2, m2));
    }
}
