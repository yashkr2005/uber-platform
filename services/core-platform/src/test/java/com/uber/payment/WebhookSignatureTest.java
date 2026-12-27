package com.uber.payment;

import com.uber.payment.WebhookSignature.Check;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookSignatureTest {

    private static final byte[] BODY = "{\"id\": \"evt_1\"}".getBytes(StandardCharsets.UTF_8);
    /** printf '1798300000.{"id": "evt_1"}' | openssl dgst -sha256 -hmac 'a secret': made by another program than the one that checks it. */
    private static final String SIGNATURE = "ddeb073076ce36d04b438d0b2a7dafc59593d8c6e0effa43b6cceda56818f92b";
    private static final Instant SIGNED = Instant.ofEpochSecond(1_798_300_000);

    private final WebhookSignature signature = new WebhookSignature("a secret", List.of());

    @Test
    void theRealOneIsValidForFiveMinutes() {
        String header = "t=1798300000,v1=" + SIGNATURE;
        assertThat(signature.check(header, BODY, SIGNED)).isEqualTo(Check.VALID);
        assertThat(signature.check(header, BODY, SIGNED.plusSeconds(300))).isEqualTo(Check.VALID);
        assertThat(signature.check(header, BODY, SIGNED.plusSeconds(301))).isEqualTo(Check.TOO_OLD);
        assertThat(signature.check(header, BODY, SIGNED.minusSeconds(301))).as("signed in the future, to keep it for later").isEqualTo(Check.TOO_OLD);
    }

    /** The provider changes its secret at a moment nobody here knows exactly. */
    @Test
    void whileTheSecretIsBeingChangedBothAreGood() {
        String header = "t=1798300000,v1=" + SIGNATURE;
        assertThat(new WebhookSignature("a secret", List.of("the next one")).check(header, BODY, SIGNED)).isEqualTo(Check.VALID);
        assertThat(new WebhookSignature("the next one", List.of("a secret")).check(header, BODY, SIGNED)).isEqualTo(Check.VALID);
        assertThat(new WebhookSignature("the next one", List.of("a secret")).check(header, BODY, SIGNED.plusSeconds(301))).isEqualTo(Check.TOO_OLD);
        assertThat(new WebhookSignature("the next one", List.of("yet another")).check(header, BODY, SIGNED)).isEqualTo(Check.FORGED);
    }

    @Test
    void anythingElseIsForged() {
        assertThat(new WebhookSignature("another secret", List.of()).check("t=1798300000,v1=" + SIGNATURE, BODY, SIGNED)).isEqualTo(Check.FORGED);
        assertThat(signature.check("t=1798300001,v1=" + SIGNATURE, BODY, SIGNED)).as("a younger date").isEqualTo(Check.FORGED);
        assertThat(signature.check("t=1798300000,v1=" + SIGNATURE, "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8), SIGNED))
                .as("the same JSON with one space less").isEqualTo(Check.FORGED);
        for (String header : new String[]{null, "", "v1=" + SIGNATURE, "t=1798300000", "t=1798300000,v1=", "t=1798300000,v1=" + SIGNATURE.substring(2),
                "t=99999999999999999999,v1=" + SIGNATURE, "t=-1,v1=" + SIGNATURE, "t=1798300000,v1=" + SIGNATURE + ",v1=" + SIGNATURE}) {
            assertThat(signature.check(header, BODY, SIGNED)).as(String.valueOf(header)).isEqualTo(Check.FORGED);
        }
    }
}
