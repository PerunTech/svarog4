package com.prtech.svarog;

import static org.junit.Assert.*;

import java.util.Calendar;
import java.util.Arrays;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import org.joda.time.DateTime;
import org.junit.Test;
import com.prtech.svarog_common.DbDataArray;
import com.prtech.svarog_common.DbDataObject;

/** Scheduler tests and daily examples using the configuration loaded by SvCore. */
public class SvSchedulerTest {
    @Test
    public void persistedJobExecutesAfterReloadAndWritesExecutionLog() throws Exception {
        SvExecManagerTest.TestExecutor testExecutor = new SvExecManagerTest()
                .new TestExecutor("SCHEDULER_TEST_EXEC");
        Object[] previousServices = SvExecManager.osgiServices;
        Object[] services = previousServices == null ? new Object[1]
                : Arrays.copyOf(previousServices, previousServices.length + 1);
        services[services.length - 1] = testExecutor;
        DbDataObject job = dailyExample();
        job.setVal("NAME", "SCHEDULER_TEST_" + Long.toHexString(System.nanoTime()));
        job.setVal("EXECUTOR_KEY", SvExecManager.getKey(testExecutor.getCategory(), testExecutor.getName()));
        job.setVal("SCHEDULE_TYPE", "ONCE");
        SvScheduler scheduler = new SvScheduler(1, 60);
        boolean committed = false;
        try {
            SvExecManager.setOSGIServices(services);
            try (SvExecManager manager = new SvExecManager(); SvWriter writer = new SvWriter()) {
                manager.initOSGIExecutors();
                job.setVal("START_DATE", DateTime.now().plusSeconds(5));
                writer.saveObject(job, false);
                writer.dbCommit();
                committed = true;
            }
            String taskId = String.valueOf(job.getObjectId());
            assertFalse("Job must be loaded from the database before it can run", scheduler.isScheduled(taskId));
            assertTrue("Reload must load the committed scheduler record", scheduler.reloadFromDb() > 0);
            assertTrue("Persisted job must be scheduled after reload", scheduler.isScheduled(taskId));

            DateTime scheduledTime = (DateTime) job.getVal("START_DATE");
            Thread.sleep(Math.max(1L, scheduledTime.getMillis() - System.currentTimeMillis() + 1000L));
            // Allow a bounded grace period for the worker's separate log transaction.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            DbDataArray logs;
            do {
                try (SvReader reader = new SvReader()) {
                    logs = reader.getObjectsByParentId(job.getObjectId(),
                            svCONST.OBJECT_TYPE_SCHEDULER_LOG, null, 0, 0);
                }
                if (logs.size() > 0 || System.nanoTime() >= deadline)
                    break;
                Thread.sleep(100);
            } while (true);

            assertEquals("One-shot scheduler must persist exactly one execution", 1, logs.size());
            DbDataObject executionLog = logs.get(0);
            assertEquals(job.getObjectId(), executionLog.getParentId());
            assertEquals("Executor failed: " + executionLog.getVal("EXECUTION_ERROR"),
                    Boolean.TRUE, executionLog.getVal(Sv.IS_SUCCESSFUL));
            assertEquals(testExecutor.getName(), executionLog.getVal("RESULT"));
            assertEquals(scheduledTime.getMillis(),
                    ((DateTime) executionLog.getVal("SCHEDULED_TIME")).getMillis());
            DateTime start = (DateTime) executionLog.getVal("EXECUTION_START");
            DateTime end = (DateTime) executionLog.getVal("EXECUTION_END");
            assertNotNull(start);
            assertNotNull(end);
            assertFalse("Executor must not run before its scheduled time", start.isBefore(scheduledTime));
            assertFalse(end.isBefore(start));
            assertNull(executionLog.getVal("EXECUTION_ERROR"));
            assertNull(executionLog.getVal("STACK_TRACE"));
        } finally {
            scheduler.stopAndAwaitTermination();
            SvExecManager.setOSGIServices(previousServices);
            if (committed) {
                try (SvWriter writer = new SvWriter()) {
                    writer.deleteObjectsByParent(job, svCONST.OBJECT_TYPE_SCHEDULER_LOG, false);
                    writer.deleteObject(job, false);
                    writer.dbCommit();
                }
            }
        }
    }

    /**
     * Example: registered executor example.daily runs at 09:00 in Skopje.
     * Replace the future START_DATE with the desired first date, then either
     * persist via SvWriter.saveObject(job) and call scheduler.loadFromDb(),
     * or call scheduler.schedule(job) directly. Keep the scheduler alive for
     * the application lifetime and close it at application shutdown.
     * The executor must already be registered with Svarog.
     */
    public static DbDataObject dailyExample() {
        DbDataObject job = new DbDataObject(svCONST.OBJECT_TYPE_SCHEDULER);
        job.setVal("NAME", "DAILY_EXAMPLE");
        job.setVal("ENABLED", true);
        job.setVal("EXECUTOR_KEY", "example.daily");
        job.setVal("PARAMS", "{\"report\":\"daily\"}");
        job.setVal("SCHEDULE_TYPE", "DAILY");
        job.setVal("START_DATE", DateTime.parse("2099-01-01T09:00:00+01:00"));
        job.setVal("TIME_ZONE", "Europe/Skopje");
        job.setVal("MISFIRE_POLICY", "SKIP");
        return job;
    }

    private static DbDataObject field(Long objectType, String name) {
        DbDataArray fields = SvCore.getFields(objectType);
        assertNotNull("SvCore must have loaded fields for object type " + objectType, fields);
        for (DbDataObject field : fields.getItems())
            if (name.equals(field.getVal("FIELD_NAME")))
                return field;
        fail("Missing configured field: " + name);
        return null;
    }

