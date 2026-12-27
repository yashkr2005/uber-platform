package com.uber.auth.crypto;

import com.uber.common.id.UuidV7;
import com.uber.support.AuthPropertiesFixture;
import com.uber.support.TestKeys;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PiiCipherTest {

    private final PiiCipher cipher = new PiiCipher(AuthPropertiesFixture.with(TestKeys.generate()));
    private final UUID owner = UuidV7.next();

    @Test
    void roundTripsAndHidesThePlaintext() {
        byte[] sealed = cipher.encrypt("+919876543210", owner);

        assertThat(sealed.length).as("12 B nonce + 13 B data + 16 B tag, as the V1 CHECK expects (>= 28)").isEqualTo(41);
        assertThat(new String(sealed, StandardCharsets.ISO_8859_1)).doesNotContain("9876543210");
        assertThat(cipher.decrypt(sealed, owner)).isEqualTo("+919876543210");
    }

    @Test
    void sameNumberEncryptsDifferentlyEveryTime() {
        assertThat(cipher.encrypt("+919876543210", owner)).isNotEqualTo(cipher.encrypt("+919876543210", owner));
    }

    @Test
    void aChangedByteIsDetected() {
        byte[] sealed = cipher.encrypt("+919876543210", owner);
        sealed[20] ^= 1;
        assertThatThrownBy(() -> cipher.decrypt(sealed, owner)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void dataCopiedToAnotherUsersRowDoesNotDecrypt() {
        byte[] sealed = cipher.encrypt("+919876543210", owner);
        assertThatThrownBy(() -> cipher.decrypt(sealed, UuidV7.next())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void whileTheKeyIsBeingChangedTheOldOneStillReads() {
        TestKeys before = TestKeys.generate();
        TestKeys after = TestKeys.generate();
        byte[] old = new PiiCipher(AuthPropertiesFixture.with(before)).encrypt("+919876543210", owner);
        PiiCipher changing = new PiiCipher(AuthPropertiesFixture.whileChanging(after, List.of(), 2, List.of(before.piiKey())));
        assertThat(changing.decrypt(old, owner)).isEqualTo("+919876543210");
        assertThat(changing.keyVersion()).isEqualTo((short) 2);
        PiiCipher afterwards = new PiiCipher(AuthPropertiesFixture.whileChanging(after, List.of(), 2, List.of()));
        assertThat(afterwards.decrypt(changing.encrypt("+919876543210", owner), owner)).as("written with the new one").isEqualTo("+919876543210");
        assertThatThrownBy(() -> afterwards.decrypt(old, owner)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void anotherKeyCannotDecrypt() {
        PiiCipher other = new PiiCipher(AuthPropertiesFixture.with(TestKeys.generate()));
        byte[] sealed = cipher.encrypt("+919876543210", owner);
        assertThatThrownBy(() -> other.decrypt(sealed, owner)).isInstanceOf(IllegalStateException.class);
    }
}
