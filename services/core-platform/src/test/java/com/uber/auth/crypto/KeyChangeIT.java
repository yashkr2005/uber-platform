package com.uber.auth.crypto;

import com.uber.auth.AuthProperties;
import com.uber.support.AuthPropertiesFixture;
import com.uber.support.IntegrationTest;
import com.uber.support.OwnDatabase;
import com.uber.support.TestKeys;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Types;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A new key for the data of people who are already there (docs/KEYS.md), with the rights of the app. */
class KeyChangeIT extends IntegrationTest {

    static OwnDatabase database;
    static DataSource app;
    static JdbcClient jdbc;

    final TestKeys old = TestKeys.generate();
    final TestKeys next = TestKeys.generate();
    final AuthProperties before = AuthPropertiesFixture.with(old);
    final AuthProperties changing = AuthPropertiesFixture.whileChanging(next, List.of(), 2, List.of(old.piiKey()));
    final AuthProperties after = AuthPropertiesFixture.whileChanging(next, List.of(), 2, List.of());

    @BeforeAll
    static void anEmptyDatabase() {
        database = ownDatabase("it_keys").migrate();
        app = database.as(APP, APP_PASSWORD);
        jdbc = JdbcClient.create(app);
    }

    @AfterAll
    static void removed() {
        database.close();
    }

    @BeforeEach
    void nobody() {
        JdbcClient owner = JdbcClient.create(database.asOwner());
        owner.sql("DELETE FROM users").update();
        owner.sql("DELETE FROM key_fingerprints").update();
    }

    private static UUID user(PiiCipher cipher, int number, boolean mail) {
        UUID id = UUID.randomUUID();
        return jdbc.sql("""
                        INSERT INTO users (id, role, phone_hash, phone_encrypted, email_hash, email_encrypted, pii_key_version, full_name, password_hash, city_id)
                        VALUES (:id, 'RIDER', encode(sha256(:id::text::bytea), 'hex'), :phone, CASE WHEN :mail THEN encode(sha256(('m' || :id)::bytea), 'hex') END, :email, :version, 'Asha', 'h', 'BLR')
                        RETURNING id""")
                .param("id", id).param("phone", cipher.encrypt(phone(number), id)).param("mail", mail)
                .param("email", mail ? cipher.encrypt("a" + number + "@example.com", id) : null, Types.BINARY)
                .param("version", cipher.keyVersion()).query(UUID.class).single();
    }

    private static String phone(int number) {
        return "+9198%08d".formatted(number);
    }

    private static PiiReencryption job(PiiCipher cipher, MeterRegistry meters) {
        return new PiiReencryption(jdbc, new TransactionTemplate(new DataSourceTransactionManager(app)), cipher, meters);
    }

    private static double gauge(MeterRegistry meters, String name) {
        return meters.get(name).gauge().value();
    }

