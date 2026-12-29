package pers.clare.racejob.impl;

import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import pers.clare.racejob.RaceJobStore;
import pers.clare.racejob.RaceJobProperties;
import pers.clare.racejob.constant.RaceJobState;
import pers.clare.racejob.exception.RaceJobException;
import pers.clare.racejob.util.DataSourceSchemaUtil;
import pers.clare.racejob.vo.RaceJobEntity;
import pers.clare.racejob.vo.RaceJobKey;
import pers.clare.racejob.vo.RaceJobStatus;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Log4j2
public class JdbcRaceJobStoreImpl implements RaceJobStore, InitializingBean {

    private static final String FIND_ALL = "SELECT `group`,`name`,`key`,`version`,`timezone`,description,cron,depends_key,enabled,`data` FROM race_job WHERE `instance` = ?";

    private static final String FIND_ALL_BY_GROUP = FIND_ALL + " AND `group` = ?";

    private static final String FIND = FIND_ALL_BY_GROUP + " AND `name` = ?";

    private static final String FIND_STATUS = "SELECT state, next_time, last_active_time, enabled FROM race_job WHERE `instance` = ? AND `group` = ? AND `name` = ?";

    private static final String INSERT = "INSERT INTO race_job(`instance`,`group`,`name`,`key`,`version`,`timezone`,description,cron,depends_key,next_time,enabled,`data`) values(?,?,?,?,?,?,?,?,?,?,?,?)";

    private static final String UPDATE = "UPDATE race_job SET `key`=?,`version`=?,`timezone`=?,description=?,cron=?,next_time=?,depends_key=?,`data`=? WHERE `instance` = ? AND `group` = ? AND `name` = ? AND `version` < ?";

    private static final String UPDATE_ACTIVE = "UPDATE race_job SET last_active_time=? WHERE `instance` = ? AND `group` = ? AND `name` = ?";

    private static final String UPDATE_OWNED_ACTIVE = UPDATE_ACTIVE + " AND state = ? AND start_time = ? AND last_active_time <= ?";

    private static final String UPDATE_RELEASE = "UPDATE race_job SET state=? WHERE `instance` = ? AND `group` = ? AND `name` = ? AND state = ? AND next_time<?";

    private static final String UPDATE_EXECUTING = "UPDATE race_job SET state=?,prev_time=start_time,next_time=?,start_time=?,end_time=0, last_active_time=? WHERE `instance` = ? AND `group` = ? AND `name` = ? AND enabled = true AND state = ? AND next_time<? AND start_time<?";

    private static final String UPDATE_EXECUTING_BY_START_TIME = "UPDATE race_job SET state=?,prev_time=start_time,start_time=?,end_time=0,last_active_time=? WHERE `instance` = ? AND `group` = ? AND `name` = ? AND start_time < ?";

    private static final String UPDATE_REQUESTED = UPDATE_EXECUTING_BY_START_TIME
            + " AND (state = ? OR (state = ? AND last_active_time <= ?))";

    private static final String UPDATE_STATE = "UPDATE race_job SET state=?, end_time=? WHERE `instance` = ? AND `group` = ? AND `name` = ?";

    private static final String UPDATE_OWNED_STATE = UPDATE_STATE + " AND state = ? AND start_time = ?";

    private static final String UPDATE_ENABLED = "UPDATE race_job SET enabled = ? WHERE `instance` = ? AND `group` = ? AND `name` = ?";

    private static final String DELETE = "DELETE FROM race_job WHERE `instance` = ? AND `group` = ? AND `name` = ?";

    private final DataSource dataSource;
    private final int lockQueryTimeoutSeconds;

    public JdbcRaceJobStoreImpl(DataSource dataSource) {
        this(dataSource, RaceJobProperties.DEFAULT_LOCK_QUERY_TIMEOUT_SECONDS);
    }

    public JdbcRaceJobStoreImpl(DataSource dataSource, int lockQueryTimeoutSeconds) {
        if (lockQueryTimeoutSeconds < 0) {
            throw new IllegalArgumentException("lockQueryTimeoutSeconds must be zero or positive");
        }
        this.dataSource = dataSource;
        this.lockQueryTimeoutSeconds = lockQueryTimeoutSeconds;
    }

    @Override
    public void afterPropertiesSet() {
        try {
            DataSourceSchemaUtil.init(dataSource);
        } catch (SQLException e) {
            log.error(e);
        }
    }

    @Override
    public List<RaceJobEntity> findAll(String instance) {
        if (instance == null) return Collections.emptyList();
        return query(FIND_ALL, this::to, instance);
    }

    @Override
    public List<RaceJobEntity> findAll(String instance, String group) {
        if (instance == null || group == null) return Collections.emptyList();
        return query(FIND_ALL_BY_GROUP, this::to, instance, group);
    }

    @Override
    public RaceJobEntity find(String instance, RaceJobKey jobKey) {
        return first(query(FIND, this::to, instance, jobKey.getGroup(), jobKey.getName()));
    }

    @Override
    public void insert(String instance, RaceJobEntity entity, long nextTime) {
        executeUpdate(INSERT, instance, entity.getGroup(), entity.getName(), entity.getKey(), entity.getVersion(),
                entity.getTimezone(), entity.getDescription(), entity.getCron(), entity.getDependsKey(), nextTime,
                entity.getEnabled(), entity.getData());
    }

    @Override
    public void update(String instance, RaceJobEntity entity, long nextTime) {
        executeUpdate(UPDATE, entity.getKey(), entity.getVersion(), entity.getTimezone(), entity.getDescription(),
                entity.getCron(), nextTime, entity.getDependsKey(), entity.getData(), instance, entity.getGroup(),
                entity.getName(), entity.getVersion());
    }

