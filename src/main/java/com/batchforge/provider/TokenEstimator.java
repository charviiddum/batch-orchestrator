package com.batchforge.provider;

/** Cheap token-count heuristic (~4 characters per token for English text). */
public final class TokenEstimator {

    private TokenEstimator() {
    }

    public static int estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 1;
        }
        return Math.max(1, (int) Math.ceil(text.length() / 4.0));
    }
}
