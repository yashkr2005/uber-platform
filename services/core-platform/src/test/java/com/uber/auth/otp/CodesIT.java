package com.uber.auth.otp;

import com.uber.auth.AuthProperties;
import com.uber.auth.crypto.EmailAddresses;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.crypto.PiiCipher;
import com.uber.auth.message.Message;
import com.uber.auth.message.MessageQueue;
import com.uber.auth.otp.Codes.Purpose;
import com.uber.auth.otp.Codes.Subject;
import com.uber.common.web.ApiException;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.Road;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Account;
import com.uber.support.TestApi.Answer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.connection.DataType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static com.uber.support.TestApi.newPhone;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Codes for a phone number and an e-mail address, from the request to the inbox and back. */
@ExtendWith(OutputCaptureExtension.class)
class CodesIT extends IntegrationTest {

    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Autowired
    ConsumerFactory<String, String> consumers;
    @Autowired
    PhoneNumbers phones;
    @Autowired
    EmailAddresses emails;
    @Autowired
    PiiCipher cipher;
    @Autowired
    JsonMapper json;
    @Autowired
    AuthProperties properties;
    @Autowired
    Codes codes;
    @Value("${local.server.port}")
    int port;

    private TestApi api;

    @BeforeEach
    void setUp() {
        api = new TestApi(port, redis);
    }

    private static String newMailbox() {
        return "it-" + UUID.randomUUID() + "@example.com";
    }

    private Answer request(Map<String, String> addresses) {
        return api.post("/api/v1/auth/otp/request", null, addresses);
    }

    private String verified(String kind, String address, String code) {
        Answer answer = api.post("/api/v1/auth/otp/verify", null, Map.of(kind, address, "code", code));
        assertThat(answer.status()).as(answer.text()).isEqualTo(200);
        return answer.body().path("verificationToken").asString();
    }

    private static Map<String, String> person(String phone, String phoneToken, String email, String emailToken) {
        return Map.of("phone", phone, "email", email, "fullName", "Asha Rao", "password", TestApi.PASSWORD, "cityId", "BLR",
                "verificationToken", phoneToken, "emailVerificationToken", emailToken);
    }

    /** As if so much time had passed since the last message. */
    private void later(String codeKey, Duration time) {
        long at = Long.parseLong((String) redis.opsForHash().get(codeKey, "sent_at"));
        redis.opsForHash().put(codeKey, "sent_at", String.valueOf(at - time.toMillis()));
        redis.expire(codeKey, Duration.ofMillis(redis.getExpire(codeKey, java.util.concurrent.TimeUnit.MILLISECONDS) - time.toMillis()));
    }

    // --- Two channels ----------------------------------------------------------------

    @Test
    void oneRequestSendsACodeToThePhoneAndAnotherToTheMailbox() {
        String phone = newPhone();
        String mailbox = newMailbox();
        Answer asked = request(Map.of("phone", phone, "email", "  " + mailbox.toUpperCase()));
        assertThat(asked.status()).as(asked.text()).isEqualTo(202);
        assertThat(asked.body().path("phone").toString()).isEqualTo("{\"expiresIn\":300,\"resendAfter\":30}");
        assertThat(asked.body().path("email").path("expiresIn").asInt()).isEqualTo(300);

        String smsCode = api.smsCode(phone);
        var mail = MAILPIT.mailTo(mailbox);
        assertThat(mail.subject()).as("a locked phone shows the subject to everybody").isEqualTo("Your verification code").doesNotContainPattern("\\d");
        assertThat(mail.text()).matches("\\d{6} is your verification code\\. It expires in 5 minutes\\. Never share it\\.");

        String phoneToken = verified("phone", phone, smsCode);
        String emailToken = verified("email", mailbox, mail.text().substring(0, 6));
        Answer created = api.post("/api/v1/auth/register", null, person(phone, phoneToken, mailbox, emailToken));
        assertThat(created.status()).as(created.text()).isEqualTo(201);
        Answer me = api.get("/api/v1/me", created.body().path("accessToken").asString());
        assertThat(me.body().path("email").asString()).isEqualTo("i•••@example.com");
        assertThat(me.body().path("phone").asString()).endsWith(phone.substring(9)).doesNotContain(phone.substring(3, 9));
    }