    @Override
    public void updateActive(String instance, RaceJobEntity entity, long activeTime) {
        executeUpdate(UPDATE_ACTIVE, activeTime, instance, entity.getGroup(), entity.getName());
    }

    @Override
    public void updateActive(String instance, RaceJobEntity job, long claimTime, long activeTime) {
        executeUpdate(UPDATE_OWNED_ACTIVE, activeTime, instance, job.getGroup(), job.getName(),
                RaceJobState.EXECUTING, claimTime, activeTime);
    }


    @Override
    public void delete(String instance, RaceJobKey jobKey) {
        executeUpdate(DELETE, instance, jobKey.getGroup(), jobKey.getName());
    }

    @Override
    public void enable(String instance, RaceJobKey jobKey) {
        executeUpdate(UPDATE_ENABLED, true, instance, jobKey.getGroup(), jobKey.getName());
    }

    @Override
    public void disable(String instance, RaceJobKey jobKey) {
        executeUpdate(UPDATE_ENABLED, false, instance, jobKey.getGroup(), jobKey.getName());
    }

    @Override
    public int release(String instance, RaceJobKey jobKey, long nextTime) {
        return executeLockUpdate(UPDATE_RELEASE, RaceJobState.WAITING, instance, jobKey.getGroup(), jobKey.getName(),
                RaceJobState.EXECUTING, nextTime);
    }

    @Override
    public int compete(String instance, RaceJobKey jobKey, long nextTime, long startTime) {
        return executeLockUpdate(UPDATE_EXECUTING, RaceJobState.EXECUTING, nextTime, startTime, startTime, instance,
                jobKey.getGroup(), jobKey.getName(), RaceJobState.WAITING, nextTime, startTime);
    }

    @Override
    public int reclaim(String instance, RaceJobKey jobKey, long nextTime, long startTime, long activeBefore) {
        return executeLockUpdate(UPDATE_EXECUTING + " AND last_active_time <= ?", RaceJobState.EXECUTING, nextTime,
                startTime, startTime, instance, jobKey.getGroup(), jobKey.getName(), RaceJobState.EXECUTING,
                nextTime, startTime, activeBefore);
    }

    @Override
    public int compete(String instance, RaceJobKey jobKey, long startTime) {
        return executeLockUpdate(UPDATE_EXECUTING_BY_START_TIME + " AND state = ?", RaceJobState.EXECUTING,
                startTime, startTime, instance, jobKey.getGroup(), jobKey.getName(), startTime, RaceJobState.WAITING);
    }

    @Override
    public int competeRequested(String instance, RaceJobKey jobKey, long requestTime, long activeTime, long activeBefore) {
        return executeLockUpdate(UPDATE_REQUESTED, RaceJobState.EXECUTING, requestTime, activeTime, instance,
                jobKey.getGroup(), jobKey.getName(), requestTime, RaceJobState.WAITING, RaceJobState.EXECUTING,
                activeBefore);
    }

    @Override
    public int finish(String instance, RaceJobKey jobKey, long endTime) {
        return executeUpdate(UPDATE_STATE, RaceJobState.WAITING, endTime, instance, jobKey.getGroup(),
                jobKey.getName());
    }

    @Override
    public int finish(String instance, RaceJobKey jobKey, long claimTime, long endTime) {
        return executeUpdate(UPDATE_OWNED_STATE, RaceJobState.WAITING, endTime, instance, jobKey.getGroup(),
                jobKey.getName(), RaceJobState.EXECUTING, claimTime);
    }

    public RaceJobStatus getStatus(String instance, RaceJobKey jobKey) {
        return first(query(FIND_STATUS, (rs, row) ->
                        new RaceJobStatus(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getBoolean(4)),
                instance, jobKey.getGroup(), jobKey.getName()));
    }

    private <T> List<T> query(String sql, RowMapper<T> mapper, Object... parameters) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            setValue(ps, parameters);
            List<T> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(mapper.mapRow(rs, result.size()));
                }
            }
            return result;
        } catch (Exception e) {
            throw new RaceJobException(e);
        }
    }

    private static <T> T first(List<T> rows) {
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int executeUpdate(String sql, Object... parameters) {
        return doUpdate(0, sql, parameters);
    }

    private int executeLockUpdate(String sql, Object... parameters) {
        return doUpdate(lockQueryTimeoutSeconds, sql, parameters);
    }

    private int doUpdate(int timeoutSeconds, String sql, Object... parameters) {
        log.debug(sql);
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            if (timeoutSeconds > 0) {
                ps.setQueryTimeout(timeoutSeconds);
            }
            setValue(ps, parameters);
            int updated = ps.executeUpdate();
            // Pools can disable auto-commit, in which case closing the connection would roll the update back.
            if (!connection.getAutoCommit() && !joinsCallerTransaction()) {
                connection.commit();
            }
            return updated;
        } catch (Exception e) {
            throw new RaceJobException(e);
        }
    }

    private boolean joinsCallerTransaction() {
        return dataSource instanceof TransactionAwareDataSourceProxy
                && TransactionSynchronizationManager.isActualTransactionActive();
    }

    private void setValue(PreparedStatement ps, Object... parameters) throws SQLException {
        int index = 1;
        for (Object parameter : parameters) {
            ps.setObject(index++, parameter);
        }
    }

    private RaceJobEntity to(ResultSet rs, int row) throws SQLException {
        return new RaceJobEntity(rs.getString("group"), rs.getString("name"), rs.getString("key"),
                rs.getInt("version"), rs.getString("timezone"), rs.getString("description"), rs.getString("cron"),
                rs.getString("depends_key"), rs.getBoolean("enabled"), rs.getString("data"));
    }
}
