/*******************************************************************************
 * Copyright (c) Perun Technologies.
 *******************************************************************************/
package com.prtech.svarog;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import java.time.ZoneId;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.Logger;
import org.joda.time.DateTime;

import com.google.gson.Gson;
import com.prtech.svarog_common.DbDataArray;
import com.prtech.svarog_common.DbDataObject;

/**
 * Calendar based scheduler for Svarog.
 *
 * Configured jobs invoke ISvExecutor through SvExecManager.
 *
 * Recurrence uses {@link Calendar#add(int, int)} rather than fixed-rate
 * scheduling so calendar semantics (for example 02:30 every day) are preserved.
 */
public class SvScheduler implements AutoCloseable {

    private static final Logger log4j = SvConf.getLogger(SvScheduler.class);
    private static final Gson gson = new Gson();
    private static final String LOCK_PREFIX = "SV_SCHEDULER_";

    private static final AtomicBoolean reloadRequested = new AtomicBoolean(false);
    private final ScheduledExecutorService executor;
    private final Map<String, ScheduledFuture<?>> scheduledTasks = new ConcurrentHashMap<String, ScheduledFuture<?>>();

    /** Read scheduler pool size and reload polling interval from system parameters. */
    public SvScheduler() throws SvException {
        this(SvParameter.getSysParam(Sv.SCHEDULER_THREAD_COUNT, Sv.DEFAULT_SCHEDULER_THREAD_COUNT),
                SvParameter.getSysParam(Sv.SCHEDULER_RELOAD_INTERVAL_SECONDS,
                        Sv.DEFAULT_SCHEDULER_RELOAD_INTERVAL_SECONDS));
    }

    /** Override pool size while retaining the configured reload polling interval. */
    public SvScheduler(int threadCount) throws SvException {
        this(threadCount, SvParameter.getSysParam(Sv.SCHEDULER_RELOAD_INTERVAL_SECONDS,
                Sv.DEFAULT_SCHEDULER_RELOAD_INTERVAL_SECONDS));
    }

    /** Explicit settings for embedded callers and database-independent execution tests. */
    public SvScheduler(int threadCount, int reloadIntervalSeconds) {
        if (threadCount <= 0)
            throw new IllegalArgumentException("threadCount must be greater than zero");
        if (reloadIntervalSeconds <= 0)
            throw new IllegalArgumentException("reloadIntervalSeconds must be greater than zero");
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(threadCount);
        pool.setRemoveOnCancelPolicy(true);
        pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        this.executor = pool;
        executor.scheduleWithFixedDelay(this::processReloadRequest,
                reloadIntervalSeconds, reloadIntervalSeconds, TimeUnit.SECONDS);
    }

    /** Whether a job-configuration reload is pending (not an in-progress indicator). */
    public static boolean getReloadRequested() {
        return reloadRequested.get();
    }

    /** Request or clear a pending reload from any thread in this JVM. Requests are coalesced. */
    public static void setReloadRequested(boolean requested) {
        reloadRequested.set(requested);
    }

    private void processReloadRequest() {
        if (!reloadRequested.getAndSet(false))
            return;
        try {
            reloadFromDb();
        } catch (Exception failure) {
            // Keep the request pending so transient database failures are retried.
            reloadRequested.set(true);
            log4j.error("Failed reloading scheduler configuration; will retry", failure);
        }
    }

    /** Load all enabled scheduler definitions from the Svarog database. */
    public int loadFromDb() throws SvException {
        int loaded = 0;
        try (SvReader svr = new SvReader()) {
            DbDataArray schedules = svr.getObjects(null, svCONST.OBJECT_TYPE_SCHEDULER, null, 0, 0);
            if (schedules == null || schedules.getItems() == null)
                return 0;

            for (DbDataObject schedule : schedules.getItems()) {
                if (isEnabled(schedule)) {
                    schedule(schedule);
                    loaded++;
                }
            }
        }
        return loaded;
    }

    /** Cancel all currently loaded jobs and reload the scheduler table. */
    public int reloadFromDb() throws SvException {
        cancelAll();
        return loadFromDb();
    }

