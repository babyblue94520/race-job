package pers.clare.racejob.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.SimpleApplicationEventMulticaster;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.test.util.ReflectionTestUtils;
import pers.clare.racejob.RaceJobProperties;
import pers.clare.racejob.constant.RaceJobState;
import pers.clare.racejob.vo.RaceJob;
import pers.clare.racejob.vo.RaceJobStatus;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Closes a Spring context while a handler is running. */
@Timeout(30)
class RaceJobShutdownTest {
    private final RaceJobProperties properties = new RaceJobProperties();
    private final RaceJob job = RaceJob.builder().group("billing").name("close").key("close").build();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final AtomicReference<String> outcome = new AtomicReference<>("not finished");
    private EmbeddedDatabase database;
    private JdbcRaceJobStoreImpl store;
    private AnnotationConfigApplicationContext context;
    private RaceJobSchedulerImpl scheduler;

    /** Stands in for a DataSource or service that only the handler uses, so the scheduler does not depend on it. */
    static class BusinessResource implements DisposableBean, ApplicationListener<ContextClosedEvent> {
        private volatile boolean closed;

        /** Spring's task executors stop accepting work this early. */
        @Override
        public void onApplicationEvent(ContextClosedEvent event) {
            if (event.getApplicationContext().getParent() == null) closed = true;
        }

        @Override
        public void destroy() {
            closed = true;
        }
    }

    @BeforeEach
    void setUp() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("schema/race-job/h2.sql").build();
        store = new JdbcRaceJobStoreImpl(database);
        properties.setReloadInterval(Duration.ofHours(1));
        startContext(new SimpleApplicationEventMulticaster());
    }

    private void startContext(SimpleApplicationEventMulticaster multicaster) {
        context = new AnnotationConfigApplicationContext();
        context.registerBean(AbstractApplicationContext.APPLICATION_EVENT_MULTICASTER_BEAN_NAME,
                SimpleApplicationEventMulticaster.class, () -> multicaster);
        context.registerBean(BusinessResource.class);
        context.registerBean(RaceJobSchedulerImpl.class, () -> new RaceJobSchedulerImpl(properties, store));
        context.refresh();
        scheduler = context.getBean(RaceJobSchedulerImpl.class);
    }

    @AfterEach
    void tearDown() {
        context.close();
        database.shutdown();
    }

    @Test
    void aRunningHandlerKeepsItsResourcesUntilItFinishes() throws Exception {
        properties.setUpdateActiveInterval(Duration.ofMillis(200));
        startOnPool(1500);
        long closing = System.currentTimeMillis();

        context.close();

        assertEquals("completed", outcome.get());
        assertEquals(RaceJobState.WAITING, status().getState());
        assertTrue(status().getLastActiveTime() > closing + 500, "heartbeats must continue while waiting");
    }

    @Test
    void waitsEvenWhenTheApplicationDispatchesEventsAsynchronously() throws Exception {
        context.close();
        var multicaster = new SimpleApplicationEventMulticaster();
        multicaster.setTaskExecutor(new SimpleAsyncTaskExecutor());
        startContext(multicaster);
        startOnPool(1000);

        context.close();

        assertEquals("completed", outcome.get());
        assertEquals(RaceJobState.WAITING, status().getState());
    }

    @Test
    void interruptsAHandlerThatExceedsTheTimeout() throws Exception {
        properties.setShutdownTimeout(Duration.ofMillis(300));
        startOnPool(20_000);

        assertTimeout(Duration.ofSeconds(3), context::close);

        assertEquals("interrupted", outcome.get());
        assertEquals(RaceJobState.WAITING, status().getState());
    }

    @Test
    void waitsForAHandlerRunningOnTheCallersThread() throws Exception {
        scheduler.run();
        scheduler.add(job);
        register(1000);
        var caller = new Thread(() -> scheduler.execute(job.toKey()));
        caller.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        context.close();

        assertEquals("completed", outcome.get());
        caller.join();
    }

    @Test
    void doesNotWaitForFutureOccurrences() {
        scheduler.run();
        scheduler.registerHandler("close", ignored -> {});
        scheduler.add(job.toBuilder().cron("0 0 0 1 1 ?").build());

        assertTimeout(Duration.ofSeconds(2), context::close);
    }

    @Test
    void doesNotStartThreadsWhenTheContextIsAlreadyClosed() {
        context.close();

        scheduler.run();

        assertNull(ReflectionTestUtils.getField(scheduler, "executor"));
        assertNull(ReflectionTestUtils.getField(scheduler, "heartbeatExecutor"));
    }

    @Test
    void closingAChildContextKeepsTheSchedulerRunning() {
        scheduler.run();
        var child = new GenericApplicationContext(context);
        child.refresh();
        child.close();

        assertTrue(scheduler.getMetricsProvider().getStats().isSchedulerRunning());
    }

    private void startOnPool(long duration) throws InterruptedException {
        scheduler.run();
        register(duration);
        scheduler.add(job.toBuilder().cron("* * * * * ?").build());
        assertTrue(entered.await(5, TimeUnit.SECONDS));
    }

    private void register(long duration) {
        var resource = context.getBean(BusinessResource.class);
        scheduler.registerHandler("close", ignored -> {
            entered.countDown();
            try {
                Thread.sleep(duration);
                outcome.set(resource.closed ? "resource closed" : "completed");
            } catch (InterruptedException e) {
                outcome.set(resource.closed ? "interrupted, resource closed" : "interrupted");
                throw e;
            }
        });
    }

    private RaceJobStatus status() {
        return store.getStatus(properties.getInstance(), job.toKey());
    }
}
