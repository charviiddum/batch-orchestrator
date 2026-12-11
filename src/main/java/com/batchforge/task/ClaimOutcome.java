package com.batchforge.task;

import java.util.UUID;

public sealed interface ClaimOutcome {

    /** Nothing eligible (or a budget race was lost); the worker should back off briefly. */
    record None() implements ClaimOutcome {
    }

    /** Task completed from the result cache inside the claim transaction; no provider call needed. */
    record CacheHit(UUID taskId) implements ClaimOutcome {
    }

    /** Task leased to this worker with budget reserved; the caller must execute and complete it. */
    record Claimed(ClaimedTask task) implements ClaimOutcome {
    }

    None NONE = new None();
}
