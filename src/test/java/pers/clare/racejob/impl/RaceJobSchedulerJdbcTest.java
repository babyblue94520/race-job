package pers.clare.racejob.impl;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import pers.clare.racejob.RaceJobEventBus;
import pers.clare.racejob.RaceJobProperties;
import pers.clare.racejob.constant.RaceEventType;
import pers.clare.racejob.constant.RaceJobState;
import pers.clare.racejob.exception.RaceJobException;
import pers.clare.racejob.util.JobUtil;
import pers.clare.racejob.vo.RaceJob;
import pers.clare.racejob.vo.RaceJobEntity;
import pers.clare.racejob.vo.RaceJobKey;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Runs the scheduler against the real JDBC store. */
@Timeout(30)
class RaceJobSchedulerJdbcTest {
    private static final String EVERY_SECOND = "* * * * * ?";

    private final RaceJobProperties properties = new RaceJobProperties();
    private EmbeddedDatabase database;
    private JdbcRaceJobStoreImpl store;
    private RaceJobSchedulerImpl scheduler;

    @BeforeEach
    void setUp() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("schema/race-job/h2.sql").build();
        store = new JdbcRaceJobStoreImpl(database);
        properties.setThreadCount(4);
        properties.setReloadInterval(Duration.ofHours(1));
        scheduler = new RaceJobSchedulerImpl(properties, store);
    }

    @AfterEach
    void tearDown() {
        scheduler.destroy();
        database.shutdown();
    }

    @Test
    void aDependentFollowsOnlyItsCurrentUpstream() throws Exception {
        var ran = new LinkedBlockingQueue<Long>();
        scheduler.run();
        scheduler.registerHandler("old", ignored -> {});
        scheduler.registerHandler("new", ignored -> {});
        scheduler.registerHandler("report", job -> ran.add(job.getScheduledTime()));
        var oldUpstream = job("old").build();
        var newUpstream = job("new").build();
        scheduler.add(oldUpstream);
        scheduler.add(newUpstream);
        scheduler.add(job("report").dependsKey("old").build());
        scheduler.add(job("report").dependsKey("new").version(2).build());

        scheduler.execute(oldUpstream.toKey());
        assertNull(ran.poll(500, TimeUnit.MILLISECONDS));
        scheduler.execute(newUpstream.toKey());
        assertNotNull(ran.poll(5, TimeUnit.SECONDS));
    }

    @Test
    void aDependentThatRanDuringItsUpstreamRunsAgainAfterTheUpstreamCompletes() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ran = new LinkedBlockingQueue<Long>();
        var upstream = job("upstream").build();
        var report = job("report").dependsKey("upstream").build();
        scheduler.registerHandler("upstream", ignored -> {
            entered.countDown();
            release.await();
        });
        scheduler.registerHandler("report", job -> ran.add(job.getScheduledTime()));
        scheduler.run();
        scheduler.add(upstream);
        scheduler.add(report);
        var execution = CompletableFuture.runAsync(() -> scheduler.execute(upstream.toKey()));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        Thread.sleep(5);
        scheduler.execute(report.toKey());
        Long ownRun = ran.poll(5, TimeUnit.SECONDS);
        assertNotNull(ownRun);

        Thread.sleep(5);
        release.countDown();
        execution.join();

        Long dependentRun = ran.poll(5, TimeUnit.SECONDS);
        assertNotNull(dependentRun);
        assertTrue(dependentRun < ownRun, "a dependent receives the start time of its upstream");
    }

    @Test
    void aDependentFollowsEachUpstreamWhenTheFirstToStartFinishesLast() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ran = new LinkedBlockingQueue<Long>();
        var slow = job("upstream").name("slow").build();
        var fast = job("upstream").name("fast").build();
        var report = job("report").dependsKey("upstream").build();
        scheduler.registerHandler("upstream", job -> {
            if (!"slow".equals(job.getName())) return;
            entered.countDown();
            release.await();
        });
        scheduler.registerHandler("report", job -> ran.add(job.getScheduledTime()));
        scheduler.run();
        scheduler.add(slow);
        scheduler.add(fast);
        scheduler.add(report);
        var execution = CompletableFuture.runAsync(() -> scheduler.execute(slow.toKey()));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        Thread.sleep(5);
        scheduler.execute(fast.toKey());
        Long afterFast = ran.poll(5, TimeUnit.SECONDS);
        assertNotNull(afterFast);
        awaitWaiting(report.toKey());

        Thread.sleep(5);
        release.countDown();
        execution.join();

        Long afterSlow = ran.poll(5, TimeUnit.SECONDS);
        assertNotNull(afterSlow);
        assertTrue(afterSlow < afterFast, "a dependent receives the start time of its upstream");
    }

    @Test
    void aCompletionEventCarriesBothTimesAndRunsADependentOnce() throws Exception {
        var bus = new RecordingBus();
        var ran = new LinkedBlockingQueue<Long>();
        var upstream = job("upstream").build();
        var report = job("report").dependsKey("upstream").build();
        scheduler = new RaceJobSchedulerImpl(properties, store, bus);
        scheduler.afterPropertiesSet();
        scheduler.registerHandler("upstream", ignored -> Thread.sleep(20));
        scheduler.registerHandler("report", job -> ran.add(job.getScheduledTime()));
        scheduler.run();
        scheduler.add(upstream);
        scheduler.add(report);
        scheduler.execute(upstream.toKey());
        bus.listener.accept(bus.last(RaceEventType.EXECUTE));

        String event = awaitCompletionEvent(bus);
        assertTrue(event.matches("2\nbilling\nupstream\n\\d+:\\d+"), event);
        String[] times = event.split("\n")[3].split(":");
        long startTime = Long.parseLong(times[0]);
        long completedTime = Long.parseLong(times[1]);
        assertEquals(completedTime, queryTime("end_time", upstream.toKey()));
        assertTrue(completedTime >= startTime + 20);

        bus.listener.accept(event);
        assertEquals(startTime, ran.poll(5, TimeUnit.SECONDS));
        awaitWaiting(report.toKey());
        assertEquals(completedTime, queryTime("start_time", report.toKey()));
        bus.listener.accept(event);
        assertNull(ran.poll(500, TimeUnit.MILLISECONDS), "a repeated event must not run the dependent again");
    }

    @Test
    void aJobThatDependsOnItselfDoesNotRepeatForever() throws Exception {
        var bus = new RecordingBus();
        var executions = new AtomicInteger();
        var job = job("close").dependsKey("close").build();
        scheduler = new RaceJobSchedulerImpl(properties, store, bus);
        scheduler.afterPropertiesSet();
        scheduler.registerHandler("close", ignored -> {
            executions.incrementAndGet();
            Thread.sleep(20);
        });
        scheduler.run();
        scheduler.add(job);
        scheduler.execute(job.toKey());
        bus.listener.accept(bus.last(RaceEventType.EXECUTE));
        String event = awaitCompletionEvent(bus);
        // The node releases the job shortly after it sends the event.
        Thread.sleep(200);

        bus.listener.accept(event);

        Thread.sleep(500);
        assertEquals(1, executions.get());
    }

    @Test
    void aDisabledDependentRunsOnlyOnManualRequest() throws Exception {
        var ran = new LinkedBlockingQueue<Long>();
        var upstream = job("upstream").build();
        var report = job("report").dependsKey("upstream").build();
        scheduler.run();
        scheduler.registerHandler("upstream", ignored -> {});
        scheduler.registerHandler("report", job -> ran.add(job.getScheduledTime()));
        scheduler.add(upstream);
        scheduler.add(report);
        scheduler.disable(report.toKey());

        scheduler.execute(upstream.toKey());
        assertNull(ran.poll(500, TimeUnit.MILLISECONDS));
        scheduler.execute(report.toKey());
        assertNotNull(ran.poll(5, TimeUnit.SECONDS));
    }

    @Test
    void storesRegionTimezonesAndNormalizesNull() {
        var region = job("region").timezone("America/Argentina/ComodRivadavia").build();
        var none = job("none").timezone(null).build();
        scheduler.add(region);
        scheduler.add(none);

        assertEquals(region.getTimezone(), scheduler.find(region.toKey()).getTimezone());
        assertEquals("", scheduler.find(none.toKey()).getTimezone());
    }

    @Test
    void reportsAJobThatCouldNotBeInserted() {
        var tooLong = job("close").description("x".repeat(201)).build();

        assertThrows(RaceJobException.class, () -> scheduler.add(tooLong));
    }

    @Test
    void acceptsAJobThatAnotherNodeAddedAndRemovedMeanwhile() {
        var job = job("close").build();
        store = new JdbcRaceJobStoreImpl(database) {
            @Override
            public void insert(String instance, RaceJobEntity entity, long nextTime) {
                super.insert(instance, entity, nextTime);
                super.insert(instance, entity, nextTime);
            }

            @Override
            public void update(String instance, RaceJobEntity entity, long nextTime) {
                super.update(instance, entity, nextTime);
                super.delete(instance, entity.toKey());
            }
        };
        scheduler = new RaceJobSchedulerImpl(properties, store);

        assertDoesNotThrow(() -> scheduler.add(job));
        assertNull(scheduler.find(job.toKey()));
    }

    @Test
    void aBrokenDefinitionDoesNotKeepOthersFromLoading() throws Exception {
        var ran = new CountDownLatch(1);
        store.insert(properties.getInstance(), entity("a-broken", "not a cron"), 0L);
        store.insert(properties.getInstance(), entity("b-valid", EVERY_SECOND), 0L);
        scheduler.registerHandler("b-valid", ignored -> ran.countDown());

        scheduler.run();

        assertTrue(ran.await(5, TimeUnit.SECONDS));
        assertEquals(1, scheduler.getMetricsProvider().getStats().getReloadErrorCount());
    }

    @Test
    void readsRowsWithoutData() {
        new JdbcTemplate(database).update("INSERT INTO race_job(`instance`,`group`,`name`,`key`) VALUES (?,?,?,?)",
                properties.getInstance(), "billing", "manual", "manual");

        assertEquals(Map.of(), scheduler.findAll().get(0).getData());
    }

    @Test
    void manuallyRunsAJobAddedByAnotherNodeSinceTheLastReload() throws Exception {
        var ran = new CountDownLatch(1);
        var job = job("close").build();
        scheduler.registerHandler("close", ignored -> ran.countDown());
        new RaceJobSchedulerImpl(properties, store).add(job);

        scheduler.execute(job.toKey());

        assertEquals(0, ran.getCount());
    }

    @Test
    void replacedTimersDoNotAccumulate() {
        scheduler.run();
        for (int day = 1; day <= 20; day++) {
            scheduler.add(job("close").version(day).cron("0 0 0 " + day + " * ?").build());
        }

        var pool = (ScheduledThreadPoolExecutor) ReflectionTestUtils.getField(scheduler, "executor");
        // The periodic reload and the current timer.
        assertTrue(pool.getQueue().size() <= 2, () -> "queued timers: " + pool.getQueue().size());
    }

    @Test
    void heartbeatsAndReloadsContinueAfterAnError() throws Exception {
        properties.setUpdateActiveInterval(Duration.ofMillis(50));
        properties.setReloadInterval(Duration.ofMillis(50));
        var reloads = new AtomicInteger();
        var heartbeats = new AtomicInteger();
        var recovered = new CountDownLatch(2);
        store = new JdbcRaceJobStoreImpl(database) {
            @Override
            public List<RaceJobEntity> findAll(String instance) {
                failOnce(reloads);
                return super.findAll(instance);
            }

            @Override
            public void updateActive(String instance, RaceJobEntity job, long claimTime, long activeTime) {
                failOnce(heartbeats);
                super.updateActive(instance, job, claimTime, activeTime);
            }

            private void failOnce(AtomicInteger calls) {
                int call = calls.incrementAndGet();
                if (call == 1) throw new OutOfMemoryError("unable to create native thread");
                if (call == 2) recovered.countDown();
            }
        };
        scheduler = new RaceJobSchedulerImpl(properties, store);
        var job = job("close").build();
        var finishedInTime = new AtomicBoolean();
        scheduler.registerHandler("close", ignored -> finishedInTime.set(recovered.await(5, TimeUnit.SECONDS)));
        scheduler.add(job);
        scheduler.run();

        scheduler.execute(job.toKey());

        assertTrue(finishedInTime.get());
        assertEquals(1, scheduler.getMetricsProvider().getStats().getReloadErrorCount());
        assertEquals(1, scheduler.getMetricsProvider().getStats().getHeartbeatErrorCount());
    }

    @Test
    void countsAChangeEventThatCouldNotBeApplied() {
        var bus = new RecordingBus();
        store = new JdbcRaceJobStoreImpl(database) {
            @Override
            public RaceJobEntity find(String instance, RaceJobKey jobKey) {
                throw new RaceJobException("database unavailable");
            }
        };
        scheduler = new RaceJobSchedulerImpl(properties, store, bus);
        scheduler.afterPropertiesSet();

        assertThrows(RaceJobException.class,
                () -> bus.listener.accept(RaceEventType.CHANGE + "\nbilling\nclose"));
        assertEquals(1, scheduler.getMetricsProvider().getStats().getReloadErrorCount());
    }

    @Test
    void aLongManualExecutionDoesNotBlockTheEventBus() throws Exception {
        var bus = new RecordingBus();
        scheduler = new RaceJobSchedulerImpl(properties, store, bus);
        scheduler.afterPropertiesSet();
        scheduler.run();
        var job = job("close").build();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        scheduler.registerHandler("close", ignored -> {
            entered.countDown();
            release.await();
        });
        scheduler.add(job);
        scheduler.execute(job.toKey());
        var busThread = new Thread(() -> bus.listener.accept(bus.last(RaceEventType.EXECUTE)));
        try {
            busThread.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            busThread.join(1000);
            assertFalse(busThread.isAlive());
        } finally {
            release.countDown();
            busThread.join();
        }
    }

    @Test
    void ignoresEventsAfterShutdown() {
        var bus = new RecordingBus();
        scheduler = new RaceJobSchedulerImpl(properties, store, bus);
        scheduler.afterPropertiesSet();
        scheduler.run();
        var ran = new AtomicBoolean();
        var job = job("close").build();
        scheduler.registerHandler("close", ignored -> ran.set(true));
        scheduler.add(job);
        scheduler.execute(job.toKey());

        scheduler.destroy();
        bus.listener.accept(bus.last(RaceEventType.EXECUTE));

        assertFalse(ran.get());
    }

    @Test
    void shutdownRecordsTheCompletionOfAnInterruptedHandler() throws Exception {
        properties.setShutdownTimeout(Duration.ofMillis(100));
        var job = job("close").cron(EVERY_SECOND).build();
        var entered = new CountDownLatch(1);
        scheduler.registerHandler("close", ignored -> {
            entered.countDown();
            Thread.sleep(20_000);
        });
        scheduler.run();
        scheduler.add(job);
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        scheduler.destroy();

        assertEquals(RaceJobState.WAITING, store.getStatus(properties.getInstance(), job.toKey()).getState());
    }

    @Test
    void aLateWorkerDoesNotRepeatAnOccurrenceClaimedByAnotherNode() throws Exception {
        properties.setThreadCount(1);
        var busy = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        BlockingQueue<Long> scheduledTimes = new LinkedBlockingQueue<>();
        scheduler.registerHandler("blocker", ignored -> {
            busy.countDown();
            release.await();
        });
        scheduler.registerHandler("close", job -> scheduledTimes.add(job.getScheduledTime()));
        scheduler.run();
        // The upstream completion makes the only worker busy while the cron occurrence becomes due.
        scheduler.registerHandler("trigger", ignored -> {});
        scheduler.add(job("trigger").build());
        scheduler.add(job("blocker").dependsKey("trigger").build());
        Thread.sleep(1000 - System.currentTimeMillis() % 1000);
        scheduler.execute(job("trigger").build().toKey());
        assertTrue(busy.await(5, TimeUnit.SECONDS));
        var job = job("close").cron(EVERY_SECOND).build();
        scheduler.add(job);
        long occurrence = JobUtil.getNextTime(EVERY_SECOND, "");
        Thread.sleep(occurrence - System.currentTimeMillis() + 5);
        long claimTime = System.currentTimeMillis();
        assertEquals(1, store.compete(properties.getInstance(), job.toKey(), occurrence + 1000, claimTime));
        assertEquals(1, store.finish(properties.getInstance(), job.toKey(), claimTime, claimTime));

        Thread.sleep(1500);
        release.countDown();

        assertTrue(scheduledTimes.poll(5, TimeUnit.SECONDS) > occurrence);
    }

    @Test
    void aReloadDoesNotDropAJobAddedWhileItReads() throws Exception {
        var job = job("close").build();
        var racing = new AtomicBoolean(true);
        List<Thread> adders = new CopyOnWriteArrayList<>();
        var reloaded = new CountDownLatch(1);
        store = new JdbcRaceJobStoreImpl(database) {
            @Override
            public List<RaceJobEntity> findAll(String instance) {
                var jobs = super.findAll(instance);
                if (racing.compareAndSet(true, false)) {
                    var adder = new Thread(() -> scheduler.add(job));
                    adders.add(adder);
                    adder.start();
                    try {
                        adder.join(500);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    reloaded.countDown();
                }
                return jobs;
            }
        };
        scheduler = new RaceJobSchedulerImpl(properties, store);
        scheduler.run();
        assertTrue(reloaded.await(5, TimeUnit.SECONDS));
        adders.get(0).join();
        Thread.sleep(300);

        assertTrue(scheduler.getMetricsProvider().getStats().getJobs().containsKey(job.toKey()));
    }

    @Test
    void claimsArePersistedWhenThePoolDisablesAutoCommit() {
        try (var pool = new HikariDataSource()) {
            pool.setDataSource(database);
            pool.setAutoCommit(false);
            var pooled = new JdbcRaceJobStoreImpl(pool);
            var entity = entity("close", "");
            pooled.insert("scheduler", entity, 0L);

            assertEquals(1, pooled.compete("scheduler", entity.toKey(), 100L, 90L));
            assertEquals(0, pooled.compete("scheduler", entity.toKey(), 100L, 91L));
            assertEquals(RaceJobState.EXECUTING, store.getStatus("scheduler", entity.toKey()).getState());
        }
    }

    @Test
    void leavesTheCallersTransactionOpen() {
        var joined = new JdbcRaceJobStoreImpl(new TransactionAwareDataSourceProxy(database));
        var entity = entity("close", "");

        new TransactionTemplate(new DataSourceTransactionManager(database)).executeWithoutResult(status -> {
            joined.insert("scheduler", entity, 0L);
            assertNotNull(joined.find("scheduler", entity.toKey()));
            status.setRollbackOnly();
        });

        assertNull(store.find("scheduler", entity.toKey()));
    }

    @Test
    void findsTheOccurrenceAfterTheSuppliedTimeInTheJobTimezone() {
        long midnight = Instant.parse("2026-12-28T16:00:00Z").toEpochMilli();

        assertEquals(midnight, JobUtil.getNextTime("0 0 0 * * ?", "Asia/Taipei", midnight - 1));
        assertEquals(midnight + Duration.ofDays(1).toMillis(),
                JobUtil.getNextTime("0 0 0 * * ?", "Asia/Taipei", midnight));
    }

    private static String awaitCompletionEvent(RecordingBus bus) throws InterruptedException {
        while (bus.events.stream().noneMatch(event -> event.startsWith(RaceEventType.COMPLETE + "\n"))) {
            Thread.sleep(10);
        }
        return bus.last(RaceEventType.COMPLETE);
    }

    private void awaitWaiting(RaceJobKey jobKey) throws InterruptedException {
        while (store.getStatus(properties.getInstance(), jobKey).getState() != RaceJobState.WAITING) {
            Thread.sleep(10);
        }
    }

    private Long queryTime(String column, RaceJobKey jobKey) {
        return new JdbcTemplate(database).queryForObject("SELECT " + column
                        + " FROM race_job WHERE `instance` = ? AND `group` = ? AND `name` = ?", Long.class,
                properties.getInstance(), jobKey.getGroup(), jobKey.getName());
    }

    private static RaceJob.RaceJobBuilder job(String key) {
        return RaceJob.builder().group("billing").name(key).key(key);
    }

    private static RaceJobEntity entity(String key, String cron) {
        return new RaceJobEntity("billing", key, key, 1, "", "", cron, "", true, "{}");
    }

    private static final class RecordingBus implements RaceJobEventBus {
        private final List<String> events = new CopyOnWriteArrayList<>();
        private volatile Consumer<String> listener;

        @Override
        public void send(String body) {
            events.add(body);
        }

        @Override
        public void listen(Consumer<String> listener) {
            this.listener = listener;
        }

        private String last(int type) {
            return events.stream().filter(event -> event.startsWith(type + "\n")).reduce((a, b) -> b).orElseThrow();
        }
    }
}
