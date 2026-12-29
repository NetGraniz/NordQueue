package com.nordfjell.nordqueue;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Retain only the current display cycle. No Player or session references. */
final class QueueRenderCache<T> {
    private long version = -1;
    private Object settings;
    private int message;
    private int skipped;
    private ConcurrentMap<UUID, T> values;

    synchronized ConcurrentMap<UUID, T> frame(
            QueueSnapshot snapshot, Object config, int index, int skips) {
        if (values == null
                || version != snapshot.version()
                || settings != config
                || message != index
                || skipped != skips) {
            version = snapshot.version();
            settings = config;
            message = index;
            skipped = skips;
            values = new ConcurrentHashMap<>();
        }
        return values;
    }
}