    /** Schedule one database configuration object. */
    public String schedule(DbDataObject config) {
        validate(config);

        // Unsaved configurations have no repository identity. Use their unique
        // configuration name as a task handle without assigning an object ID.
        Long objectId = config.getObjectId();
        final String taskId = objectId != null && objectId > 0
                ? String.valueOf(objectId) : "NAME:" + stringVal(config, "NAME");
        Calendar firstRun = toCalendar(config.getVal("START_DATE"));
        firstRun.setTimeZone(TimeZone.getTimeZone(ZoneId.of(stringVal(config, "TIME_ZONE"))));
        Integer calendarField = getInteger(config.getVal("CALENDAR_FIELD"));
        Integer calendarAmount = getInteger(config.getVal("CALENDAR_AMOUNT"));

        String type = stringVal(config, "SCHEDULE_TYPE");
        if ("DAILY".equals(type)) {
            calendarField = Calendar.DAY_OF_MONTH;
            calendarAmount = 1;
        } else if (!"ONCE".equals(type) && !"CALENDAR".equals(type)) {
            throw new IllegalArgumentException("Schedule type not yet implemented: " + type);
        }
        Recurrence recurrence = null;
        if (!"ONCE".equals(type)) {
            if (calendarField == null || calendarAmount == null || calendarAmount <= 0)
                throw new IllegalArgumentException("Calendar recurrence requires a field and positive amount");
            if (calendarField != Calendar.MINUTE && calendarField != Calendar.HOUR_OF_DAY
                    && calendarField != Calendar.DAY_OF_MONTH && calendarField != Calendar.WEEK_OF_YEAR
                    && calendarField != Calendar.MONTH && calendarField != Calendar.YEAR)
                throw new IllegalArgumentException("Unsupported calendar field: " + calendarField);
            recurrence = new Recurrence(calendarField, calendarAmount);
        }

        ScheduledFuture<?> old = scheduledTasks.remove(taskId);
        if (old != null)
            old.cancel(false);

        scheduleInternal(taskId, firstRun, config, recurrence);
        return taskId;
    }

    private void scheduleInternal(final String taskId, Calendar requestedTime, final DbDataObject config,
            final Recurrence recurrence) {

        Calendar executionTime = (Calendar) requestedTime.clone();
        long now = System.currentTimeMillis();

        if (recurrence != null) {
            executionTime = nextCalendarRun(executionTime, recurrence.calendarField, recurrence.amount, now);
        }

        if (config.getVal("END_DATE") != null
                && executionTime.getTimeInMillis() > toCalendar(config.getVal("END_DATE")).getTimeInMillis())
            return;

        long delay = executionTime.getTimeInMillis() - now;
        if (delay < 0)
            delay = 0;

        final Calendar scheduledTime = executionTime;
        ScheduledFuture<?> future = executor.schedule(new Runnable() {
            @Override
            public void run() {
                executeTask(taskId, scheduledTime, config, recurrence);
            }
        }, delay, TimeUnit.MILLISECONDS);

        scheduledTasks.put(taskId, future);
    }

    /** Advance calendar occurrences while preserving the configured local time. */
    static Calendar nextCalendarRun(Calendar first, int field, int amount, long now) {
        Calendar next = (Calendar) first.clone();
        while (next.getTimeInMillis() <= now)
            next.add(field, amount);
        return next;
    }

    private void executeTask(String taskId, Calendar executionTime, DbDataObject config, Recurrence recurrence) {
        int distributedLock = 0;
        boolean clusterActive = SvCluster.getIsActive().get();
        try {
            // In cluster mode only the coordinator executes schedules. Worker nodes keep
            // the same schedules loaded, so a promoted coordinator can continue them.
            if (clusterActive && !SvCluster.isCoordinator()) {
                log4j.debug("Scheduler task {} skipped on non-coordinator node", taskId);
                return;
            }

            // Extra guard against execution overlap during coordinator transitions.
            if (clusterActive) {
                distributedLock = SvLock.getDistributedLock(LOCK_PREFIX + taskId);
                if (distributedLock == 0) {
                    log4j.debug("Scheduler task {} skipped because another cluster node owns the lock", taskId);
                    return;
                }
            }

            executeWithLog(config, new DateTime(executionTime.getTimeInMillis()));

        } catch (Exception e) {
            log4j.error("Error executing scheduler task {} ({})", taskId, config.getVal("NAME"), e);
        } finally {
            if (clusterActive && distributedLock != 0) {
                try {
                    SvLock.releaseDistributedLock(distributedLock);
                } catch (SvException e) {
                    log4j.error("Error releasing distributed scheduler lock for task " + taskId, e);
                }
            }

            scheduledTasks.remove(taskId);
            if (recurrence != null && !executor.isShutdown()) {
                Calendar next = (Calendar) executionTime.clone();
                next.add(recurrence.calendarField, recurrence.amount);
                scheduleInternal(taskId, next, config, recurrence);
            }
        }
    }

    /** Record only actual execution attempts, after the coordinator/lock checks. */
    void executeWithLog(DbDataObject config, DateTime scheduledTime) throws SvException {
        DbDataObject runLog = new DbDataObject(svCONST.OBJECT_TYPE_SCHEDULER_LOG);
        runLog.setParentId(config.getObjectId());
        runLog.setVal("SCHEDULED_TIME", scheduledTime);
        DbDataObject node = SvCluster.getCurrentNodeInfo();
        if (node != null)
            runLog.setVal("EXECUTION_NODE", String.valueOf(node.getObjectId()));
        runLog.setVal("EXECUTION_START", DateTime.now());
        runLog.setVal(Sv.IS_SUCCESSFUL, false);
        try {
            Object result = executeConfiguredTask(config);
            if (result != null) {
                String text = String.valueOf(result);
                runLog.setVal("RESULT", text.length() > 1000 ? text.substring(0, 1000) : text);
            }
            runLog.setVal(Sv.IS_SUCCESSFUL, true);
        } catch (Exception | Error failure) {
            runLog.setVal("EXECUTION_ERROR", failure.toString());
            StringWriter trace = new StringWriter();
            failure.printStackTrace(new PrintWriter(trace));
            runLog.setVal("STACK_TRACE", trace.toString());
            throw failure;
        } finally {
            runLog.setVal("EXECUTION_END", DateTime.now());
            try {
                saveExecutionLog(runLog);
            } catch (Exception logFailure) {
                // A failed audit write must not mask the original executor exception.
                log4j.error("Failed saving scheduler execution log for " + config.getVal("NAME"), logFailure);
            }
        }
    }

