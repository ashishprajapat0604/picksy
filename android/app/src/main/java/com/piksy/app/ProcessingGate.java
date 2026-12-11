package com.piksy.app;

final class ProcessingGate {
    private static Object quickOwner;
    private static boolean studio;

    private ProcessingGate() {
    }

    static synchronized void reserveStudio() {
        if (quickOwner != null) {
            throw new IllegalStateException("Finish the Quick editor export before starting Studio.");
        }
        studio = true;
    }

    static synchronized void releaseStudio() {
        studio = false;
    }

    static synchronized boolean studioBusy() {
        return studio;
    }

    static synchronized boolean reserveQuick(Object owner) {
        if (!studio && (quickOwner == null || quickOwner == owner)) {
            quickOwner = owner;
            return true;
        }
        return false;
    }

    static synchronized void releaseQuick(Object owner) {
        if (quickOwner == owner) {
            quickOwner = null;
        }
    }
}
