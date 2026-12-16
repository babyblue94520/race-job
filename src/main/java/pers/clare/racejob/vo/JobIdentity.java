package pers.clare.racejob.vo;

import java.util.Objects;

abstract class JobIdentity {
    private transient RaceJobKey cachedKey;

    public abstract String getGroup();

    public abstract String getName();

    public synchronized RaceJobKey toKey() {
        String group = getGroup();
        String name = getName();
        if (cachedKey == null || !Objects.equals(group, cachedKey.getGroup())
                || !Objects.equals(name, cachedKey.getName())) {
            cachedKey = new RaceJobKey(group, name);
        }
        return cachedKey;
    }
}
