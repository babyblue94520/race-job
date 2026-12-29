package pers.clare.racejob.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.management.OperatingSystemMXBean;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.Ordered;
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
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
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
public class RaceJobSchedulerImpl implements RaceJobScheduler, InitializingBean, DisposableBean, CommandLineRunner,
        ApplicationContextAware {
    private static final ObjectMapper om = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> DATA_TYPE = new TypeReference<>() {};

    protected static final String EVENT_SPLIT = "\n";

    /** Time for interrupted handlers to stop and record their completion. */
    private static final Duration INTERRUPT_GRACE = Duration.ofSeconds(5);

    private final ConcurrentMap<RaceJobKey, RaceJobContext> jobContextMap = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, RaceJobHandler> jobHandlerMap = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, ConcurrentMap<RaceJobKey, RaceJobKey>> dependsJobsMap = new ConcurrentHashMap<>();

    private final AtomicInteger executionAttemptsInFlight = new AtomicInteger();

    private final RaceJobMetricsCollector metrics = new RaceJobMetricsCollector(jobContextMap,
            () -> !isScheduleUnavailable());

    private final RaceJobProperties properties;

    private final RaceJobStore jobStore;

    private final RaceJobEventBus eventBus;

    /** Keeps each store read and its local application together so a stale read cannot replace a newer one. */
    private final Object reloadLock = new Object();

    private volatile ScheduledExecutorService executor;
    private ScheduledExecutorService heartbeatExecutor;

    private volatile boolean destroyed = false;
    private boolean stopped = false;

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

    /** Stops with the context instead of with this bean, because beans used by handlers may be destroyed earlier. */
    @Override
    public void setApplicationContext(ApplicationContext applicationContext) {
        if (applicationContext instanceof ConfigurableApplicationContext context) {
            context.addApplicationListener(new ContextClosedListener(context));
        }
    }

    /** Stops claiming jobs, then keeps heartbeats alive until running handlers finish or the timeout expires. */
    @Override
    public synchronized void destroy() {
        if (stopped) return;
        stopped = true;
        destroyed = true;
        if (executor == null) return;
        log.info("Shutdown...");
        executor.shutdown();
        try {
            if (!awaitExecutions(properties.getShutdownTimeout())) {
                log.warn("Interrupting jobs that are still running after {}", properties.getShutdownTimeout());
                executor.shutdownNow();
                if (!awaitExecutions(INTERRUPT_GRACE)) {
                    log.warn("Jobs did not stop. Other nodes can claim them after their heartbeats expire.");
                }
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            if (heartbeatExecutor != null) heartbeatExecutor.shutdownNow();
        }
        log.info("Shutdown completed");
    }

    private boolean awaitExecutions(Duration timeout) throws InterruptedException {
        long start = System.nanoTime();
        if (!executor.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS)) return false;
        // Without an event bus, manual executions run on their callers' threads instead of the pool.
        while (executionAttemptsInFlight.get() > 0) {
            if (System.nanoTime() - start >= timeout.toNanos()) return false;
            Thread.sleep(20);
        }
        return true;
    }

    @Override
    public synchronized void run(String... args) {
        // Another runner may already have closed the context. Threads started now would keep the JVM alive.
        if (stopped || Boolean.FALSE.equals(properties.getExecutionEnabled())) return;
        var pool = new ScheduledThreadPoolExecutor(properties.getThreadCount(), new CustomizableThreadFactory("race-job-"));
        // Otherwise shutdown would wait for timers of future occurrences.
        pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        // Otherwise a replaced timer would stay in memory until its original due time.
        pool.setRemoveOnCancelPolicy(true);
        executor = pool;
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
                    job.getTimezone() == null ? "" : job.getTimezone(), job.getDescription(), job.getCron(),
                    job.getDependsKey(), job.getEnabled(), om.writeValueAsString(job.getData()));
        } catch (JsonProcessingException e) {
            throw new RaceJobException(e);
        }
    }

    private static Map<String, Object> readData(RaceJobEntity entity) {
        if (!StringUtils.hasText(entity.getData())) return Collections.emptyMap();
        try {
            Map<String, Object> data = om.readValue(entity.getData(), DATA_TYPE);
            return data == null ? Collections.emptyMap() : data;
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
        long nextTime = getNextTime(entity, System.currentTimeMillis());
        RaceJobException insertFailure = null;
        if (oldJob == null) {
            try {
                jobStore.insert(instance, entity, nextTime);
            } catch (RaceJobException e) {
                insertFailure = e;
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
        if (reload(jobKey)) {
            publishJobChangeEvent(jobKey);
        } else if (insertFailure != null && !isDuplicateKey(insertFailure)) {
            throw insertFailure;
        }
    }

    /** With a duplicate key, another node added the job first. It can be missing here only if it was removed since. */
    private static boolean isDuplicateKey(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLIntegrityConstraintViolationException) return true;
        }
        return false;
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
            } catch (Throwable e) {
                // Anything that escapes would cancel all later heartbeats, even after a transient Error.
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
        if (jobContext == null) return;
        jobContext.stop();
        removeDependency(jobContext.getJob());
    }

    private void removeDependency(RaceJobEntity job) {
        if (!StringUtils.hasLength(job.getDependsKey())) return;
        dependsJobsMap.computeIfPresent(job.getDependsKey(), (key, dependents) -> {
            dependents.remove(job.toKey());
            return dependents.isEmpty() ? null : dependents;
        });
    }

    private void reload() {
        log.debug("reloading jobs");
        try {
            synchronized (reloadLock) {
                List<RaceJobEntity> jobs = jobStore.findAll(getInstance());
                for (RaceJobEntity job : jobs) {
                    try {
                        reload(job);
                    } catch (RuntimeException e) {
                        metrics.recordReloadError();
                        log.error("Failed to load {}", job.toKey(), e);
                    }
                }
                clearNotExists(jobs);
            }
        } catch (Throwable e) {
            // Anything that escapes would cancel all later reloads.
            metrics.recordReloadError();
            log.error(e.getMessage(), e);
        }
    }

    /** Applies the stored definition and returns whether the job exists. */
    private boolean reload(RaceJobKey jobKey) throws RaceJobException {
        synchronized (reloadLock) {
            RaceJobEntity job = jobStore.find(getInstance(), jobKey);
            if (job == null) {
                clear(jobKey);
                return false;
            }
            reload(job);
            return true;
        }
    }

    private void reload(RaceJobEntity job) {
        var jobContext = jobContextMap
                .computeIfAbsent(job.toKey(), key -> new RaceJobContext());

        RaceJobEntity previous = jobContext.getJob();
        jobContext.updateJob(job);

        String dependsKey = job.getDependsKey();
        if (previous != null && !Objects.equals(previous.getDependsKey(), dependsKey)) {
            removeDependency(previous);
        }
        if (StringUtils.hasLength(dependsKey)) {
            dependsJobsMap.compute(dependsKey, (k, inner) -> {
                if (inner == null) inner = new ConcurrentHashMap<>();
                var key = job.toKey();
                inner.put(key, key);
                return inner;
            });
        }

        addSchedule(jobContext);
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
                    if (!doExecute(jobContext, scheduledTime, null, false)) return;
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

    /**
     * @param requestTime deduplication time of a manual or dependent execution, or null for a cron occurrence
     * @param manual      whether to run the job even if it is disabled
     */
    private boolean doExecute(RaceJobContext jobContext, long scheduledTime, Long requestTime, boolean manual) {
        if (destroyed) return false;
        if (Boolean.FALSE.equals(properties.getExecutionEnabled())) return false;
        RaceJobEntity job = jobContext.getJob();
        RaceJobHandler jobHandler = jobHandlerMap.get(job.getKey());
        if (jobHandler == null) return true;
        if (!jobContext.tryExecute()) return true;

        int otherAttempts = executionAttemptsInFlight.getAndIncrement();
        try {
            if (!delayExecute(otherAttempts) || destroyed) return true;
            long startTime = System.currentTimeMillis();
            long claimTime = requestTime == null ? startTime : requestTime;
            String instance = getInstance();
            RaceJobKey jobKey = job.toKey();

            RaceJobStatus jobStatus = jobStore.getStatus(instance, jobKey);
            if (jobStatus == null) return false;
            if (!manual && Boolean.FALSE.equals(jobStatus.getEnabled())) return true;
            long activeInterval = properties.getUpdateActiveInterval().toMillis();
            long activeBefore = startTime - activeInterval - activeInterval / 2;

            int compete;
            if (requestTime == null) {
                // Another node already claimed this occurrence, or the schedule has changed.
                if (jobStatus.getNextTime() != null && jobStatus.getNextTime() > scheduledTime) return true;
                // Timers can fire slightly early, so the next occurrence must also be later than this one.
                long nextTime = getNextTime(job, Math.max(startTime, scheduledTime));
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
            Long completedTime = executeClaimedJob(jobContext, job, jobHandler, instance, jobKey, claimTime, scheduledTime);
            if (completedTime != null) handleJobCompletion(jobKey, startTime, completedTime);
        } catch (Exception e) {
            metrics.recordExecutionError();
            log.error(e.getMessage(), e);
        } catch (Error e) {
            // The executor would otherwise keep this only in a future that nobody reads.
            log.error("Execution of {} aborted", job.toKey(), e);
            throw e;
        } finally {
            jobContext.end();
            executionAttemptsInFlight.decrementAndGet();
        }
        return true;
    }

    /** Returns the recorded completion time, or null if dependent jobs must not run. */
    private Long executeClaimedJob(RaceJobContext jobContext, RaceJobEntity job, RaceJobHandler jobHandler,
                                   String instance, RaceJobKey jobKey, long claimTime, long scheduledTime) {
        boolean handlerSucceeded = false;
        boolean interrupted = false;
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
                    interrupted = e instanceof InterruptedException;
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

            // A pending interrupt can make the connection pool or driver reject the completion write.
            interrupted |= Thread.interrupted();
            completionOutcome = CompletionOutcome.WRITE_ERROR;
            long completedTime = System.currentTimeMillis();
            int finished = jobStore.finish(instance, jobKey, claimTime, completedTime);
            if (finished == 0) {
                completionOutcome = CompletionOutcome.CLAIM_LOST;
                metrics.recordExecutionError();
                log.warn("Job {} no longer owns execution {}", jobKey, claimTime);
                return null;
            }
            completionOutcome = CompletionOutcome.RECORDED;
            return handlerSucceeded ? completedTime : null;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
            jobContext.getMetrics().recordExecutionResult(new JobExecutionResult(handlerSucceeded, completionOutcome));
        }
    }

    private long getNextTime(RaceJobEntity job, long after) {
        if (StringUtils.hasLength(job.getCron())) {
            return JobUtil.getNextTime(job.getCron(), job.getTimezone(), after);
        }
        return 0L;
    }

    private void handleLocalJobExecution(RaceJobKey jobKey, long requestTime, long scheduledTime) {
        if (destroyed || Boolean.FALSE.equals(properties.getExecutionEnabled())) return;
        try {
            // Another node may have added the job since the last reload.
            if (!jobContextMap.containsKey(jobKey) && !reload(jobKey)) return;
        } catch (RuntimeException e) {
            metrics.recordExecutionError();
            log.error("Failed to load {}", jobKey, e);
            return;
        }
        RaceJobContext jobContext = jobContextMap.get(jobKey);
        if (jobContext == null) return;
        doExecute(jobContext, scheduledTime, requestTime, true);
    }

    /** Runs a manual request on the job pool because its handler would block every later event on the bus thread. */
    private void handleExecuteEvent(RaceJobKey jobKey, long requestTime, long scheduledTime) {
        if (destroyed) return;
        if (executor == null) {
            handleLocalJobExecution(jobKey, requestTime, scheduledTime);
        } else {
            executor.submit(() -> handleLocalJobExecution(jobKey, requestTime, scheduledTime));
        }
    }

    private void handleJobCompletion(RaceJobKey jobKey, long startTime, long completedTime) {
        if (eventBus == null) {
            handleLocalJobCompletion(jobKey, startTime, completedTime);
        } else {
            publishJobCompletionEvent(jobKey, startTime, completedTime);
        }
    }

    /**
     * Runs the dependent jobs with the start time of their upstream as the scheduled time. Deduplication uses the
     * completion time, because a dependent that started while the upstream was still running has not seen its result.
     */
    private void handleLocalJobCompletion(RaceJobKey jobKey, long startTime, long completedTime) {
        if (isScheduleUnavailable()) return;
        RaceJobContext jobContext = jobContextMap.get(jobKey);
        if (jobContext == null || jobContext.getJob() == null) return;
        var map = dependsJobsMap.get(jobContext.getJob().getKey());
        if (map == null) return;
        for (RaceJobKey value : map.values()) {
            // Every run completes after it started, so a job that depends on itself would repeat forever.
            if (value.equals(jobKey)) continue;
            RaceJobContext context = jobContextMap.get(value);
            if (context == null) continue;
            executor.submit(() -> doExecute(context, startTime, completedTime, false));
        }
    }

    private void publishJobChangeEvent(RaceJobKey jobKey) {
        publishEvent(RaceEventType.CHANGE, jobKey.getGroup(), jobKey.getName());
    }

    /** Versions up to 4.1.0 send only the start time and reject this format. */
    private void publishJobCompletionEvent(RaceJobKey key, long startTime, long completedTime) {
        publishEvent(RaceEventType.COMPLETE, key.getGroup(), key.getName(), startTime + ":" + completedTime);
    }

    private void handleEvent(String body) {
        String[] array = Arrays.copyOf(body.split(EVENT_SPLIT), 4);
        int type = Integer.parseInt(array[0]);
        String group = array[1];
        String name = array[2];
        RaceJobKey jobKey = new RaceJobKey(group, name);
        switch (type) {
            case RaceEventType.CHANGE:
                try {
                    reload(jobKey);
                } catch (RuntimeException e) {
                    metrics.recordReloadError();
                    throw e;
                }
                break;
            case RaceEventType.EXECUTE:
                long requestTime = Long.parseLong(array[3]);
                handleExecuteEvent(jobKey, requestTime, requestTime);
                break;
            case RaceEventType.EXECUTE_WITH_SCHEDULED_TIME:
                String[] executeTimes = array[3].split(":", 2);
                handleExecuteEvent(jobKey, Long.parseLong(executeTimes[0]), Long.parseLong(executeTimes[1]));
                break;
            case RaceEventType.COMPLETE:
                String[] completeTimes = array[3].split(":", 2);
                handleLocalJobCompletion(jobKey, Long.parseLong(completeTimes[0]), Long.parseLong(completeTimes[1]));
                break;
            default:
        }
    }

    /**
     * Calculate the delay time based on the CPU usage rate and the number of currently executed tasks
     *
     * @return false if the thread was interrupted while waiting
     */
    private boolean delayExecute(int count) {
        if (count == 0) return true;
        long delay = (long) (count * 10L + (getCpuUsage() * 100));
        if (delay > 100) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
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

    /** Runs before other listeners because some, such as Spring's task executors, stop accepting work on this event. */
    private final class ContextClosedListener implements ApplicationListener<ContextClosedEvent>, Ordered {
        private final ApplicationContext context;

        private ContextClosedListener(ApplicationContext context) {
            this.context = context;
        }

        @Override
        public void onApplicationEvent(ContextClosedEvent event) {
            // Closing a child context also notifies the listeners of its parent.
            if (event.getApplicationContext() == context) destroy();
        }

        /** Spring only waits for this listener if it runs on the thread that closes the context. */
        @Override
        public boolean supportsAsyncExecution() {
            return false;
        }

        @Override
        public int getOrder() {
            return HIGHEST_PRECEDENCE;
        }
    }
}

