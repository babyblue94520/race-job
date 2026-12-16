package pers.clare.racejob.vo;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.Map;

/** Read-only job definition and trigger time for a handler invocation. */
@AllArgsConstructor
@Getter
public final class RaceJobSnapshot extends JobIdentity {
    private final String group;
    private final String name;
    private final String key;
    private final Integer version;
    private final String timezone;
    private final String description;
    private final String cron;
    private final String dependsKey;
    private final Boolean enabled;
    /** Read-only job parameters. JSON decoding can change numeric wrapper types and converts char to String. */
    private final Map<String, Object> data;
    /** Scheduled time in epoch milliseconds, including values supplied by a manual trigger. */
    private final long scheduledTime;
}
