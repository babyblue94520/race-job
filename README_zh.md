# Race Job (輕量級分散式任務調度框架)

Race Job 是一個專為分散式環境設計的輕量級且可擴展的 Java 任務調度庫。  
透過將 **任務定義 (Job Definition)**、**任務管理 (Job Management)** 與 **任務執行 (Job Execution)** 分離，*race-job* 利用 **關聯式資料庫 (RDB) 的樂觀鎖 (Optimistic Locking)** 確保在多實例集群環境中，**每個任務只會被執行一次**。

如果您實作了 `RaceJobEventBus`，系統會自動在節點間同步任務變更，實現完整的 **全分散式調度器**。

---

## 📌 核心功能

-   **集群安全執行**：利用 RDB 樂觀鎖機制，確保每項任務在集群中僅由一個實例執行。
-   **管理與執行分離**：清晰的職責劃分，易於維護與擴展。
-   **可擴展的時間軸服務**：支援分散式訊息同步 (Event Bus)。
-   **功能豐富**：支援 Cron 表達式、任務依賴鏈 (DependsKey)、動態任務更新。
-   **無須 Quartz**：比 Quartz 更輕量、更安全、更易於維護。

---

## 📘 架構概覽

### 排程觸發後如何執行

排程器會定期從共用資料庫載入任務設定。各執行節點依任務的 `key` 註冊 handler。到了 Cron 排程時間，符合執行條件的節點會競爭這一輪的執行權。

```mermaid
flowchart TD
    Trigger("到達 Cron 排程時間") --> Claim{"本節點是否透過資料庫<br/>樂觀鎖取得執行權？"}
    Claim -->|是| Run["執行 handler"] --> Finish["記錄結束時間並重設任務狀態"]
    Claim -->|否| Skip["本節點略過這一輪"]

    classDef trigger fill:#dbeafe,stroke:#2563eb,color:#172554
    classDef decision fill:#fef3c7,stroke:#b45309,color:#451a03
    classDef action fill:#dcfce7,stroke:#15803d,color:#052e16
    classDef skip fill:#f1f5f9,stroke:#64748b,color:#0f172a
    class Trigger trigger
    class Claim decision
    class Run,Finish action
    class Skip skip
```

---

## 🧩 系統需求

請依應用程式的 Spring Boot 版本選擇 Race Job。

| Spring Boot | Race Job 所需的最低 Java 版本 | Race Job 版本 |
| --- | --- | --- |
| 2.7.x | 11 | Maven Central 的 `2.0.2-RELEASE` |
| 3.5.x | 17 | Maven Central 的 `3.0.0-RELEASE` |
| 4.2.x | 17 | 此儲存庫的 `4.0.0-SNAPSHOT` |

## 🚀 快速上手

### 1. 添加依賴

下方範例使用支援 Spring Boot 4.2 的 Race Job 開發版。先在此專案執行 `mvn install`，即可在本機使用。Spring Boot 2.7 或 3.5 請使用上表對應的版本。

```xml
<dependency>
    <groupId>io.github.babyblue94520</groupId>
    <artifactId>race-job</artifactId>
    <version>4.0.0-SNAPSHOT</version>
</dependency>
```

### 2. 環境配置 (application.yml)

```yaml
race-job:
  instance: raceJobScheduler     # 實例名稱
  reload-interval: 60000         # 資料庫同步週期
  thread-count: 20               # 任務執行緒池大小
  lock-query-timeout-seconds: 3   # 搶鎖及回收逾期鎖的 JDBC SQL 逾時，0 表示停用
  check-wait-time: 1000          # 任務搶佔後的等待確認時間
  update-active-interval: 60000  # 執行中任務的活性檢索頻率
  execution-enabled: true        # 是否開啟任務執行引擎 (全域開關)
  abort-on-error: true           # 發生異常時是否自動移除 Handler
```

自行建立 JDBC job store 時，可用 `new JdbcRaceJobStoreImpl(dataSource, properties.getLockQueryTimeoutSeconds())` 套用設定。

### 3. 啟用 Race Job

```java
@EnableRaceJob
@Configuration
public class RaceJobConfig {
}
```

---

## 🛠 任務管理

