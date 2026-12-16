package pers.clare.racejob.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.management.OperatingSystemMXBean;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.CommandLineRunner;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.util.StringUtils;
import pers.clare.racejob.RaceJobEventBus;
import pers.clare.racejob.RaceJobProperties;
import pers.clare.racejob.RaceJobScheduler;
import pers.clare.racejob.RaceJobStore;
import pers.clare.racejob.constant.RaceEventType;
import pers.clare.racejob.constant.RaceJobState;
import pers.clare.racejob.exception.RaceJobException;
import pers.clare.racejob.function.RaceJobHandler;
import pers.clare.racejob.metrics.JobExecutionResult;
import pers.clare.racejob.metrics.JobExecutionResult.CompletionOutcome;
import pers.clare.racejob.metrics.RaceJobMetricsProvider;
import pers.clare.racejob.util.JobUtil;
import pers.clare.racejob.vo.RaceJob;
import pers.clare.racejob.vo.RaceJobEntity;
import pers.clare.racejob.vo.RaceJobKey;
import pers.clare.racejob.vo.RaceJobSnapshot;
import pers.clare.racejob.vo.RaceJobStatus;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@Log4j2
@SuppressWarnings("unused")
public class RaceJobSchedulerImpl implements RaceJobScheduler, InitializingBean, DisposableBean, CommandLineRunner {
    private static final ObjectMapper om = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> DATA_TYPE = new TypeReference<>() {};

    protected static final String EVENT_SPLIT = "\n";

    private final ConcurrentMap<RaceJobKey, RaceJobContext> jobContextMap = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, RaceJobHandler> jobHandlerMap = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, ConcurrentMap<RaceJobKey, RaceJobKey>> dependsJobsMap = new ConcurrentHashMap<>();

    private final AtomicInteger executionAttemptsInFlight = new AtomicInteger();

    private final RaceJobMetricsCollector metrics = new RaceJobMetricsCollector(jobContextMap,
            () -> !isScheduleUnavailable());

    private final RaceJobProperties properties;

    private final RaceJobStore jobStore;

    private final RaceJobEventBus eventBus;

    private volatile ScheduledExecutorService executor;
    private ScheduledExecutorService heartbeatExecutor;

    private volatile boolean destroyed = false;

    public RaceJobSchedulerImpl(RaceJobProperties properties, RaceJobStore jobStore) {
        this(properties, jobStore, null);
    }

    public RaceJobSchedulerImpl(RaceJobProperties properties, RaceJobStore jobStore, RaceJobEventBus eventBus) {
        this.properties = properties;
        this.jobStore = jobStore;
        this.eventBus = eventBus;
    }

    @Override
    public void afterPropertiesSet() {
        if (eventBus != null) {
            eventBus.listen(this::handleEvent);
        }
    }

    @Override
    public void destroy() {
        destroyed = true;
        if (heartbeatExecutor != null) heartbeatExecutor.shutdownNow();
        if (executor == null) return;
        log.info("Shutdown...");
        executor.shutdownNow();
        log.info("Shutdown completed");
    }

    @Override
    public void run(String... args) {
        if (Boolean.FALSE.equals(properties.getExecutionEnabled())) return;
        executor = Executors.newScheduledThreadPool(properties.getThreadCount(), new CustomizableThreadFactory("race-job-"));
        executor.scheduleAtFixedRate(this::reload, 0, properties.getReloadInterval().toMillis(), TimeUnit.MILLISECONDS);
        heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(new CustomizableThreadFactory("race-job-heartbeat-"));
        long interval = properties.getUpdateActiveInterval().toMillis();
        heartbeatExecutor.scheduleAtFixedRate(this::updateActiveTime, interval, interval, TimeUnit.MILLISECONDS);
    }

    private boolean isScheduleUnavailable() {
        if (destroyed) return true;
        if (executor == null || executor.isShutdown() || executor.isTerminated()) return true;
        return false;
    }

