package com.superagent.api.worker;

import java.time.Instant;

/**
 * A Worker as the platform's admins see it. {@code state}: ONLINE, LOST, DRAINING or REVOKED; {@code online}: connected
 * now; {@code running}: its processes as of its last heartbeat; {@code info}: what it last said about its machine (JSON);
 * {@code load}: its machine's load in its last heartbeat (null when not connected, or from before Workers sent it).
 * {@code company}, {@code owner}: whose computer a personal one is (the company's id, the employee's name); null for the
 * platform's.
 */
public record WorkerDto(String id, String kind, String name, String state, boolean online, String isolation, int capacity,
                        int running, String version, String info, Instant lastSeenAt, Instant createdAt, Load load,
                        String company, String owner) {

    /**
     * {@code cpu}: the share in use, 0 to 1; the rest in bytes (disk: where its workspaces are). Each null if unknown.
     * {@code idle}: an employee's own computer not in use now (null: it can't tell, or isn't anyone's own).
     */
    public record Load(Double cpu, Long memoryFree, Long memoryTotal, Long diskFree, Long diskTotal, Boolean idle) {
    }
}