    /**
     * With one code for both, somebody could register a stranger's phone number: the code from their
     * own mailbox would "prove" it.
     */
    @Test
    void aCodeProvesOnlyTheAddressItWasSentTo() {
        String phone = newPhone();
        String mailbox = newMailbox();
        String code;
        do {   // once in a million both are the same
            redis.delete(redis.keys("otp:*"));
            redis.delete("dev:sms:" + phone);
            assertThat(request(Map.of("phone", phone, "email", mailbox)).status()).isEqualTo(202);
            code = MAILPIT.codeFor(mailbox);
        } while (code.equals(api.smsCode(phone)));
        assertThat(api.post("/api/v1/auth/otp/verify", null, Map.of("phone", phone, "code", code)).code()).isEqualTo("INVALID_CODE");

        String emailToken = verified("email", mailbox, code);
        assertThat(api.post("/api/v1/auth/register", null, person(phone, emailToken, mailbox, emailToken)).code()).isEqualTo("PHONE_NOT_VERIFIED");
        String phoneToken = verified("phone", phone, api.smsCode(phone));
        assertThat(api.post("/api/v1/auth/register", null, person(phone, phoneToken, newMailbox(), emailToken)).code()).as("another mailbox")
                .isEqualTo("EMAIL_NOT_VERIFIED");
        assertThat(api.post("/api/v1/auth/register", null, person(phone, phoneToken, mailbox, "guess")).code()).isEqualTo("EMAIL_NOT_VERIFIED");
        assertThat(api.post("/api/v1/auth/register", null, person(phone, phoneToken, mailbox, emailToken)).status())
                .as("the refused tries have used nothing up").isEqualTo(201);

        // And the address belongs to one account.
        String other = newPhone();
        assertThat(request(Map.of("email", mailbox)).status()).as("no hint that there is an account").isEqualTo(202);
        redis.delete(redis.keys("otp:*"));
        Road.pause(300);
        int before = MAILPIT.mailsTo(mailbox);
        assertThat(request(Map.of("email", mailbox)).status()).isEqualTo(202);
        Road.await("the next mail", () -> MAILPIT.mailsTo(mailbox) > before);
        assertThat(api.post("/api/v1/auth/register", null, person(other, api.verifiedPhone(other), mailbox, verified("email", mailbox, MAILPIT.codeFor(mailbox))))
                .code()).isEqualTo("EMAIL_ALREADY_USED");
    }

    @Test
    void withTheMailServerDownTheSmsStillArrives() {
        String phone = newPhone();
        String mailbox = newMailbox();
        MAILPIT.refuse(100);
        try {
            assertThat(request(Map.of("phone", phone, "email", mailbox)).status()).isEqualTo(202);
            assertThat(api.smsCode(phone)).hasSize(6);
        } finally {
            MAILPIT.refuse(0);
        }
        assertThat(MAILPIT.codeFor(mailbox)).as("and the mail a moment later").hasSize(6);
    }

    // --- What others can read -----------------------------------------------------------

    @Test
    void neitherKafkaNorRedisNorTheLogsShowACodeOrAnAddress(CapturedOutput output) {
        Map<TopicPartition, Long> before = ends();
        String phone = newPhone();
        String mailbox = newMailbox();
        assertThat(request(Map.of("phone", phone, "email", mailbox)).status()).isEqualTo(202);
        String smsCode = api.smsCode(phone);
        String mailCode = MAILPIT.codeFor(mailbox);
        redis.delete("dev:sms:" + phone);   // the stand-in for the SMS itself
        String[] secrets = {smsCode, mailCode, phone, phone.substring(1), phone.substring(3), mailbox, mailbox.substring(0, 20)};

        List<ConsumerRecord<String, String>> records = since(before);
        assertThat(records).hasSizeGreaterThanOrEqualTo(2);
        for (ConsumerRecord<String, String> record : records) {
            assertThat(record.value()).matches("\\{\"id\":\"[0-9a-f-]{36}\",\"sentAt\":\\d{13},\"expiresAt\":\\d{13}}");
            assertThat(record.headers()).isEmpty();
        }
        StringBuilder everything = new StringBuilder();
        for (String key : redis.keys("*")) {
            everything.append(key).append(' ');
            if (key.startsWith("bf:")) {
                continue;   // the Bloom filter: a type the library does not know, with user IDs only
            }
            if (redis.type(key) == DataType.HASH) {
                everything.append(redis.opsForHash().entries(key));
            } else if (redis.type(key) == DataType.STRING) {
                everything.append(redis.opsForValue().get(key));
            }
            everything.append('\n');
        }
        assertThat(everything.toString()).contains("otp:{", "msg:{");
        for (String secret : secrets) {
            // Not as part of a longer number: six digits can appear in a hash or a time by chance.
            String alone = "(?<![0-9a-zA-Z])" + java.util.regex.Pattern.quote(secret) + "(?![0-9a-zA-Z])";
            assertThat(everything.toString()).as("Redis").doesNotContainPattern(alone);
            assertThat(output.getAll()).as("logs").doesNotContainPattern(alone);
        }
        assertThat(output.getAll()).contains("message_delivered", "otp_sent");
    }