    /**
     * register job executor
     */
    public RaceJobHandler registerHandler(String key, RaceJobHandler handler) {
        jobHandlerMap.put(key, handler);
        return handler;
    }

    public void unregisterHandler(String key) {
        jobHandlerMap.remove(key);
    }

    @Override
    public String getInstance() {
        return properties.getInstance();
    }

    @Override
    public RaceJobMetricsProvider getMetricsProvider() {
        return metrics;
    }

    @Override
    public List<RaceJob> findAll() {
        return toJobs(jobStore.findAll(getInstance()));
    }

    @Override
    public List<RaceJob> findAll(String group) {
        return toJobs(jobStore.findAll(getInstance(), group));
    }

    @Override
    public RaceJob find(RaceJobKey jobKey) {
        RaceJobEntity entity = jobStore.find(getInstance(), jobKey);
        return entity == null ? null : toJob(entity);
    }

    static RaceJobEntity toEntity(RaceJob job) {
        try {
            return new RaceJobEntity(job.getGroup(), job.getName(), job.getKey(), job.getVersion(),
                    job.getTimezone(), job.getDescription(), job.getCron(), job.getDependsKey(), job.getEnabled(),
                    om.writeValueAsString(job.getData()));
        } catch (JsonProcessingException e) {
            throw new RaceJobException(e);
        }
    }

    private static Map<String, Object> readData(RaceJobEntity entity) {
        try {
            return om.readValue(entity.getData(), DATA_TYPE);
        } catch (JsonProcessingException e) {
            throw new RaceJobException(e);
        }
    }

    private static List<RaceJob> toJobs(List<RaceJobEntity> entities) {
        List<RaceJob> jobs = new ArrayList<>(entities.size());
        for (RaceJobEntity entity : entities) {
            jobs.add(toJob(entity));
        }
        return jobs;
    }

    private static RaceJob toJob(RaceJobEntity entity) {
        return new RaceJob(entity.getGroup(), entity.getName(), entity.getKey(), entity.getVersion(),
                entity.getTimezone(), entity.getDescription(), entity.getCron(), entity.getDependsKey(),
                entity.getEnabled(), readData(entity));
    }

    @Override
    public void add(RaceJob job) {
        if (job == null) return;
        String instance = getInstance();
        RaceJobKey jobKey = job.toKey();
        RaceJobEntity oldJob = jobStore.find(instance, jobKey);
        if (oldJob != null && job.getVersion() <= oldJob.getVersion()) return;

        RaceJobEntity entity = toEntity(job);
        long nextTime = getNextTime(entity);
        if (oldJob == null) {
            try {
                jobStore.insert(instance, entity, nextTime);
            } catch (RaceJobException e) {
                try {
                    // Another node may have inserted the job since the lookup.
                    jobStore.update(instance, entity, nextTime);
                } catch (RaceJobException ex) {
                    throw e;
                }
            }
        } else {
            jobStore.update(instance, entity, nextTime);
        }
        RaceJobEntity saved = jobStore.find(instance, jobKey);
        if (saved == null) return;
        reload(saved);
        publishJobChangeEvent(saved.toKey());
    }

    public void remove(RaceJobKey jobKey) {
        try {
            jobStore.delete(getInstance(), jobKey);
            reload(jobKey);
            publishJobChangeEvent(jobKey);
        } catch (Exception e) {
            throw new RaceJobException(e);
        }
    }

    @Override
    public void enable(RaceJobKey jobKey) {
        jobStore.enable(getInstance(), jobKey);
        reload(jobKey);
        publishJobChangeEvent(jobKey);
    }


    @Override
    public void disable(RaceJobKey jobKey) {
        jobStore.disable(getInstance(), jobKey);
        reload(jobKey);
        publishJobChangeEvent(jobKey);
    }

