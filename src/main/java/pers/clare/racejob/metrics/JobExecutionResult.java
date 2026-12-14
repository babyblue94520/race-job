package pers.clare.racejob.metrics;

/** The outcome of a handler invocation and of writing its completion to the scheduler store. */
public record JobExecutionResult(boolean handlerSucceeded, CompletionOutcome completionOutcome) {
    public enum CompletionOutcome {
        RECORDED,
        WRITE_ERROR,
        CLAIM_LOST,
        NOT_ATTEMPTED
    }
}
