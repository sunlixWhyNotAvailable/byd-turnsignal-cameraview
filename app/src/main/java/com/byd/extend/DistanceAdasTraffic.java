package com.byd.extend;

/** Cumulative for one 8001 connection and logging revision. Callbacks never write a log per packet. */
final class DistanceAdasTraffic {
    enum Counter {
        DROP_PAUSED, DROP_INACTIVE, DROP_GENERATION, DROP_REPLACED,
        DROP_CLEARED, DROP_UNSUBSCRIBED, DROP_STALE, DROP_CALLBACK, DROP_DECODE, PROCESSED
    }
    private static final Counter[] FIELDS = Counter.values();
    private final long[] counts = new long[FIELDS.length];
    private long received, live, paused;
    final long connection, revision;

    DistanceAdasTraffic(long connection) {
        this.connection = connection;
        revision = DiagnosticLogPolicy.revision();
    }

    synchronized void count(Counter counter) { counts[counter.ordinal()]++; }
    synchronized void received(DistanceAdasSource.Demand demand) {
        received++;
        if (demand == DistanceAdasSource.Demand.LIVE) live++;
        else if (demand == DistanceAdasSource.Demand.PAUSED) paused++;
    }
    void discarded(boolean replaced) { count(replaced ? Counter.DROP_REPLACED : Counter.DROP_CLEARED); }

    synchronized Object[] snapshot(long generation, DistanceAdasSource.Demand demand, String status, boolean subscribed, String reason) {
        // At stop a callback can still be copying its payload. Never wait for it on the distance handler.
        long inFlight = received;
        for (long finished : counts) inFlight -= finished;
        Object[] header = {"connection",connection,"generation",generation,"demand",demand.name(),
                "status",status,"subscribed",subscribed,"reason",reason,"logging_revision",revision,
                "received",received,"live",live,"paused",paused,"in_flight",inFlight};
        Object[] result = java.util.Arrays.copyOf(header,header.length+2*FIELDS.length);
        int i = header.length;
        for (Counter field : FIELDS) {
            result[i++] = field.name().toLowerCase(java.util.Locale.ROOT);
            result[i++] = counts[field.ordinal()];
        }
        return result;
    }
}
