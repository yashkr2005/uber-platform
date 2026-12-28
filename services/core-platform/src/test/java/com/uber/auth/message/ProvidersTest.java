package com.uber.auth.message;

import com.sun.net.httpserver.HttpServer;
import com.uber.auth.AuthProperties;
import com.uber.auth.message.MessageProperties.Smtp;
import com.uber.auth.message.MessageProperties.Telegram;
import com.uber.support.AuthPropertiesFixture;
import com.uber.support.TestKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Which providers a configuration gives, what stops the start, and what a failing provider says. */
class ProvidersTest {

    private static final String BOT = "123456:not-a-real-bot-token";
    private static final Smtp BREVO = new Smtp("brevo", "smtp.example", 465, true, true, "login", "key");
    private static final Smtp BREVO_WITHOUT_KEY = new Smtp("brevo", "smtp.example", 465, true, true, "", "");
    private static final Smtp MAILPIT = new Smtp("mailpit", "localhost", 1025, false, false, null, null);
    private static final AuthProperties PRODUCTION = AuthPropertiesFixture.withIntegrations(TestKeys.generate(), "s", false);
    private static final AuthProperties DEVELOPMENT = AuthPropertiesFixture.withIntegrations(TestKeys.generate(), "s", true);

    private static MessageProperties config(List<String> sms, String botToken, Smtp... email) {
        return new MessageProperties(Duration.ofMillis(500), "Uber <no-reply@uber-platform.test>", sms,
                new Telegram(URI.create("https://api.telegram.org"), botToken, "42"), List.of(email));
    }

    private static List<String> names(List<Provider> providers) {
        return providers.stream().map(Provider::name).toList();
    }

    @Test
    void theOrderIsTheOneInTheSettingsAndWhoHasNoKeyIsLeftOut() {
        Providers all = new Providers(config(List.of("telegram", "dev-outbox"), BOT, BREVO, MAILPIT), DEVELOPMENT, null);
        assertThat(names(all.sms())).containsExactly("telegram", "dev-outbox");
        assertThat(names(all.email())).containsExactly("brevo", "mailpit");

        Providers withoutKeys = new Providers(config(List.of("telegram", "dev-outbox"), " ", BREVO_WITHOUT_KEY, MAILPIT), DEVELOPMENT, null);
        assertThat(names(withoutKeys.sms())).containsExactly("dev-outbox");
        assertThat(names(withoutKeys.email())).containsExactly("mailpit");
    }

    /** A test would wait here for a code that is in somebody's chat, and a real mail service would lose its trust in us. */
    @Test
    void peopleWhoAreMadeUpGetNothingFromARealService() {
        Providers all = new Providers(config(List.of("telegram", "dev-outbox"), BOT, BREVO, MAILPIT), DEVELOPMENT, null);
        assertThat(names(all.smsTo("+916000123456"))).containsExactly("dev-outbox");
        for (String address : List.of("audit-1@example.com", "a@mail.example.org", "ops@uber-platform.test", "A@EXAMPLE.COM", "x@y.invalid")) {
            assertThat(names(all.emailTo(address))).as(address).containsExactly("mailpit");
        }

        assertThat(names(all.smsTo("+919876543210"))).as("somebody real").containsExactly("telegram", "dev-outbox");
        for (String address : List.of("asha@gmail.com", "a@myexample.com", "a@example.com.in", "test@latest.in")) {
            assertThat(names(all.emailTo(address))).as(address).containsExactly("brevo", "mailpit");
        }

        Providers production = new Providers(List.of(), List.of(new SmtpEmail(BREVO, "a@b.example", Duration.ofMillis(500))));
        assertThat(names(production.emailTo("a@example.com"))).as("without a stand-in there is no other way").containsExactly("brevo");
    }

