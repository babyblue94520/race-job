# Race Job

A lightweight and extensible Java scheduling library designed for distributed environments.  
By separating **job definition**, **job management**, and **job execution**, *race-job* ensures that in a multi-instance cluster **each job runs exactly once** using **RDB optimistic locking**.

If you implement `RaceJobEventBus`, the system automatically synchronizes job changes across nodes, enabling a fully **distributed scheduler**.

---

## 📌 Features

- **Cluster-safe job execution** — only one instance runs each job using RDB optimistic locking.
- **Clear separation of job management and execution**.
- **Extendable Event Service** for distributed message sync.
- **Cron scheduling, dependent jobs, dynamic job updates**.
- **Global Kill Switch** (`execution-enabled`) to pause execution engine on specific nodes.
- **No Quartz required** — simpler, safer, and easier to maintain.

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

## 🧩 Requirements

Choose the Race Job version that matches your application's Spring Boot version.

| Spring Boot | Minimum Java version for Race Job | Race Job version |
| --- | --- | --- |
| 2.7.x | 11 | `2.0.2-RELEASE` on Maven Central |
| 3.5.x | 17 | `3.0.0-RELEASE` on Maven Central |
| 4.2.x | 17 | `4.0.0-SNAPSHOT` from this repository |

## 🚀 Quick Start
1. Add Dependency

    The example uses the Race Job development build for Spring Boot 4.2. Run `mvn install` in this repository to install it locally. For Spring Boot 2.7 or 3.5, use the version from the table above.

    ```xml
    
    <dependency>
        <groupId>io.github.babyblue94520</groupId>
        <artifactId>race-job</artifactId>
        <version>4.0.0-SNAPSHOT</version>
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
      execution-enabled: true # If false, the scheduler engine will NOT start
      abort-on-error: true # If true, aborts the task on exception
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
*   **Important**: The `enabled` state cannot be modified through the `add()` method. Use `enable()` or `disable()` instead.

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
### 🔗 Creating Dependent Jobs

Jobs can be triggered after another job finishes.

```java
@EnableRaceJob
public class RaceJobConfig {

    @Autowired
    private RaceJobScheduler scheduler;

    @Override
    public void afterPropertiesSet() throws Exception {
        scheduler.add(RaceJob.builder()
                .group("after-group")
                .name("after-name")
                .dependsKey("key")
                .build());
    }
}
```

### 🌐 Enable Distributed Mode with Event Service

Implementing `RaceJobEventBus` allows job changes to be broadcast across all nodes, enabling full distributed synchronization.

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

A successful handler triggers `COMPLETE` when an event bus is configured. Manual and dependent runs use the same database claim mechanism as scheduled runs.

Example Implementation

**Example**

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

Only the node that acquires the job and invokes its handler updates the handler statistics. A successful handler followed by a failed database write increments both the handler success count and the scheduler's execution error count. Scheduler counters reset on restart. A job's counters reset when the job is removed from the local scheduler.

To export with Micrometer or Prometheus, collect a fresh snapshot from each node. Publish `runningCount` as a gauge, and treat the success and failure counts as cumulative values that can reset. For intervals with completed executions and no counter reset, divide the increase in `totalDurationNanos` by the combined increase in `successCount` and `failureCount` to get the average handler duration in nanoseconds.


## 💾 Database Schema

### MySQL

```sql
CREATE TABLE IF NOT EXISTS `race_job`
(
    `instance`              varchar(100)    NOT NULL DEFAULT '',
    `group`                 varchar(100)    NOT NULL DEFAULT '',
    `name`                  varchar(100)    NOT NULL DEFAULT '',
    `key`                   varchar(100)    NOT NULL DEFAULT '',
    `version`               int             NOT NULL DEFAULT 1,
    `timezone`              varchar(10)     NOT NULL DEFAULT '',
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
