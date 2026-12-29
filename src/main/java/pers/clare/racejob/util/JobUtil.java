package pers.clare.racejob.util;

import org.springframework.scheduling.support.CronExpression;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;

public class JobUtil {
    private JobUtil() {
    }

    public static long getNextTime(String cron, String timezone) {
        ZonedDateTime dateTime = getDateTime(timezone);
        return getNextTime(cron, dateTime);
    }

    /** Returns the first occurrence later than the supplied epoch milliseconds. */
    public static long getNextTime(String cron, String timezone, long after) {
        return getNextTime(cron, Instant.ofEpochMilli(after).atZone(getZone(timezone)));
    }

    public static long getNextDelay(String cron, String timezone) {
        return getNextTime(cron, timezone) - System.currentTimeMillis();
    }

    public static long getNextTime(String cron, ZonedDateTime timezone) {
        return Objects.requireNonNull(CronExpression.parse(cron).next(timezone),
                () -> "No upcoming occurrence for cron: " + cron).toInstant().toEpochMilli();
    }

    public static ZonedDateTime getDateTime(String timezone) {
        return ZonedDateTime.now(getZone(timezone));
    }

    private static ZoneId getZone(String timezone) {
        return timezone == null || timezone.isEmpty() ? ZoneId.systemDefault() : ZoneId.of(timezone);
    }
}