    /** Execute through SvExecManager so executor version/date lookup stays centralised. */
    protected Object executeConfiguredTask(DbDataObject config) throws SvException {
        String executorKey = stringVal(config, "EXECUTOR_KEY");
        Map<String, Object> params = parseParams(config.getVal("PARAMS"));
        try (SvExecManager sem = new SvExecManager()) {
            return sem.execute(executorKey, params, new DateTime());
        }
    }

    /** Use a separate transaction so executor rollback cannot discard its run log. */
    protected void saveExecutionLog(DbDataObject runLog) throws SvException {
        try (SvWriter writer = new SvWriter()) {
            writer.isInternal = true;
            writer.saveObject(runLog, false);
            writer.dbCommit();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseParams(Object paramsJson) {
        if (paramsJson == null || paramsJson.toString().trim().isEmpty())
            return Collections.emptyMap();
        Map<String, Object> params = gson.fromJson(paramsJson.toString(), HashMap.class);
        return params != null ? params : Collections.<String, Object>emptyMap();
    }

    private void validate(DbDataObject config) {
        Objects.requireNonNull(config, "config");
        required(config, "NAME");
        required(config, "EXECUTOR_KEY");
        required(config, "SCHEDULE_TYPE");
        required(config, "TIME_ZONE");
        if (config.getVal("START_DATE") == null)
            throw new IllegalArgumentException("START_DATE is required");
        String policy = stringVal(config, "MISFIRE_POLICY");
        if (!"SKIP".equals(policy))
            throw new IllegalArgumentException("Only SKIP misfire policy is currently implemented");
        if (config.getVal("RANDOM_DELAY_SECONDS") != null
                && getInteger(config.getVal("RANDOM_DELAY_SECONDS")) != 0)
            throw new IllegalArgumentException("Random delay is not yet implemented");
    }

    private static boolean isEnabled(DbDataObject config) {
        Object value = config.getVal("ENABLED");
        if (value instanceof Boolean)
            return ((Boolean) value).booleanValue();
        return value != null && Boolean.parseBoolean(value.toString());
    }

    private static void required(DbDataObject config, String field) {
        Object value = config.getVal(field);
        if (value == null || value.toString().trim().isEmpty())
            throw new IllegalArgumentException(field + " is required");
    }

    private static String stringVal(DbDataObject config, String field) {
        Object value = config.getVal(field);
        return value != null ? value.toString().trim() : null;
    }

    private static Integer getInteger(Object value) {
        if (value == null)
            return null;
        if (value instanceof Number)
            return Integer.valueOf(((Number) value).intValue());
        return Integer.valueOf(value.toString());
    }

    private static Calendar toCalendar(Object value) {
        Calendar cal = Calendar.getInstance();
        if (value instanceof DateTime) {
            cal.setTimeInMillis(((DateTime) value).getMillis());
        } else if (value instanceof Date) {
            cal.setTime((Date) value);
        } else if (value instanceof Calendar) {
            cal.setTimeInMillis(((Calendar) value).getTimeInMillis());
        } else {
            throw new IllegalArgumentException("Unsupported START_DATE value: " + value);
        }
        return cal;
    }

    public boolean cancel(String taskId) {
        ScheduledFuture<?> future = scheduledTasks.remove(taskId);
        return future != null && future.cancel(false);
    }

    public boolean isScheduled(String taskId) {
        ScheduledFuture<?> future = scheduledTasks.get(taskId);
        return future != null && !future.isDone() && !future.isCancelled();
    }

    public void cancelAll() {
        for (ScheduledFuture<?> future : scheduledTasks.values())
            future.cancel(false);
        scheduledTasks.clear();
    }

    public void shutdown() {
        executor.shutdown();
    }

    /** Cancel pending work and allow active executors up to 30 seconds to finish and log. */
    void stopAndAwaitTermination() {
        executor.shutdown();
        cancelAll();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                log4j.warn("Scheduler tasks did not finish within 30 seconds; interrupting them");
                executor.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public void shutdownNow() {
        executor.shutdownNow();
        scheduledTasks.clear();
    }

    @Override
    public void close() {
        shutdown();
    }

    private static class Recurrence {
        final int calendarField;
        final int amount;

        Recurrence(int calendarField, int amount) {
            this.calendarField = calendarField;
            this.amount = amount;
        }
    }
}
