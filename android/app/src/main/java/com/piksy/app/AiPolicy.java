package com.piksy.app;

final class AiPolicy {
    AiPolicy() {
    }

    static boolean retryable(int status) {
        return status == 408 || status == 429 || (status >= 500 && status <= 599);
    }

    static long delay(int attempt, String retryAfter) {
        long fallback = Math.min(8000L, 1000 << Math.min(3, Math.max(0, attempt)));
        if (retryAfter == null) {
            return fallback;
        }
        try {
            long seconds = Long.parseLong(retryAfter.trim());
            return seconds >= 0 ? Math.max(fallback, Math.min(30L, seconds) * 1000) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