    private Map<TopicPartition, Long> ends() {
        try (Consumer<String, String> reader = readerOf(consumers)) {
            return reader.endOffsets(partitions());
        }
    }

    private List<ConsumerRecord<String, String>> since(Map<TopicPartition, Long> before) {
        List<ConsumerRecord<String, String>> records = new java.util.ArrayList<>();
        try (Consumer<String, String> reader = readerOf(consumers)) {
            reader.assign(partitions());
            before.forEach(reader::seek);
            for (int i = 0; i < 20 && records.size() < 2; i++) {
                reader.poll(Duration.ofMillis(500)).forEach(records::add);
                records.removeIf(record -> record.value().endsWith("\"expiresAt\":0}"));   // the first ticket of a pod, for nobody
            }
        }
        return records;
    }

    private static List<TopicPartition> partitions() {
        return IntStream.range(0, 12).mapToObj(p -> new TopicPartition(MessageQueue.TOPIC, p)).toList();
    }

    // --- Asking again ---------------------------------------------------------------------

    @Test
    void askingAgainSendsNothingFor30SecondsAndThenTheSameCode() {
        String mailbox = newMailbox();
        String key = "otp:{" + emails.mailboxHash(mailbox) + "}:email:";
        assertThat(request(Map.of("email", mailbox)).status()).isEqualTo(202);
        String first = MAILPIT.codeFor(mailbox);
        for (int i = 0; i < 5; i++) {
            Answer impatient = request(Map.of("email", mailbox));
            assertThat(impatient.status()).isEqualTo(202);
            assertThat(impatient.body().path("email").path("resendAfter").asInt()).isBetween(1, 30);
        }
        assertThat(redis.opsForValue().get(key + "sends")).as("nothing sent, nothing counted").isEqualTo("1");

        later(key + "code", Duration.ofSeconds(31));
        assertThat(request(Map.of("email", mailbox)).body().path("email").path("expiresIn").asInt()).isBetween(260, 269);
        Road.await("the second mail", () -> MAILPIT.mailsTo(mailbox) == 2);
        assertThat(MAILPIT.codeFor(mailbox)).as("whichever mail is read").isEqualTo(first);

        later(key + "code", Duration.ofSeconds(150));   // less than half of its time left
        assertThat(request(Map.of("email", mailbox)).body().path("email").path("expiresIn").asInt()).isEqualTo(300);
        Road.await("the third mail", () -> MAILPIT.mailsTo(mailbox) == 3);
        String fresh = MAILPIT.codeFor(mailbox);
        verified("email", mailbox, fresh);

        assertThat(request(Map.of("email", mailbox)).code()).as("3 in 10 minutes").isEqualTo("OTP_RATE_LIMITED");
        String alias = mailbox.replace("@", "+more@");
        assertThat(request(Map.of("email", alias)).code()).as("an alias is the same mailbox").isEqualTo("OTP_RATE_LIMITED");
        assertThat(MAILPIT.mailsTo(mailbox)).isEqualTo(3);
    }

    /** Where "+" is not an alias, asha+1@ and asha@ are two people. */
    @Test
    void aCodeForAnAliasDoesNotProveThePlainAddress() {
        String mailbox = newMailbox();
        String alias = mailbox.replace("@", "+1@");
        assertThat(request(Map.of("email", alias)).status()).isEqualTo(202);
        String code = MAILPIT.codeFor(alias);
        assertThat(api.post("/api/v1/auth/otp/verify", null, Map.of("email", mailbox, "code", code)).code()).isEqualTo("INVALID_CODE");
        String token = verified("email", alias, code);
        String phone = newPhone();
        assertThat(api.post("/api/v1/auth/register", null, person(phone, api.verifiedPhone(phone), mailbox, token)).code()).isEqualTo("EMAIL_NOT_VERIFIED");
    }