    @Test
    void everybodyIsWrittenAgainAndThenTheOldKeyIsNotNeeded() throws Exception {
        PiiCipher oldKey = new PiiCipher(before);
        List<UUID> people = IntStream.range(0, 450).mapToObj(i -> user(oldKey, i, i % 2 == 0)).toList();   // more than two steps
        PiiCipher both = new PiiCipher(changing);
        UUID fresh = user(both, 999, true);
        UUID deleted = user(oldKey, 998, false);   // as MyAccount.delete leaves it: nothing there to read
        jdbc.sql("UPDATE users SET deleted_at = now(), phone_encrypted = :nothing WHERE id = :id").param("nothing", PiiCipher.nothing()).param("id", deleted).update();

        MeterRegistry meters = new SimpleMeterRegistry();
        try (ExecutorService pods = Executors.newFixedThreadPool(2)) {   // two pods at once do not disturb each other
            for (var pod : pods.invokeAll(List.of(Executors.callable(job(both, meters)::run), Executors.callable(job(both, new SimpleMeterRegistry())::run)))) {
                pod.get();
            }
        }
        job(both, meters = new SimpleMeterRegistry()).run();
        assertThat(gauge(meters, "pii.other.key.users")).isZero();
        assertThat(gauge(meters, "pii.unreadable.users")).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM users WHERE pii_key_version <> 2").query(Long.class).single()).isZero();

        PiiCipher newKey = new PiiCipher(after);
        for (int i = 0; i < people.size(); i++) {
            UUID id = people.get(i);
            assertThat(newKey.decrypt(stored("phone_encrypted", id), id)).isEqualTo(phone(i));
            byte[] mail = stored("email_encrypted", id);
            assertThat(mail == null ? null : newKey.decrypt(mail, id)).isEqualTo(i % 2 == 0 ? "a" + i + "@example.com" : null);
        }
        assertThat(newKey.decrypt(stored("phone_encrypted", fresh), fresh)).isEqualTo(phone(999));
        assertThat(stored("phone_encrypted", deleted)).as("a deleted account stays empty").isEqualTo(PiiCipher.nothing());
        assertThat(jdbc.sql("SELECT version FROM users WHERE id = :id").param("id", fresh).query(Integer.class).single()).as("not touched").isZero();
    }

    private static byte[] stored(String column, UUID id) {
        return jdbc.sql("SELECT " + column + " FROM users WHERE id = :id").param("id", id).query((row, n) -> row.getBytes(1)).list().getFirst();
    }

    /** The old key was removed too early: nothing is destroyed, somebody is told, and with the key back it goes on. */
    @Test
    void whatNoKeyFitsStaysAsItIs() {
        UUID lost = user(new PiiCipher(before), 1, true);
        byte[] was = stored("phone_encrypted", lost);
        MeterRegistry meters = new SimpleMeterRegistry();
        PiiReencryption tooEarly = job(new PiiCipher(after), meters);
        tooEarly.run();
        assertThat(gauge(meters, "pii.unreadable.users")).isEqualTo(1);
        assertThat(gauge(meters, "pii.other.key.users")).isEqualTo(1);
        assertThat(stored("phone_encrypted", lost)).isEqualTo(was);

        job(new PiiCipher(changing), meters).run();
        tooEarly.run();
        assertThat(gauge(meters, "pii.unreadable.users")).isZero();
        assertThat(new PiiCipher(after).decrypt(stored("phone_encrypted", lost), lost)).isEqualTo(phone(1));
    }

    @Test
    void anotherKeyThanTheOneOfThisDatabaseIsNoticedAtTheStart() {
        start(before);
        assertThatCode(() -> start(before)).as("every later start").doesNotThrowAnyException();

        AuthProperties otherPepper = AuthPropertiesFixture.whileChanging(next, List.of(), 1, List.of());
        assertThatThrownBy(() -> new KeyFingerprints(jdbc, new PhoneNumbers(otherPepper), new PiiCipher(before))).hasMessageContaining("phone-pepper");
        assertThatThrownBy(() -> new KeyFingerprints(jdbc, new PhoneNumbers(before), new PiiCipher(otherPepper))).as("a new key without a new number")
                .hasMessageContaining("key number 1").hasMessageContaining("docs/KEYS.md");

        assertThatCode(() -> new KeyFingerprints(jdbc, new PhoneNumbers(before), new PiiCipher(changing))).doesNotThrowAnyException();
        assertThatCode(() -> start(before)).as("back to the version before").doesNotThrowAnyException();
        assertThat(jdbc.sql("SELECT string_agg(name || fingerprint, ' ') FROM key_fingerprints").query(String.class).single())
                .contains("pii-v1", "pii-v2", "phone-pepper").doesNotContain(old.piiKey(), old.phonePepper(), next.piiKey());
    }

    private static void start(AuthProperties keys) {
        new KeyFingerprints(jdbc, new PhoneNumbers(keys), new PiiCipher(keys));
    }
}