    /** Everything would look fine, and the codes of real people would go into a test chat, or readable over the network. */
    @Test
    void whatIsForDevelopmentStopsTheStartInProduction() {
        assertThatThrownBy(() -> new Providers(config(List.of("telegram"), BOT, BREVO), PRODUCTION, null)).hasMessageContaining("telegram")
                .hasMessageContaining("development only").message().doesNotContain(BOT);
        assertThatThrownBy(() -> new Providers(config(List.of("dev-outbox"), "", BREVO), PRODUCTION, null)).hasMessageContaining("dev-outbox");
        assertThatThrownBy(() -> new Providers(config(List.of("telegram", "dev-outbox"), BOT, MAILPIT), PRODUCTION, null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new Providers(config(List.of("dev-outbox"), "", BREVO_WITHOUT_KEY), DEVELOPMENT, null))
                .as("nobody would get a mail").hasMessageContaining("No provider in uber.messages.email");
        assertThatThrownBy(() -> new Providers(config(List.of("carrier-pigeon"), "", BREVO), DEVELOPMENT, null)).hasMessageContaining("carrier-pigeon");
    }

    @Test
    void settingsDoNotPrintTheirSecrets() {
        assertThat(config(List.of("telegram"), BOT, BREVO).toString()).doesNotContain(BOT, "login", "key");
    }

    // --- Telegram ---------------------------------------------------------------------

    @Test
    void telegramGetsTheTextWithAMaskedNumber() throws Exception {
        List<String> seen = new ArrayList<>();
        try (Bot bot = new Bot(200, 0, seen)) {
            bot.provider().send("+919876543210", "ignored", "123456 is your code");
        }
        assertThat(seen).hasSize(1);
        assertThat(seen.getFirst()).startsWith("POST /bot" + BOT + "/sendMessage ").contains("\"chat_id\":\"42\"", "To +91••••••3210: 123456 is your code")
                .doesNotContain("9876543210");
    }

    /** The token is in the URL, and the messages of HTTP libraries like to repeat URLs. */
    @Test
    void noFailureOfTelegramGivesItsTokenAway() throws Exception {
        for (int status : new int[]{400, 401, 429, 500}) {
            try (Bot bot = new Bot(status, 0, new ArrayList<>())) {
                assertThatThrownBy(() -> bot.provider().send("+919876543210", "", "x")).isInstanceOf(Provider.Failed.class)
                        .hasMessage("HTTP " + status).hasNoCause();
            }
        }
        try (Bot slow = new Bot(200, 1_500, new ArrayList<>())) {
            long started = System.nanoTime();
            assertThatThrownBy(() -> slow.provider().send("+919876543210", "", "x")).isInstanceOf(Provider.Failed.class).hasNoCause()
                    .message().doesNotContain(BOT, "http");
            assertThat(Duration.ofNanos(System.nanoTime() - started)).as("a limit of 500 ms").isLessThan(Duration.ofMillis(1_400));
        }
        Provider nobody = new TelegramSms(new Telegram(URI.create("http://127.0.0.1:1"), BOT, "42"), Duration.ofMillis(500));
        assertThatThrownBy(() -> nobody.send("+919876543210", "", "x")).isInstanceOf(Provider.Failed.class).hasNoCause().message().doesNotContain(BOT, "http");
    }

    // --- mail servers -------------------------------------------------------------------

    /** By default the library waits for ever. */
    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)   // without a limit, it would wait for ever, and so would the build
    void aMailServerThatSaysNothingIsGivenUp() throws Exception {
        try (ServerSocket silent = new ServerSocket(0)) {
            Provider mail = new SmtpEmail(new Smtp("silent", "127.0.0.1", silent.getLocalPort(), false, false, null, null), "a@b.example", Duration.ofMillis(500));
            long started = System.nanoTime();
            assertThatThrownBy(() -> mail.send("asha@example.com", "s", "t")).isInstanceOf(Provider.Failed.class).hasNoCause()
                    .message().doesNotContain("asha", "127.0.0.1");
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
        }
    }

    /** A server without encryption where encryption is asked for: no mail, rather than a readable one. */
    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)   // without a limit, it would wait for ever, and so would the build
    void aServerThatDoesNotEncryptGetsNothing() throws Exception {
        AtomicInteger readable = new AtomicInteger();
        try (ServerSocket plain = new ServerSocket(0)) {
            Thread.startVirtualThread(() -> {
                try (var phone = plain.accept()) {
                    phone.getOutputStream().write("220 hello\r\n".getBytes(StandardCharsets.US_ASCII));
                    String first = new String(phone.getInputStream().readNBytes(5), StandardCharsets.US_ASCII);
                    if (first.startsWith("EHLO") || first.startsWith("HELO")) {
                        readable.incrementAndGet();
                    }
                } catch (Exception ignored) {
                    // the client hung up
                }
            });
            Provider mail = new SmtpEmail(new Smtp("plain", "127.0.0.1", plain.getLocalPort(), true, true, "login", "key"), "a@b.example", Duration.ofMillis(500));
            assertThatThrownBy(() -> mail.send("asha@example.com", "s", "t")).isInstanceOf(Provider.Failed.class);
        }
        assertThat(readable).as("times it started to talk without encryption").hasValue(0);
    }

    /** Stands in for api.telegram.org. */
    private record Bot(HttpServer server) implements AutoCloseable {

        Bot(int status, int millis, List<String> seen) throws Exception {
            this(HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0));
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/", exchange -> {
                seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                        + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                try {
                    Thread.sleep(millis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
            });
            server.start();
        }

        Provider provider() {
            return new TelegramSms(new Telegram(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), BOT, "42"), Duration.ofMillis(500));
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
