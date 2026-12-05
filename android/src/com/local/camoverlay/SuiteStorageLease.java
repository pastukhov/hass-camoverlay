package com.local.camoverlay;

import java.util.concurrent.atomic.AtomicReference;

/** Prevents a retired service worker from replacing a successor's persisted state. */
final class SuiteStorageLease implements SuiteState.Persistence {
    private static final Object IO = new Object();
    private static final AtomicReference<SuiteStorageLease> CURRENT = new AtomicReference<>();
    private final SuiteState.Persistence storage;

    SuiteStorageLease(SuiteState.Persistence storage) {
        this.storage = storage;
        CURRENT.set(this);
    }

    void revoke() { CURRENT.compareAndSet(this, null); }

    @Override public String load() {
        synchronized (IO) {
            if (CURRENT.get() != this) throw new IllegalStateException("Retired CamOverlay service");
            return storage.load();
        }
    }

    @Override public boolean save(String document) {
        synchronized (IO) {
            return CURRENT.get() == this && storage.save(document);
        }
    }
}