    @Test
    void theDayHasALimitToo() {
        String phone = newPhone();
        redis.opsForValue().set("otp:{" + phones.hash(phone) + "}:phone:sends-day", "10", Duration.ofHours(1));
        assertThat(request(Map.of("phone", phone)).code()).isEqualTo("OTP_RATE_LIMITED");
        assertThat(redis.hasKey("otp:{" + phones.hash(phone) + "}:phone:sends")).as("a refused request does not count").isFalse();
    }

    @Test
    void addressesAreCheckedFirst() {
        assertThat(request(Map.of()).code()).isEqualTo("ADDRESS_REQUIRED");
        assertThat(request(Map.of("email", "asha@example.com, thief@example.com")).code()).isEqualTo("INVALID_EMAIL");
        String phone = newPhone();
        assertThat(request(Map.of("phone", phone, "email", "nonsense")).code()).isEqualTo("INVALID_EMAIL");
        assertThat(request(Map.of("phone", phone, "email", "asha@x.mailinator.com")).code()).isEqualTo("THROWAWAY_EMAIL");
        assertThat(redis.keys("otp:{" + phones.hash(phone) + "}*")).as("then nothing is sent to the phone either").isEmpty();
        assertThat(api.post("/api/v1/auth/otp/verify", null, Map.of("code", "123456")).code()).isEqualTo("ADDRESS_REQUIRED");
        assertThat(api.post("/api/v1/auth/otp/verify", null, Map.of("code", "123456", "phone", phone, "email", newMailbox())).code())
                .isEqualTo("ADDRESS_REQUIRED");
    }

    // --- Requests that fail ----------------------------------------------------------------

    @Test
    void whenKafkaIsAwayTheRequestCostsNothing() {
        var nobodyThere = new DefaultKafkaProducerFactory<String, String>(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:1",
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class, ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        MessageQueue queue = new MessageQueue(redis, cipher, json, meters, nobodyThere);
        try {
            costsNothing(new Codes(redis, phones, cipher, queue, properties, meters));
        } finally {
            queue.close();   // else it tries to connect until the end of all tests
        }
    }

    private void costsNothing(Codes withoutKafka) {
        String phone = newPhone();
        Subject subject = Subject.of(phones.hash(phone));
        String key = "otp:{" + phones.hash(phone) + "}:phone:";
        for (int i = 0; i < 4; i++) {   // more than the limit
            assertThatThrownBy(() -> withoutKafka.send(Purpose.PHONE, subject, code -> Message.code(Message.Kind.SIGN_UP, code, phone, null)))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("OTP_UNAVAILABLE"));
        }
        assertThat(redis.hasKey(key + "code")).as("no code that nobody got").isFalse();
        assertThat(redis.opsForValue().get(key + "sends")).isEqualTo("0");

        // A second message of a code that has arrived: the code stays, and asking again is possible at once.
        AtomicReference<String> code = new AtomicReference<>();
        codes.send(Purpose.PHONE, subject, c -> {
            code.set(c);
            return Message.code(Message.Kind.SIGN_UP, c, phone, null);
        });
        later(key + "code", Duration.ofSeconds(31));
        assertThatThrownBy(() -> withoutKafka.send(Purpose.PHONE, subject, c -> Message.code(Message.Kind.SIGN_UP, c, phone, null)))
                .isInstanceOf(ApiException.class);
        assertThat(redis.opsForValue().get(key + "sends")).isEqualTo("1");
        assertThat(codes.send(Purpose.PHONE, subject, c -> Message.code(Message.Kind.SIGN_UP, c, phone, null)).resendAfter()).isEqualTo(30);
        assertThat(redis.opsForValue().get(key + "sends")).isEqualTo("2");
        codes.check(Purpose.PHONE, subject, code.get());   // still the first one
        assertThatThrownBy(() -> codes.check(Purpose.ADMIN_LOGIN, subject, code.get())).as("a code for one purpose is worth nothing for another")
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aRiderWithoutAMailboxCanStillSignUp() {
        Account rider = api.rider();
        assertThat(api.get("/api/v1/me", rider.token()).body().path("email").isNull()).isTrue();
    }
}