    @Override
    public void execute(RaceJobKey jobKey) {
        long requestTime = System.currentTimeMillis();
        if (eventBus == null) {
            handleLocalJobExecution(jobKey, requestTime, requestTime);
        } else {
            publishEvent(RaceEventType.EXECUTE, jobKey.getGroup(), jobKey.getName(), String.valueOf(requestTime));
        }
    }

    @Override
    public void execute(RaceJobKey jobKey, long scheduledTime) {
        long requestTime = System.currentTimeMillis();
        if (eventBus == null) {
            handleLocalJobExecution(jobKey, requestTime, scheduledTime);
        } else {
            publishEvent(RaceEventType.EXECUTE_WITH_SCHEDULED_TIME, jobKey.getGroup(), jobKey.getName(),
                    requestTime + ":" + scheduledTime);
        }
    }

    /**
     * Update running job active time.
     */
    private void updateActiveTime() {
        for (RaceJobContext jobContext : jobContextMap.values()) {
            Long claimTime = jobContext.getClaimTime();
            if (claimTime == null) continue;
            try {
                jobStore.updateActive(getInstance(), jobContext.getJob(), claimTime, System.currentTimeMillis());
            } catch (RuntimeException e) {
                metrics.recordHeartbeatError();
                log.error(e.getMessage(), e);
            }
        }
    }

    private void clearNotExists(List<RaceJobEntity> jobs) {
        Set<RaceJobKey> exists = new HashSet<>();
        for (RaceJobEntity job : jobs) {
            exists.add(job.toKey());
        }
        for (RaceJobKey jobKey : jobContextMap.keySet()) {
            if (exists.contains(jobKey)) continue;
            clear(jobKey);
        }
    }

    private void clear(RaceJobKey jobKey) {
        log.debug("clearing jobKey {}", jobKey);
        RaceJobContext jobContext = jobContextMap.remove(jobKey);
        if (jobContext != null) {
            jobContext.stop();
        }
        for (String key : dependsJobsMap.keySet()) {
            dependsJobsMap.computeIfPresent(key, (k, v) -> {
                v.remove(jobKey);
                return v.isEmpty() ? null : v;
            });
        }
    }

    private void reload() {
        log.debug("reloading jobs");
        try {
            List<RaceJobEntity> jobs = jobStore.findAll(getInstance());
            for (RaceJobEntity job : jobs) {
                reload(job);
            }
            clearNotExists(jobs);
        } catch (Exception e) {
            metrics.recordReloadError();
            log.error(e.getMessage(), e);
        }
    }

    private void reload(RaceJobKey jobKey) throws RaceJobException {
        RaceJobEntity job = jobStore.find(getInstance(), jobKey);
        if (job == null) {
            clear(jobKey);
        } else {
            reload(job);
        }
    }

    private void reload(RaceJobEntity job) {
        var jobContext = jobContextMap
                .computeIfAbsent(job.toKey(), key -> new RaceJobContext());

        jobContext.updateJob(job);

        addSchedule(jobContext);

        String dependsKey = job.getDependsKey();
        if (StringUtils.hasLength(dependsKey)) {
            dependsJobsMap.compute(dependsKey, (k, inner) -> {
                if (inner == null) inner = new ConcurrentHashMap<>();
                var key = job.toKey();
                inner.put(key, key);
                return inner;
            });
        }
    }

    /**
     * add job to schedule
     */
    private void addSchedule(RaceJobContext jobContext) {
        synchronized (jobContext) {
            if (!jobContext.needSchedule()) return;
            long version = jobContext.getScheduleVersion();
            if (discontinue(jobContext, version)) return;
            long scheduledTime = JobUtil.getNextTime(jobContext.getCron(), jobContext.getTimezone());
            long delay = scheduledTime - System.currentTimeMillis();
            var future = executor.schedule(() -> {
                try {
                    if (discontinue(jobContext, version)) return;
                    if (!doExecute(jobContext, scheduledTime, null)) return;
                    if (discontinue(jobContext, version)) return;
                } finally {
                    jobContext.clearFuture(version);
                }
                addSchedule(jobContext);
            }, delay, TimeUnit.MILLISECONDS);
            jobContext.setFuture(future);
        }
    }

