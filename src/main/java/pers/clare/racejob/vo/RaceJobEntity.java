package pers.clare.racejob.vo;

import lombok.EqualsAndHashCode;
import lombok.Value;

/** Stored job definition with data encoded as JSON. */
@Value
@EqualsAndHashCode(callSuper = false)
public class RaceJobEntity extends JobIdentity {
    String group;
    String name;
    String key;
    Integer version;
    String timezone;
    String description;
    String cron;
    String dependsKey;
    Boolean enabled;
    String data;
}
