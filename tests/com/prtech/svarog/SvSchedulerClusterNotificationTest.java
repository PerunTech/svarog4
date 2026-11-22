package com.prtech.svarog;

import static org.junit.Assert.*;
import java.nio.ByteBuffer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import com.prtech.svarog_common.DbDataObject;

public class SvSchedulerClusterNotificationTest {
    @Before
    public void resetBefore() {
        SvScheduler.setReloadRequested(false);
    }

    @After
    public void resetAfter() {
        SvScheduler.setReloadRequested(false);
    }

    private static ByteBuffer dirtyMessage(long objectType, boolean includeObject) {
        ByteBuffer message = ByteBuffer.allocate(1 + Long.BYTES + (includeObject ? Long.BYTES : 0));
        message.put(SvCluster.NOTE_DIRTY_OBJECT);
        message.putLong(objectType);
        if (includeObject)
            message.putLong(0L); // Uncached ID: notification handling must not depend on a cached object.
        message.flip();
        return message;
    }

    @Test
    public void localSchedulerObjectCleanupRequestsReload() throws SvException {
        SvWriter.cacheCleanup(new DbDataObject(svCONST.OBJECT_TYPE_SCHEDULER));
        assertTrue(SvScheduler.getReloadRequested());
    }

    @Test
    public void localRepositoryCleanupRequestsReload() throws SvException {
        DbDataObject job = new DbDataObject(svCONST.OBJECT_TYPE_SCHEDULER);
        SvWriter.cacheCleanup(job.getObjectId(), job.getParentId(), job.getObjectType());
        assertTrue(SvScheduler.getReloadRequested());
    }

    @Test
    public void localRunLogCleanupDoesNotRequestReload() throws SvException {
        SvWriter.cacheCleanup(new DbDataObject(svCONST.OBJECT_TYPE_SCHEDULER_LOG));
        assertFalse(SvScheduler.getReloadRequested());
    }

    @Test
    public void schedulerDirtyNotificationRequestsReloadEvenWhenNotCached() throws SvException {
        SvClusterNotifierClient.processMessage(dirtyMessage(svCONST.OBJECT_TYPE_SCHEDULER, true));
        assertTrue(SvScheduler.getReloadRequested());
    }

    @Test
    public void otherObjectTypesDoNotRequestReload() throws SvException {
        SvClusterNotifierClient.processMessage(dirtyMessage(svCONST.OBJECT_TYPE_SCHEDULER_LOG, true));
        assertFalse(SvScheduler.getReloadRequested());
    }

    @Test
    public void emptyNotificationDoesNotRequestReload() throws SvException {
        SvClusterNotifierClient.processMessage(dirtyMessage(svCONST.OBJECT_TYPE_SCHEDULER, false));
        assertFalse(SvScheduler.getReloadRequested());
    }
}
