package com.prtech.svarog;

import static org.junit.Assert.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.Before;
import org.junit.After;

public class SvSchedulerReloadTest {
    @Before
    public void clearReloadBeforeTest() {
        SvScheduler.setReloadRequested(false);
    }

    @After
    public void clearReloadAfterTest() {
        SvScheduler.setReloadRequested(false);
    }

    @Test
    public void daemonCleanupCancelsPendingJobsAndRejectsNewWork() {
        SvScheduler scheduler = new SvScheduler(1, 1);
        String handle = scheduler.schedule(SvSchedulerTest.dailyExample());
        scheduler.stopAndAwaitTermination();
        assertFalse(scheduler.isScheduled(handle));
        scheduler.stopAndAwaitTermination();
        try {
            scheduler.schedule(SvSchedulerTest.dailyExample());
            fail("Stopped scheduler must not accept new jobs");
        } catch (java.util.concurrent.RejectedExecutionException expected) {
            // Cleanup terminated the executor, including its reload polling task.
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonpositiveThreadCount() {
        new SvScheduler(0, 1);
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonpositiveReloadInterval() {
        new SvScheduler(1, 0);
    }

    @Test
    public void anotherThreadCanRequestReload() throws Exception {
        CountDownLatch reloaded = new CountDownLatch(1);
        try (SvScheduler scheduler = new SvScheduler(1, 1) {
            @Override
            public int reloadFromDb() {
                reloaded.countDown();
                return 0;
            }
        }) {
            assertFalse(SvScheduler.getReloadRequested());
            Thread requester = new Thread(() -> SvScheduler.setReloadRequested(true));
            requester.start();
            requester.join();
            assertTrue("Scheduler must consume the cross-thread request", reloaded.await(5, TimeUnit.SECONDS));
            assertFalse(SvScheduler.getReloadRequested());
        }
    }

    @Test
    public void requestDuringReloadIsPreserved() throws Exception {
        AtomicInteger count = new AtomicInteger();
        CountDownLatch twice = new CountDownLatch(2);
        try (SvScheduler scheduler = new SvScheduler(1, 1) {
            @Override
            public int reloadFromDb() {
                if (count.incrementAndGet() == 1)
                    SvScheduler.setReloadRequested(true);
                twice.countDown();
                return 0;
            }
        }) {
            SvScheduler.setReloadRequested(true);
            assertTrue(twice.await(5, TimeUnit.SECONDS));
            assertEquals(2, count.get());
        }
    }

    @Test
    public void failedReloadIsRetried() throws Exception {
        AtomicInteger count = new AtomicInteger();
        CountDownLatch retried = new CountDownLatch(1);
        try (SvScheduler scheduler = new SvScheduler(1, 1) {
            @Override
            public int reloadFromDb() {
                if (count.incrementAndGet() == 1)
                    throw new IllegalStateException("temporary reload failure");
                retried.countDown();
                return 0;
            }
        }) {
            SvScheduler.setReloadRequested(true);
            assertTrue(retried.await(5, TimeUnit.SECONDS));
            assertEquals(2, count.get());
            assertFalse(SvScheduler.getReloadRequested());
        }
    }
}