    private boolean discontinue(RaceJobContext jobContext, long version) {
        if (isScheduleUnavailable()) return true;
        RaceJobContext currentContext = jobContextMap.get(jobContext.getJob().toKey());
        if (currentContext != jobContext || jobContext.getScheduleVersion() != version) {
            log.debug("Skip task execution.");
            return true;
        }
        return false;
    }

    private boolean doExecute(RaceJobContext jobContext, long scheduledTime, Long requestTime) {
        if (Boolean.FALSE.equals(properties.getExecutionEnabled())) return false;
        RaceJobEntity job = jobContext.getJob();
        RaceJobHandler jobHandler = jobHandlerMap.get(job.getKey());
        if (jobHandler == null) return true;
        if (!jobContext.tryExecute()) return true;

        int otherAttempts = executionAttemptsInFlight.getAndIncrement();
        try {
            delayExecute(otherAttempts);
            long startTime = System.currentTimeMillis();
            long claimTime = requestTime == null ? startTime : requestTime;
            String instance = getInstance();
            RaceJobKey jobKey = job.toKey();

            RaceJobStatus jobStatus = jobStore.getStatus(instance, jobKey);
            if (jobStatus == null) return false;
            long activeInterval = properties.getUpdateActiveInterval().toMillis();
            long activeBefore = startTime - activeInterval - activeInterval / 2;

            int compete;
            if (requestTime == null) {
                long nextTime = getNextTime(job);
                if (Objects.equals(RaceJobState.EXECUTING, jobStatus.getState())) {
                    if (jobStatus.getLastActiveTime() > activeBefore) return true;
                    compete = jobStore.reclaim(instance, jobKey, nextTime, startTime, activeBefore);
                } else {
                    compete = jobStore.compete(instance, jobKey, nextTime, startTime);
                }
            } else {
                compete = jobStore.competeRequested(instance, jobKey, claimTime, startTime, activeBefore);
            }
            if (compete == 0) return true;

            jobContext.start(claimTime);
            if (executeClaimedJob(jobContext, job, jobHandler, instance, jobKey, claimTime, scheduledTime)) {
                handleJobCompletion(jobKey, startTime);
            }
        } catch (Exception e) {
            metrics.recordExecutionError();
            log.error(e.getMessage(), e);
        } finally {
            jobContext.end();
            executionAttemptsInFlight.decrementAndGet();
        }
        return true;
    }

    private boolean executeClaimedJob(RaceJobContext jobContext, RaceJobEntity job, RaceJobHandler jobHandler,
                                      String instance, RaceJobKey jobKey, long claimTime, long scheduledTime) {
        boolean handlerSucceeded = false;
        CompletionOutcome completionOutcome = CompletionOutcome.NOT_ATTEMPTED;
        try {
            try {
                var snapshot = new RaceJobSnapshot(job.getGroup(), job.getName(), job.getKey(), job.getVersion(),
                        job.getTimezone(), job.getDescription(), job.getCron(), job.getDependsKey(), job.getEnabled(),
                        Collections.unmodifiableMap(readData(job)), scheduledTime);
                long handlerStartNanos = metrics.startHandler(jobContext);
                try {
                    jobHandler.execute(snapshot);
                    handlerSucceeded = true;
                } catch (Exception e) {
                    if (Boolean.TRUE.equals(properties.getAbortOnError())) {
                        jobHandlerMap.remove(job.getKey(), jobHandler);
                    }
                    log.error(e.getMessage(), e);
                } finally {
                    metrics.finishHandler(jobContext, handlerSucceeded, handlerStartNanos);
                }
            } catch (Exception e) {
                metrics.recordExecutionError();
                log.error(e.getMessage(), e);
            }

            completionOutcome = CompletionOutcome.WRITE_ERROR;
            int finished = jobStore.finish(instance, jobKey, claimTime, System.currentTimeMillis());
            if (finished == 0) {
                completionOutcome = CompletionOutcome.CLAIM_LOST;
                metrics.recordExecutionError();
                log.warn("Job {} no longer owns execution {}", jobKey, claimTime);
                return false;
            }
            completionOutcome = CompletionOutcome.RECORDED;
            return handlerSucceeded;
        } finally {
            jobContext.getMetrics().recordExecutionResult(new JobExecutionResult(handlerSucceeded, completionOutcome));
        }
    }

