package pers.clare.racejob.vo;

import lombok.*;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;

@Getter
@Setter
@Builder(toBuilder = true)
@NoArgsConstructor
public class RaceJob extends JobIdentity {
    private String group;
    private String name;
    private String key;
    @Builder.Default
    private Integer version = 1;
    @Builder.Default
    private String timezone = "";
    @Builder.Default
    private String description = "";
    @Builder.Default
    private String cron = "";
    @Builder.Default
    private String dependsKey = "";
    @Builder.Default
    private Boolean enabled = true;
    /** String keys with non-null String or boxed Java primitive values. */
    @Builder.Default
    private Map<String, Object> data = Collections.emptyMap();

    public RaceJob(String group, String name, String key, Integer version, String timezone,
                   String description, String cron, String dependsKey, Boolean enabled, Map<String, Object> data) {
        this.group = Objects.requireNonNull(group, "group");
        this.name = Objects.requireNonNull(name, "name");
        this.key = Objects.requireNonNull(key, "key");
        this.version = Objects.requireNonNull(version, "version");
        this.timezone = timezone;
        this.description = Objects.requireNonNull(description, "description");
        this.cron = Objects.requireNonNull(cron, "cron");
        this.dependsKey = Objects.requireNonNull(dependsKey, "dependsKey");
        this.enabled = Objects.requireNonNull(enabled, "enabled");
        this.data = Objects.requireNonNull(data, "data");
    }

    public void setGroup(String group) {
        this.group = Objects.requireNonNull(group, "group");
    }

    public void setName(String name) {
        this.name = Objects.requireNonNull(name, "name");
    }

    public void setKey(String key) {
        this.key = Objects.requireNonNull(key, "key");
    }

    public void setVersion(Integer version) {
        this.version = Objects.requireNonNull(version, "version");
    }

    public void setDescription(String description) {
        this.description = Objects.requireNonNull(description, "description");
    }

    public void setCron(String cron) {
        this.cron = Objects.requireNonNull(cron, "cron");
    }

    public void setDependsKey(String dependsKey) {
        this.dependsKey = Objects.requireNonNull(dependsKey, "dependsKey");
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = Objects.requireNonNull(enabled, "enabled");
    }

    public void setData(Map<String, Object> data) {
        this.data = Objects.requireNonNull(data, "data");
    }

    @Override
    public String toString() {
        return "RaceJob{" +
                "group=\"" + group + '\"' +
                ", name=\"" + name + '\"' +
                '}';
    }
}
