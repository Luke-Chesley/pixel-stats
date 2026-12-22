package com.pixelstats.app;

interface IShellService {
    /**
     * Executes a fixed read-only DiagnosticCommand ID inside the Shizuku shell (uid 2000) process.
     * Output is truncated to maxBytes to stay within Binder transaction & Android 17 heap limits.
     */
    String runDiagnostic(int diagnosticId, int maxBytes) = 1;

    /**
     * Returns the UID of the service process (expected 2000 for shell or 0 for root).
     */
    int getUid() = 2;

    /**
     * Cleanly terminates the user service process when unbound.
     */
    void destroy() = 16777114;
}