    private long getNextTime(RaceJobEntity job) {
        if (StringUtils.hasLength(job.getCron())) {
            return JobUtil.getNextTime(job.getCron(), job.getTimezone());
        }
        return 0L;
    }

    private void handleLocalJobExecution(RaceJobKey jobKey, long requestTime, long scheduledTime) {
        RaceJobContext jobContext = jobContextMap.get(jobKey);
        if (jobContext == null) return;
        doExecute(jobContext, scheduledTime, requestTime);
    }

    private void handleJobCompletion(RaceJobKey jobKey, Long time) {
        if (eventBus == null) {
            handleLocalJobCompletion(jobKey, time);
        } else {
            publishJobCompletionEvent(jobKey, time);
        }
    }

    private void handleLocalJobCompletion(RaceJobKey jobKey, Long time) {
        if (isScheduleUnavailable()) return;
        RaceJobContext jobContext = jobContextMap.get(jobKey);
        if (jobContext == null || jobContext.getJob() == null) return;
        var map = dependsJobsMap.get(jobContext.getJob().getKey());
        if (map == null) return;
        for (RaceJobKey value : map.values()) {
            RaceJobContext context = jobContextMap.get(value);
            if (context == null) continue;
            executor.submit(() -> doExecute(context, time, time));
        }
    }

    private void publishJobChangeEvent(RaceJobKey jobKey) {
        publishEvent(RaceEventType.CHANGE, jobKey.getGroup(), jobKey.getName());
    }

    private void publishJobCompletionEvent(RaceJobKey key, Long time) {
        publishEvent(RaceEventType.COMPLETE, key.getGroup(), key.getName(), String.valueOf(time));
    }

    private void handleEvent(String body) {
        String[] result = body.split(EVENT_SPLIT);
        String[] array = new String[4];
        System.arraycopy(result, 0, array, 0, result.length);
        int type = Integer.parseInt(array[0]);
        String group = array[1];
        String name = array[2];
        RaceJobKey jobKey = new RaceJobKey(group, name);
        switch (type) {
            case RaceEventType.CHANGE:
                reload(jobKey);
                break;
            case RaceEventType.EXECUTE:
                long requestTime = Long.parseLong(array[3]);
                handleLocalJobExecution(jobKey, requestTime, requestTime);
                break;
            case RaceEventType.EXECUTE_WITH_SCHEDULED_TIME:
                String[] times = array[3].split(":", 2);
                handleLocalJobExecution(jobKey, Long.parseLong(times[0]), Long.parseLong(times[1]));
                break;
            case RaceEventType.COMPLETE:
                handleLocalJobCompletion(jobKey, Long.valueOf(array[3]));
                break;
            default:
        }
    }

    /**
     * Calculate the delay time based on the CPU usage rate and the number of currently executed tasks
     */
    private void delayExecute(int count) {
        if (count == 0) return;
        long delay = (long) (count * 10L + (getCpuUsage() * 100));
        if (delay > 100) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                log.error(e.getMessage(), e);
            }
        }
    }

    private double getCpuUsage() {
        return ((OperatingSystemMXBean) ManagementFactory
                .getOperatingSystemMXBean()).getCpuLoad();
    }

    private void publishEvent(int type, String... args) {
        if (eventBus == null) return;
        StringBuilder message = new StringBuilder();
        message.append(type);
        for (String arg : args) {
            message.append(EVENT_SPLIT).append(arg);
        }
        eventBus.send(message.toString());
    }
}