    @Test
    public void dailyExampleMatchesRequiredSchemaFields() throws SvException {
        try (SvReader svr = new SvReader()) {
            DbDataObject table = SvCore.getDbt(svCONST.OBJECT_TYPE_SCHEDULER);
            assertEquals(Boolean.TRUE, table.getVal("IS_CONFIG_TABLE"));
            assertEquals("NAME", table.getVal("CONFIG_UNQ_ID"));
            assertEquals(Boolean.TRUE, field(table.getObjectId(), "NAME").getVal("IS_UNIQUE"));
            DbDataObject example = dailyExample();
            assertEquals(Long.valueOf(0L), example.getObjectId());
            DbDataArray fields = SvCore.getFields(table.getObjectId());
            assertNotNull("Scheduler field configuration must be loaded", fields);
            for (DbDataObject field : fields.getItems()) {
                if (Boolean.FALSE.equals(field.getVal("IS_NULL"))
                        && !Boolean.TRUE.equals(field.getVal("IS_PRIMARY_KEY")))
                    assertNotNull("Example must supply " + field.getVal("FIELD_NAME"),
                            example.getVal(field.getVal("FIELD_NAME").toString()));
            }
            assertEquals("TIMESTAMP", field(table.getObjectId(), "START_DATE").getVal("FIELD_TYPE").toString());
            assertEquals(Boolean.FALSE, field(table.getObjectId(), "EXECUTOR_KEY").getVal("IS_NULL"));
        }
    }

    @Test
    public void executionHistoryBelongsToSchedulerAndIsNotConfiguration() throws SvException {
        try (SvReader svr = new SvReader()) {
            DbDataObject scheduler = SvCore.getDbt(svCONST.OBJECT_TYPE_SCHEDULER);
            DbDataObject log = SvCore.getDbt(svCONST.OBJECT_TYPE_SCHEDULER_LOG);
            assertEquals(scheduler.getObjectId(), log.getParentId());
            assertEquals(Boolean.FALSE, log.getVal("IS_CONFIG_TABLE"));
            assertNotEquals(scheduler.getObjectId(), log.getObjectId());
            assertEquals(Boolean.FALSE, field(log.getObjectId(), "SCHEDULED_TIME").getVal("IS_NULL"));
            assertEquals(Boolean.TRUE, field(log.getObjectId(), "EXECUTION_END").getVal("IS_NULL"));
        }
    }

    @Test
    public void dailyJobCanBeScheduledAndCancelledWithoutDatabase() {
        try (SvScheduler scheduler = new SvScheduler(1, 1)) {
            String id = scheduler.schedule(dailyExample());
            assertTrue(scheduler.isScheduled(id));
            assertTrue(scheduler.cancel(id));
            assertFalse(scheduler.isScheduled(id));
        }
    }

    @Test
    public void unsavedJobsHaveDistinctTaskHandlesWithoutAssigningObjectIds() {
        DbDataObject first = dailyExample();
        DbDataObject second = dailyExample();
        second.setVal("NAME", "SECOND_DAILY_EXAMPLE");
        try (SvScheduler scheduler = new SvScheduler(1, 1)) {
            String firstHandle = scheduler.schedule(first);
            String secondHandle = scheduler.schedule(second);
            assertNotEquals(firstHandle, secondHandle);
            assertTrue(scheduler.isScheduled(firstHandle));
            assertTrue(scheduler.isScheduled(secondHandle));
            assertEquals(Long.valueOf(0L), first.getObjectId());
            assertEquals(Long.valueOf(0L), second.getObjectId());
            scheduler.cancelAll();
        }
    }

    @Test
    public void expiredDailyJobIsNotScheduled() {
        DbDataObject job = dailyExample();
        job.setVal("START_DATE", DateTime.parse("2020-01-01T09:00:00+01:00"));
        job.setVal("END_DATE", DateTime.parse("2020-01-02T09:00:00+01:00"));
        try (SvScheduler scheduler = new SvScheduler(1, 1)) {
            assertFalse(scheduler.isScheduled(scheduler.schedule(job)));
        }
    }

    @Test
    public void dailyRecurrenceKeepsNineAmAcrossDaylightSavingChange() {
        Calendar first = Calendar.getInstance(TimeZone.getTimeZone("Europe/Skopje"));
        first.clear();
        first.set(2027, Calendar.MARCH, 27, 9, 0, 0);
        Calendar next = SvScheduler.nextCalendarRun(first, Calendar.DAY_OF_MONTH, 1,
                first.getTimeInMillis());
        assertEquals(28, next.get(Calendar.DAY_OF_MONTH));
        assertEquals(9, next.get(Calendar.HOUR_OF_DAY));
        assertEquals(23 * 60 * 60 * 1000L, next.getTimeInMillis() - first.getTimeInMillis());
        assertEquals(27, first.get(Calendar.DAY_OF_MONTH));
    }

    @Test(expected = IllegalArgumentException.class)
    public void unsupportedModeFailsInsteadOfRunningAtWrongTime() {
        DbDataObject job = dailyExample();
        job.setVal("SCHEDULE_TYPE", "CRON");
        job.setVal("CRON_EXPRESSION", "0 9 * * *");
        try (SvScheduler scheduler = new SvScheduler(1, 1)) {
            scheduler.schedule(job);
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void executorKeyIsRequired() {
        DbDataObject job = dailyExample();
        job.setVal("EXECUTOR_KEY", null);
        try (SvScheduler scheduler = new SvScheduler(1, 1)) {
            scheduler.schedule(job);
        }
    }
}
