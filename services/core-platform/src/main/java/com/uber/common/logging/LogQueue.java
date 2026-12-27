package com.uber.common.logging;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Nobody waits for a log line to be written: it goes into a queue, and one thread writes it.
 *
 * <p>Without this, every request writes its line to the console itself, one after the other,
 * through a single lock. With hundreds of requests at a time, each waited for all those before it.
 * In a load test 268 threads stood in that line, some for more than two minutes, although their
 * answers were long finished, until the memory was full and Java ended.
 *
 * <p>If the queue fills up all the same, lines are lost, first those below WARN. That is counted
 * (alert LogLinesLost). A ride must not have to wait because the log is slow.
 */
@Component
public class LogQueue extends AsyncAppender implements DisposableBean {

    private final Counter lost;
    private final Logger root;
    private final Appender<ILoggingEvent> console;

    /** @param lines room in the queue; 0: every line is written at once (tests that read the output) */
    @Autowired
    LogQueue(@Value("${uber.log-queue}") int lines, MeterRegistry meters) {
        this(lines, meters, ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(Logger.ROOT_LOGGER_NAME));
    }

    LogQueue(int lines, MeterRegistry meters, Logger root) {
        this.lost = Counter.builder("log.lines.lost").description("Log lines dropped because the queue was full").register(meters);
        this.root = root;
        this.console = root.getAppender("CONSOLE");   // as Spring Boot has set it up
        if (lines == 0 || console == null) {
            return;
        }
        setContext(root.getLoggerContext());
        setName("QUEUE");
        setQueueSize(lines);
        setNeverBlock(true);
        setMaxFlushTime(5_000);   // when the app ends, the last lines are still written
        addAppender(console);
        start();
        root.addAppender(this);
        root.detachAppender(console);
    }

    @Override
    protected void append(ILoggingEvent event) {
        int room = getRemainingCapacity();
        if (room == 0 || room < getDiscardingThreshold() && isDiscardable(event)) {
            lost.increment();
        } else {
            super.append(event);
        }
    }

    @Override
    public void destroy() {
        if (isStarted()) {
            root.addAppender(console);   // what is said from now on goes there directly
            root.detachAppender(this);
            stop();                      // writes what is still in the queue, and then closes the console, too
            console.start();
        }
    }
}
