package com.uber.auth.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NameTest {

    @Test
    void namesOfAllKindsOfPeople() {
        for (String name : new String[]{"Asha Rao", "José", "D'Souza-Khan Jr.", "अशोक", "ಕೃಷ್ಣ", "क्\u200Dष", "نازنین\u200Cزهرا", "李", "X"}) {
            assertThat(name).matches(AuthDtos.NAME);
        }
    }

    /** What the other one sees on their screen has to be what is written there. */
    @Test
    void nothingInvisible() {
        for (String name : new String[]{"Asha\u202Eoar", "Asha\u200B", "\u2066Asha", "Asha\nRao", "Asha\u0000", "Asha\u0085", "Asha\u2028Rao", "\uFEFFAsha", "\u200D", "...", "123"}) {
            assertThat(name.matches(AuthDtos.NAME)).as(name.codePoints().mapToObj(Integer::toHexString).toList().toString()).isFalse();
        }
    }
}
