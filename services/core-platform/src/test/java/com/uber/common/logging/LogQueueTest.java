package com.uber.common.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.AppenderBase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(20)
class LogQueueTest {

    /** A console that writes nothing until it is told to: the reader at its other end is slow. */
    private static final class Console extends AppenderBase<ILoggingEvent> {
        final CountDownLatch open = new CountDownLatch(1);
        final CountDownLatch busy = new CountDownLatch(1);
        final List<String> written = new CopyOnWriteArrayList<>();

        @Override
        protected void append(ILoggingEvent event) {
            busy.countDown();
            try {
                open.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            written.add(event.getMDCPropertyMap().get("request_id") + " " + event.getFormattedMessage() + " " + event.getKeyValuePairs());
        }
    }

    private final LoggerContext context = new LoggerContext();
    private final Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
    private final Console console = new Console();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private LogQueue queue(int lines) {
        context.setMDCAdapter(new LogbackMDCAdapter());
        console.setContext(context);
        console.setName("CONSOLE");
        console.start();
        root.addAppender(console);
        return new LogQueue(lines, meters, root);
    }

    private double lost() {
        return meters.get("log.lines.lost").counter().count();
    }

    @Test
    void nobodyWaitsForTheConsoleAndEveryLineIsWrittenWithWhatBelongsToIt() throws Exception {
        LogQueue queue = queue(1000);
        try (var requests = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 300; i++) {
                String id = "r" + i;
                requests.submit(() -> {
                    context.getMDCAdapter().put("request_id", id);
                    root.atInfo().addKeyValue("http_status", 200).log("done");
                });
            }
        }   // ends when all 300 have ended, while the console has not taken a single line
        assertThat(console.written).isEmpty();

        console.open.countDown();
        queue.destroy();   // the app ends: nothing that was said is lost
        assertThat(console.written).containsExactlyInAnyOrderElementsOf(
                IntStream.range(0, 300).mapToObj(i -> "r" + i + " done [http_status=\"200\"]").toList());
        assertThat(lost()).isZero();

        root.info("afterwards");
        assertThat(console.written).last().asString().contains("afterwards");
    }

    @Test
    void whenItIsFullLinesAreCountedAndDroppedAndWarningsStayLongest() throws Exception {
        LogQueue queue = queue(100);
        root.info("the first one");
        console.busy.await();   // the thread that writes takes as many lines as there are at once; now it takes no more
        for (int i = 0; i < 200; i++) {
            root.info("small talk");
        }
        assertThat(lost()).isEqualTo(119);   // 81 found room; the last fifth is for more important lines
        double before = lost();
        for (int i = 0; i < 10; i++) {
            root.warn("important");
        }
        assertThat(lost()).isEqualTo(before);
        for (int i = 0; i < 200; i++) {
            root.warn("important");
        }
        assertThat(lost()).isGreaterThan(before);

        console.open.countDown();
        queue.destroy();
        assertThat(console.written).filteredOn(line -> line.contains("important")).hasSizeGreaterThanOrEqualTo(10);
    }

    @Test
    void withoutRoomEveryLineIsWrittenAtOnce() {
        queue(0);
        console.open.countDown();
        root.info("now");
        assertThat(console.written).hasSize(1);
    }
}
