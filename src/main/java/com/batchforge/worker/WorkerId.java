package com.batchforge.worker;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.UUID;

import org.springframework.stereotype.Component;

/**
 * Identity of this application instance. A fresh random suffix per process start means a restarted
 * instance never reuses the lease_owner of its previous incarnation.
 */
@Component
public class WorkerId {

    private final String instanceId;

    public WorkerId() {
        this.instanceId = hostname() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public String instanceId() {
        return instanceId;
    }

    public String forSlot(int slot) {
        return instanceId + "-w" + slot;
    }

    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown-host";
        }
    }
}
