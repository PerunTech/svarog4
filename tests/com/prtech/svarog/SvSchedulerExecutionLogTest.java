package com.prtech.svarog;

import static org.junit.Assert.*;
import org.joda.time.DateTime;
import org.junit.Test;
import com.prtech.svarog_common.DbDataObject;

/** Tests the execution wrapper without replacing SvCore table configuration. */
public class SvSchedulerExecutionLogTest {
    private static class RecordingScheduler extends SvScheduler {
        RecordingScheduler() {
            super(1, 1);
        }

        DbDataObject saved;
        RuntimeException executionFailure;
        RuntimeException persistenceFailure;
        boolean executed;

        @Override
        protected Object executeConfiguredTask(DbDataObject config) {
            executed = true;
            assertNull("Log must be saved after execution", saved);
            if (executionFailure != null)
                throw executionFailure;
            return "completed";
        }

        @Override
        protected void saveExecutionLog(DbDataObject log) {
            assertTrue(executed);
            saved = log;
            if (persistenceFailure != null)
                throw persistenceFailure;
        }
    }

    @Test
    public void successfulExecutionSavesTimingAndResult() throws SvException {
        try (RecordingScheduler scheduler = new RecordingScheduler()) {
            DbDataObject job = SvSchedulerTest.dailyExample();
            DateTime scheduled = DateTime.now();
            DateTime before = DateTime.now();
            scheduler.executeWithLog(job, scheduled);
            DbDataObject log = scheduler.saved;
            assertEquals(Long.valueOf(svCONST.OBJECT_TYPE_SCHEDULER_LOG), log.getObjectType());
            assertEquals(job.getObjectId(), log.getParentId());
            assertEquals(Long.valueOf(0L), log.getObjectId());
            assertEquals(scheduled, log.getVal("SCHEDULED_TIME"));
            assertEquals(Boolean.TRUE, log.getVal(Sv.IS_SUCCESSFUL));
            assertEquals("completed", log.getVal("RESULT"));
            DateTime start = (DateTime) log.getVal("EXECUTION_START");
            DateTime end = (DateTime) log.getVal("EXECUTION_END");
            assertFalse(start.isBefore(before));
            assertFalse(end.isBefore(start));
            assertNull(log.getVal("STACK_TRACE"));
        }
    }

    @Test
    public void failedExecutionSavesExceptionCausesAndStackTrace() throws SvException {
        try (RecordingScheduler scheduler = new RecordingScheduler()) {
            scheduler.executionFailure = new IllegalStateException("executor failed",
                    new IllegalArgumentException("original cause"));
            try {
                scheduler.executeWithLog(SvSchedulerTest.dailyExample(), DateTime.now());
                fail("Executor failure must propagate");
            } catch (IllegalStateException failure) {
                assertSame(scheduler.executionFailure, failure);
            }
            assertEquals(Boolean.FALSE, scheduler.saved.getVal(Sv.IS_SUCCESSFUL));
            assertTrue(scheduler.saved.getVal("EXECUTION_ERROR").toString().contains("executor failed"));
            String trace = scheduler.saved.getVal("STACK_TRACE").toString();
            assertTrue(trace.contains("Caused by: java.lang.IllegalArgumentException: original cause"));
            assertTrue(trace.contains("SvSchedulerExecutionLogTest"));
            assertNotNull(scheduler.saved.getVal("EXECUTION_END"));
        }
    }

    @Test
    public void persistenceFailureDoesNotReplaceExecutorFailure() throws SvException {
        try (RecordingScheduler scheduler = new RecordingScheduler()) {
            scheduler.executionFailure = new IllegalStateException("executor failure");
            scheduler.persistenceFailure = new IllegalArgumentException("log write failure");
            try {
                scheduler.executeWithLog(SvSchedulerTest.dailyExample(), DateTime.now());
                fail("Executor failure must propagate");
            } catch (IllegalStateException failure) {
                assertSame(scheduler.executionFailure, failure);
            }
            assertNotNull(scheduler.saved.getVal("STACK_TRACE"));
        }
    }
}
