package com.general000.griddeck.core.spi;

/**
 * Cooperative main-thread work unit executed in bounded time slices by {@code CoreScheduler}.
 */
public interface TickSliceJob {

    /**
     * Performs a bounded chunk of work on the server main thread.
     *
     * @param budgetNanos remaining nanosecond budget allocated to this job on the current tick
     * @return {@code true} if the job still has work to continue on subsequent ticks;
     *         {@code false} if the job has completed and should be unscheduled
     */
    boolean runSlice(long budgetNanos);
}
