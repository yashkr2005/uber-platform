package com.uber.common.resilience;

import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.transaction.CannotCreateTransactionException;

import java.util.regex.Pattern;

/** Tells "Postgres or Redis is away, try again later" from an error that will be the same tomorrow. */
public final class Outages {

    private Outages() {
    }

    /** Looks at the causes too: frameworks wrap what they catch. The same list answers a request with 503 (ApiExceptionHandler). */
    public static boolean isOutage(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof RedisConnectionFailureException || t instanceof DataAccessResourceFailureException
                    || t instanceof QueryTimeoutException || t instanceof CannotCreateTransactionException
                    // Two requests wait for each other, or one for a lock that is held too long. The next try finds it free.
                    || t instanceof PessimisticLockingFailureException
                    || isConnectionLost(t)
                    || t instanceof RedisCommandExecutionException redis && redis.getMessage() != null && NOT_NOW.matcher(redis.getMessage()).find()) {
                return true;
            }
        }
        return false;
    }

    /** The connection to Redis was closed while a command was on its way. Spring makes the same exception of it as of a mistake in a script. */
    public static boolean isConnectionLost(Throwable e) {
        Throwable t = e instanceof RedisSystemException && e.getCause() != null ? e.getCause() : e;
        return t.getClass() == RedisException.class && t.getMessage() != null && CLOSED.matcher(t.getMessage()).find();
    }

    private static final Pattern CLOSED = Pattern.compile("(?i)connection\\b.*\\bclosed|not connected");
    /** What a Redis says that is there and cannot work: its memory is full, it reads its data, it is a copy or has lost its master. */
    private static final Pattern NOT_NOW = Pattern.compile("\\b(OOM|LOADING|READONLY|MASTERDOWN|CLUSTERDOWN|MISCONF|TRYAGAIN)\\b");
}
