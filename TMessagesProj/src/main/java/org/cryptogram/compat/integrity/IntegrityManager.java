package org.cryptogram.compat.integrity;

import org.cryptogram.compat.gms.tasks.Task;

/** Stub — Play Integrity removed in FOSS builds. */
public class IntegrityManager {
    public Task<IntegrityTokenResponse> requestIntegrityToken(IntegrityTokenRequest request) {
        return new Task<IntegrityTokenResponse>() {};
    }
}
