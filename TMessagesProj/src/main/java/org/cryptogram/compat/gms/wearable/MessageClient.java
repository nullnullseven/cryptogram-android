package org.cryptogram.compat.gms.wearable;

import org.cryptogram.compat.gms.tasks.Task;

/** Stub MessageClient — GMS Wearable removed in FOSS builds. */
public class MessageClient {

    public Task<Integer> sendMessage(String nodeId, String path, byte[] data) {
        return new Task<Integer>() { };
    }
}
