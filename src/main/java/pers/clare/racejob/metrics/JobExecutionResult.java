package pers.clare.racejob.metrics;

import lombok.Value;
import lombok.experimental.Accessors;

/** The outcome of a handler invocation and of writing its completion to the scheduler store. */
@Value
@Accessors(fluent = true)
public class JobExecutionResult {
    boolean handlerSucceeded;
    CompletionOutcome completionOutcome;

    public enum CompletionOutcome {
        RECORDED,
        WRITE_ERROR,
        CLAIM_LOST,
        NOT_ATTEMPTED
    }
}
