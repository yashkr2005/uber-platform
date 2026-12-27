package com.uber.common.web;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.Executors;

/**
 * The client for calls to servers outside: CAPTCHA check, messages, payments, maps.
 *
 * <p>HTTP/1.1 on purpose. With HTTP/2 all calls share one connection, and Java's client does
 * not give it up when a call on it times out. So when a router on the way forgets the
 * connection, every later call waits for an answer that cannot come, for minutes: nobody
 * could sign up, although the CAPTCHA service was fine. With HTTP/1.1 only the call that was
 * under way is lost, and the next one opens a new connection.
 *
 * <p>Never follows a redirect: our keys must not follow one to another server.
 */
public final class OutgoingHttp {

    private OutgoingHttp() {
    }

    public static HttpClient client(Duration connectTimeout) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
    }

    /**
     * What to write into the log: the name of the innermost error, which says whether the name
     * was not found, the connection refused or the answer late. Only the name: a message can
     * repeat the request, and with it our key.
     */
    public static String causeOf(Throwable e) {
        Throwable cause = e;
        for (int depth = 0; cause.getCause() != null && depth < 10; depth++) {
            cause = cause.getCause();
        }
        return cause.getClass().getSimpleName();
    }
}
