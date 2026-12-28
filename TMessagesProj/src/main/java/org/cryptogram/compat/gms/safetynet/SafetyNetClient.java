package org.cryptogram.compat.gms.safetynet;

import org.cryptogram.compat.gms.tasks.Task;

/** Stub — SafetyNet removed in FOSS builds. */
public class SafetyNetClient {
    public Task<SafetyNetResponse> attest(byte[] nonce, String apiKey) {
        return new Task<SafetyNetResponse>() {};
    }
}
