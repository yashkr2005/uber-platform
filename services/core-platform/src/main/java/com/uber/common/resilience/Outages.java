package com.uber.common.resilience;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

/** Tells "Postgres or Redis is away, try again later" from an error that will be the same tomorrow. */
public final class Outages {

    private Outages() {
    }

    /** Looks at the causes too: frameworks wrap what they catch. The same list answers a request with 503 (ApiExceptionHandler). */
    public static boolean isOutage(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof RedisConnectionFailureException || t instanceof DataAccessResourceFailureException
                    || t instanceof QueryTimeoutException || t instanceof CannotCreateTransactionException) {
                return true;
            }
        }
        return false;
    }
}
