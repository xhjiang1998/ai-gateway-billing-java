package io.github.xhjiang.billing.domain.pricing;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/** 上海工作日峰时，结束时刻不包含在区间内。 */
final class PeakSchedule {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private PeakSchedule() {}

    static boolean isPeak(Instant at) {
        ZonedDateTime t = at.atZone(SHANGHAI);
        int hour = t.getHour();
        return t.getDayOfWeek().getValue() <= 5
                && ((hour >= 9 && hour < 12) || (hour >= 14 && hour < 18));
    }
}
