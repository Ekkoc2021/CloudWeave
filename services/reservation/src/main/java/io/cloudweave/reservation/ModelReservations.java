package io.cloudweave.reservation;

import java.util.UUID;

/** Internal port. Only prepare joins the caller's Seata transaction via the authenticated RPC adapter. */
public interface ModelReservations {
    boolean prepare(String project, UUID run, long tokens);

    boolean ready(String project, UUID run, String xid);

    boolean release(String project, UUID run, String xid);
}
