package com.piksy.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

/** Studio and the Quick editor must never process at the same time. */
public class ProcessingGateTest {
    private final Object quick = new Object();

    @After public void release() {
        ProcessingGate.releaseQuick(quick);
        ProcessingGate.releaseStudio();
    }

    @Test public void quickEditorWaitsForStudio() {
        ProcessingGate.reserveStudio();
        assertFalse(ProcessingGate.reserveQuick(quick));
        ProcessingGate.releaseStudio();
        assertTrue(ProcessingGate.reserveQuick(quick));
    }

    @Test public void studioWaitsForQuickEditor() {
        assertTrue(ProcessingGate.reserveQuick(quick));
        assertThrows(IllegalStateException.class, ProcessingGate::reserveStudio);
        assertFalse(ProcessingGate.studioBusy());
    }

    @Test public void onlyTheOwnerReleasesTheQuickEditor() {
        assertTrue(ProcessingGate.reserveQuick(quick));
        assertTrue(ProcessingGate.reserveQuick(quick));          // re-entrant for its owner
        assertFalse(ProcessingGate.reserveQuick(new Object()));
        ProcessingGate.releaseQuick(new Object());
        assertFalse(ProcessingGate.reserveQuick(new Object()));
    }
}
