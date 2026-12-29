# Race Job

A Java scheduling library for Spring Boot services that run on multiple instances. Race Job stores job definitions and execution state in a shared database. Each node registers the handlers it can run and uses a conditional database update to claim an execution.

---

## 📌 Features

- **Job definitions you can update at runtime.** Multiple jobs can share a handler while keeping their own cron, time zone, and parameters. Updates use a version check to protect newer definitions from stale writes.
- **Database-backed execution claims.** The default JDBC store keeps each job's schedule, current claim, and heartbeat in one row. A later eligible attempt can take over an expired claim, and the previous owner can no longer update that run's state.
- **Job dependencies in the definition.** Set `dependsKey` to start a follow-up job after the upstream handler succeeds and its completion is saved.
- **Separate management and execution nodes.** Start management nodes with `race-job.execution-enabled: false` to let them manage jobs while worker nodes run them. An optional `RaceJobEventBus` broadcasts definition changes, manual requests, and completion events.
- **Built-in execution metrics.** Read per-job handler counters and durations alongside scheduler errors. A successful handler followed by a failed completion write is visible in both sets of counters. [Monitoring job execution](#monitoring-job-execution)

### Race Job and Quartz

Both coordinate scheduled executions through a shared database in clustered deployments. Race Job puts cron and dependency settings on the job definition. Quartz separates jobs from triggers, so it fits applications that need multiple triggers per job, calendar exclusions, or configurable policies for missed firings. [Quartz clustering](https://www.quartz-scheduler.org/documentation/quartz-2.4.x/configuration/ConfigJDBCJobStoreClustering.html) · [Quartz triggers and calendars](https://www.quartz-scheduler.org/documentation/quartz-2.3.0/tutorials/tutorial-lesson-04.html) · [Quartz misfire policies](https://www.quartz-scheduler.org/documentation/quartz-2.3.0/tutorials/tutorial-lesson-06.html)

---

## 📘 Architecture Overview

### Scheduled execution

The scheduler periodically loads job definitions from the shared database. Each execution node registers its handlers by job `key`. When a Cron trigger fires, eligible nodes compete for that scheduled run.

```mermaid
flowchart TD
    Trigger("Cron trigger fires") --> Claim{"Did this node claim the run<br/>with the database optimistic lock?"}
    Claim -->|Yes| Run["Run the handler"] --> Finish["Record end time and reset job state"]
    Claim -->|No| Skip["Skip this run on this node"]

    classDef trigger fill:#dbeafe,stroke:#2563eb,color:#172554
    classDef decision fill:#fef3c7,stroke:#b45309,color:#451a03
    classDef action fill:#dcfce7,stroke:#15803d,color:#052e16
    classDef skip fill:#f1f5f9,stroke:#64748b,color:#0f172a
    class Trigger trigger
    class Claim decision
    class Run,Finish action
    class Skip skip
```

The database claim protects scheduler state. Use an idempotency key for handler side effects that must happen only once if execution is attempted again after a failure.

## 🧩 Requirements

Choose the Race Job version that matches your application's Spring Boot version.

| Spring Boot | Minimum Java version for Race Job | Race Job version                 |
| --- | --- |----------------------------------|
| 2.7.x | 11 | `2.1.0-RELEASE` on Maven Central |
| 3.5.x | 17 | `3.1.0-RELEASE` on Maven Central |
| 4.2.x | 17 | `4.1.0-RELEASE` on Maven Central |

## 🚀 Quick Start
1. Add Dependency

    This example uses the release for Spring Boot 4.2. For Spring Boot 2.7 or 3.5, use the version from the table above.

    ```xml
    
    <dependency>
        <groupId>io.github.babyblue94520</groupId>
        <artifactId>race-job</artifactId>
        <version>4.1.0-RELEASE</version>
    </dependency>
    ```

2. Configuration (application.yml)

    ```yaml
    race-job:
      instance: raceJobScheduler
      reload-interval: 60000
      thread-count: 20 # default processors * 2
      lock-query-timeout-seconds: 3 # JDBC timeout for acquiring or reclaiming a lock (0 disables it)
      check-wait-time: 1000 # Wait time to check if a job is being processed
      update-active-interval: 60000 # The running job periodically updates its last active timestamp
      execution-enabled: true # Set to false on management-only nodes
      abort-on-error: true # If true, aborts the task on exception
      shutdown-timeout: 20000 # Maximum time to wait at shutdown for running handlers before interrupting them
    ```

    Applications that define their own JDBC job store can pass the setting to
    `new JdbcRaceJobStoreImpl(dataSource, properties.getLockQueryTimeoutSeconds())`.

3. Enable Race Job

    ```java
    
    @EnableRaceJob
    @Configuration
    public class RaceJobConfig {
    
    }
    ```

---

## 🛠 Job Management

### Create or Update a Job

*   **Create**: If the job (defined by group and name) does not exist, it is inserted into the database.
*   **Update**: If the job exists, it will only be updated if the provided `version` is **greater** than the current version in the database.
*   **Important**: The `enabled` state cannot be modified through the `add()` method. Use `enable()` or `disable()` instead. A disabled job is skipped by its cron schedule and by upstream completions, but `execute()` still runs it.

```java
@Autowired
private RaceJobScheduler scheduler;

// Create a job
scheduler.add(RaceJob.builder()
        .group("group").name("name").key("key")
        .cron("* * * * * ?")
        .version(1)
        .build());

// Update a job (requires version increment)
scheduler.add(RaceJob.builder()
        .group("group").name("name").key("key")
        .version(2)
        .cron("0 0 * * * ?")
        .build());

// Control job status
scheduler.enable(new RaceJobKey("group", "name"));
scheduler.disable(new RaceJobKey("group", "name"));
```


🏃 Register Job Handler

Trigger handler by job key

```java
@Component
public class RaceJobHandlerRegister implements InitializingBean {

  @Autowired
  private RaceJobScheduler scheduler;
  
  @Override
  public void afterPropertiesSet() throws Exception {
      String key = "key";
      scheduler.registerHandler(key, (job) -> {
          // Do something
      });
  }
}
```
Handlers receive a read-only `RaceJobSnapshot`. By default, `getScheduledTime()` returns epoch milliseconds for the planned cron fire time, the manual request time, or the upstream run's start time for a dependent job.

`job.data` accepts only `String` keys and non-null `String` or boxed Java primitive values (`Boolean`, `Byte`, `Short`, `Integer`, `Long`, `Float`, `Double`, `Character`). For example, use `.data(Map.of("currency", "TWD", "limit", 100))`. JSON decoding returns characters as strings and can change numeric wrapper types. Read numbers through `Number`, for example `((Number) job.getData().get("limit")).intValue()`.

Call `scheduler.execute(jobKey, scheduledTime)` to trigger a run immediately with your own epoch-millisecond scheduled time in the snapshot. The scheduler uses the request time to deduplicate manual triggers. In distributed mode, workers need support for this overload's event type to handle these requests.

### 🔗 Creating Dependent Jobs

Set `dependsKey` to the upstream job's handler key. Here `key` refers to the handler from the previous example, and `report` is the handler for the dependent job.

```java
scheduler.registerHandler("report", job -> {
    // Generate the report.
});

scheduler.add(RaceJob.builder()
        .group("billing")
        .name("daily-report")
        .key("report")
        .dependsKey("key")
        .build());
```

Each upstream completion starts the dependent job unless the dependent has already started since that completion. A dependent that is still running when its upstream completes skips that trigger, because the scheduler does not run the same job concurrently. A job that names its own handler key in `dependsKey` does not trigger itself.

### 🌐 Enable Distributed Mode with Event Service

With a shared database, worker nodes coordinate scheduled runs and periodically reload job definitions. Add a `RaceJobEventBus` backed by your messaging system to broadcast job changes, manual execution requests, and completion events across nodes.

### How each node handles events

```mermaid
flowchart LR
    Change("CHANGE") --> Reload["Reload the changed job"]
    Execute("EXECUTE") --> Manual["Try to claim the manually requested run"]
    Complete("COMPLETE") --> Dependents["Find and try to claim dependent jobs"]

    classDef event fill:#dbeafe,stroke:#2563eb,color:#172554
    classDef action fill:#dcfce7,stroke:#15803d,color:#052e16
    class Change,Execute,Complete event
    class Reload,Manual,Dependents action
```

With an event bus, `COMPLETE` is sent after the handler succeeds and the scheduler saves the completion. Manual and dependent runs also claim execution through the database. Event-triggered handlers use the `race-job.thread-count` pool, so a manual request waits while every worker thread is busy.

**Upgrading from 4.1.0 or earlier:** the `COMPLETE` message format has changed, and neither side can read the other's format. Stop every node that shares the event bus, including nodes with `race-job.execution-enabled: false`, before you start the new version. Do the same for a rollback. If your messaging system keeps undelivered messages, discard the old ones while the nodes are stopped. In a mixed cluster the event listener throws and dependent jobs are missed. Nodes without an event bus are not affected.

The in-process example below illustrates the interface. Use a transport shared by the nodes to deliver events across processes.

```java
import java.util.concurrent.CopyOnWriteArrayList;

@Log4j2
@Service
public class RaceJobEventBusImpl implements RaceJobEventBus {

    private static final List<Consumer<String>> listeners = new CopyOnWriteArrayList<>();
    private static final ExecutorService executor = Executors.newFixedThreadPool(1);

    @Override
    public void send(String body) {
        executor.submit(() -> {
            listeners.forEach(consumer -> consumer.accept(body));
        });
    }

    @Override
    public void listen(Consumer<String> listener) {
        listeners.add(listener);
    }
}
```

## Monitoring job execution

Inject `RaceJobScheduler` into your application and call `getMetricsProvider().getStats()` to read a snapshot of the local node. For example, call `report(scheduler)` from a periodic monitoring task. Replace `billing` and `settlement` with your job's group and name. Custom schedulers can override `getMetricsProvider()`, which returns `null` by default.

```java
import pers.clare.racejob.RaceJobScheduler;
import pers.clare.racejob.metrics.JobExecutionStats;
import pers.clare.racejob.metrics.RaceJobMetricsProvider;
import pers.clare.racejob.metrics.RaceJobStats;
import pers.clare.racejob.vo.RaceJobKey;

public class RaceJobMonitor {
    public void report(RaceJobScheduler scheduler) {
        RaceJobMetricsProvider provider = scheduler.getMetricsProvider();
        if (provider == null) {
            return;
        }

        RaceJobStats stats = provider.getStats();
        System.out.printf("scheduler running=%b, execution errors=%d%n",
                stats.isSchedulerRunning(), stats.getExecutionErrorCount());

        JobExecutionStats job = stats.getJobs().get(new RaceJobKey("billing", "settlement"));
        if (job != null) {
            System.out.printf("running=%d, succeeded=%d, failed=%d%n",
                    job.getRunningCount(), job.getSuccessCount(), job.getFailureCount());
        }
    }
}
```

| Field | Meaning |
| --- | --- |
| `schedulerRunning` | Whether the local scheduler executor is running |
| `reloadErrorCount`, `heartbeatErrorCount`, `executionErrorCount` | Cumulative local errors while reloading jobs, updating heartbeats, and processing executions |
| `jobs` | Statistics for locally tracked jobs, keyed by group and name |
| `runningCount`, `successCount`, `failureCount` | Active handlers and cumulative successful and failed handler calls for a job |
| `totalDurationNanos`, `lastCompletedTime`, `lastSuccessTime` | Cumulative handler time in nanoseconds and the latest completion and success timestamps in Unix epoch milliseconds. A timestamp is zero until the corresponding event occurs. |
| `executionCounts` | One count per handler invocation, grouped by handler outcome and completion-write outcome (`RECORDED`, `WRITE_ERROR`, `CLAIM_LOST`, or `NOT_ATTEMPTED`). |

Only the node that acquires the job and invokes its handler updates the handler statistics. A successful handler followed by a failed database write increments both the handler success count and the scheduler's execution error count. Scheduler counters reset on restart. A job's counters reset when the job is removed from the local scheduler.

To export with Micrometer or Prometheus, collect a fresh snapshot from each node. Publish `runningCount` as a gauge, and treat the success and failure counts as cumulative values that can reset. For intervals with completed executions and no counter reset, divide the increase in `totalDurationNanos` by the combined increase in `successCount` and `failureCount` to get the average handler duration in nanoseconds.


## Graceful shutdown

When the application context closes, the scheduler stops claiming jobs and waits for running handlers to finish and record their completion. Spring destroys data sources, messaging clients, and other beans after that, so handlers can use them until they return.

Handlers that are still running after `race-job.shutdown-timeout` are interrupted and get 5 more seconds to stop. Set the timeout to the longest run you want to protect. Spring Boot stops the web server only after this wait, so the platform must allow more than `race-job.shutdown-timeout`, those 5 seconds, and `spring.lifecycle.timeout-per-shutdown-phase` combined before it kills the process, for example with `terminationGracePeriodSeconds` in Kubernetes. A killed process cannot record completion, so other nodes can take over the job only after its heartbeat expires.

Do not close the application context or call `System.exit()` from a handler. Shutdown would wait for that same handler until the timeout expires.

---

## 💾 Database Schema

### MySQL

Tables created by 4.1.0 or earlier have a 10-character `timezone` column, which rejects names such as `Asia/Taipei`. Widen it before you use longer names. The library does not alter existing tables.

```sql
ALTER TABLE `race_job` MODIFY `timezone` varchar(64) NOT NULL DEFAULT '';
```

```sql
CREATE TABLE IF NOT EXISTS `race_job`
(
    `instance`              varchar(100)    NOT NULL DEFAULT '',
    `group`                 varchar(100)    NOT NULL DEFAULT '',
    `name`                  varchar(100)    NOT NULL DEFAULT '',
    `key`                   varchar(100)    NOT NULL DEFAULT '',
    `version`               int             NOT NULL DEFAULT 1,
    `timezone`              varchar(64)     NOT NULL DEFAULT '',
    `description`           varchar(200)    NOT NULL DEFAULT '',
    `cron`                  varchar(200)    NOT NULL DEFAULT '',
    `depends_key`           varchar(100)    NOT NULL DEFAULT '',
    `prev_time`             bigint(13)      NOT NULL DEFAULT 0,
    `next_time`             bigint(13)      NOT NULL DEFAULT 0,
    `enabled`               tinyint(1)      NOT NULL DEFAULT 1,
    `state`                 int(1)          NOT NULL DEFAULT 0,
    `start_time`            bigint(13)      NOT NULL DEFAULT 0,
    `end_time`              bigint(13)      NOT NULL DEFAULT 0,
    `last_active_time`      bigint(13)      NOT NULL DEFAULT 0,
    `data`                  text            NULL,
    PRIMARY KEY (`instance`, `group`, `name`) USING BTREE
) ENGINE = InnoDB ROW_FORMAT = Dynamic;

```