### 建立與更新任務

*   **建立 (Create)**：若任務不存在則建立；若已存在且版本號相同，則不執行任何動作。
*   **更新 (Update)**：必須增加 `version` (版本號) 才會觸發資料庫更新。
*   **注意**：`enabled` 狀態無法透過 `add()` 方法修改，請使用 `enable()` / `disable()` 方法。

```java
@Autowired
private RaceJobScheduler scheduler;

// 建立任務
scheduler.add(RaceJob.builder()
        .group("group1").name("job1").key("job-key-1")
        .cron("0/5 * * * * ?")
        .version(1)
        .build());

// 更新任務 (需增加 version)
scheduler.add(RaceJob.builder()
        .group("group1").name("job1").key("job-key-1")
        .version(2)
        .cron("0/10 * * * * ?")
        .build());

// 控制開關
scheduler.enable(new RaceJobKey("group1", "job1"));
scheduler.disable(new RaceJobKey("group1", "job1"));
```

### 註冊處理器 (Handler)

```java
scheduler.registerHandler("job-key-1", (job) -> {
    System.out.println("正在執行任務: " + job.getName());
});
```

### 任務依賴 (Workflow)

任務可以在另一個任務完成後被觸發：

```java
scheduler.add(RaceJob.builder()
        .group("group1")
        .name("dependent-job")
        .dependsKey("job-key-1") // 當 job-key-1 完成後觸發
        .build());
```

---

## 🌐 分散式模式 (Event Service)

實作 `RaceJobEventBus` 可以讓任務變更即時廣播到所有節點。

### 各節點收到事件後的動作

```mermaid
flowchart LR
    Change("CHANGE") --> Reload["重新載入異動的任務"]
    Execute("EXECUTE") --> Manual["競爭手動指定任務的執行權"]
    Complete("COMPLETE") --> Dependents["找出依賴任務並競爭執行權"]

    classDef event fill:#dbeafe,stroke:#2563eb,color:#172554
    classDef action fill:#dcfce7,stroke:#15803d,color:#052e16
    class Change,Execute,Complete event
    class Reload,Manual,Dependents action
```

有設定事件匯流排時，handler 成功執行後會發送 `COMPLETE`。手動觸發與依賴任務都沿用相同的資料庫執行權競爭機制。

---

## 取得任務運作統計

注入 `RaceJobScheduler` 後，透過 `getMetricsProvider().getStats()` 讀取本節點的統計快照。例如，可從定期監控任務呼叫 `report(scheduler)`，並將 `billing` 和 `settlement` 換成實際的任務群組與名稱。自訂 scheduler 可覆寫 `getMetricsProvider()` 提供統計，預設回傳 `null`。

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

| 資料 | 說明 |
| --- | --- |
| `schedulerRunning` | 本機排程 executor 是否正在運作 |
| `reloadErrorCount`、`heartbeatErrorCount`、`executionErrorCount` | 本機重新載入、心跳更新及執行流程錯誤的累計次數 |
| `jobs` | 依任務的 `group` 和 `name` 提供目前本機追蹤的任務統計 |
| 每個任務的 `runningCount`、`successCount`、`failureCount` | 正在執行的 handler 數，以及 handler 成功、失敗的累計次數 |
| 每個任務的 `totalDurationNanos`、`lastCompletedTime`、`lastSuccessTime` | handler 的累計耗時（奈秒）、最近完成及最近成功時間（Unix epoch 毫秒，尚未發生時為 0） |

只有取得執行權並實際呼叫 handler 的節點會累計該次執行。若 handler 成功但資料庫寫回失敗，handler 成功次數和執行流程錯誤次數都會增加。任務從本機排程器移除後，其統計也會移除。統計保存在記憶體中，重啟後重新累計。

匯出到 Micrometer 或 Prometheus 時，請從每個節點定期讀取最新快照。`runningCount` 可當作即時值（gauge），成功與失敗次數則是可能歸零的累計值。若取樣期間有任務完成且計數器未歸零，可用 `totalDurationNanos` 的增量除以 `successCount` 和 `failureCount` 的增量總和，得到以奈秒計的平均 handler 耗時。

---

## 💾 資料庫結構 (MySQL)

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
