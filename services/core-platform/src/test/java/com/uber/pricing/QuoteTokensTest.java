package com.uber.pricing;

import com.uber.common.web.ApiException;
import com.uber.routing.GeoPoint;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QuoteTokensTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final QuoteTokens tokens = new QuoteTokens(key(32), List.of(), JSON);
    private final Quote quote = new Quote(UUID.randomUUID(), UUID.randomUUID(), "BLR", new GeoPoint(12.9716, 77.5946),
            new GeoPoint(13.1989, 77.7066), "8860145b49fffff", "INR",
            new EnumMap<>(Map.of(VehicleTier.MINI, 49800L, VehicleTier.PREMIER, 98500L)), 140, 34416, 2207, false, 1_798_300_000_000L);

    @Test
    void whatWasSignedComesBackUnchanged() {
        String token = tokens.sign(quote);
        assertThat(tokens.read(token)).isEqualTo(quote);
        assertThat(token).startsWith("v1.").matches("[A-Za-z0-9._-]+").hasSizeLessThan(1_000);
    }

    /** Fare, kind of car, places, rider, surge, time: change one field, keep the signature. */
    @Test
    void everyChangedFieldIsRefused() {
        String token = tokens.sign(quote);
        String signature = token.substring(token.lastIndexOf('.'));
        ObjectNode fields = (ObjectNode) JSON.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
        List<String> names = new ArrayList<>(fields.propertyNames());
        assertThat(names).contains("amounts", "riderId", "pickup", "drop", "cityId", "currency", "surgePercent", "expiresAtMs").hasSize(13);
        for (String name : names) {
            ObjectNode changed = fields.deepCopy();
            changed.set(name, other(name, fields.get(name)));
            assertThat(changed).isNotEqualTo(fields);
            refused("v1." + Base64.getUrlEncoder().withoutPadding().encodeToString(JSON.writeValueAsBytes(changed)) + signature, name);
        }
    }

    private static JsonNode other(String name, JsonNode value) {
        return switch (name) {
            case "amounts" -> JSON.readTree("{\"MINI\":1,\"PREMIER\":49800}");   // the cheap car's price for the expensive one
            case "pickup", "drop" -> JSON.readTree("{\"lat\":12.9717,\"lng\":77.5946}");
            case "estimated" -> JSON.readTree("true");
            default -> value.isNumber() ? JSON.readTree(String.valueOf(value.asLong() + 1)) : JSON.readTree('"' + UUID.randomUUID().toString() + '"');
        };
    }

    /** Also changes that base64 would read as the same bytes: one quote has exactly one token. */
    @Test
    void everyChangedCharacterIsRefused() {
        String token = tokens.sign(quote);
        for (int i = 0; i < token.length(); i++) {
            for (char c : new char[]{'A', 'B', '.', '=', ' '}) {
                if (token.charAt(i) != c) {
                    refused(token.substring(0, i) + c + token.substring(i + 1), "character " + i);
                }
            }
        }
        for (String broken : new String[]{null, "", ".", "v1.", "v1..", "v1.e30", "v1.e30.", token + "A", token + "=", " " + token,
                token.substring(3), "v2" + token.substring(2), token.replace("v1.", "v1.."), "x".repeat(100_000)}) {
            refused(broken, String.valueOf(broken).substring(0, Math.min(20, String.valueOf(broken).length())));
        }
    }

    @Test
    void anotherKeySignsForNobody() {
        refused(new QuoteTokens(key(32), List.of(), JSON).sign(quote), "another key");
    }

    /** docs/KEYS.md: accept the new one everywhere, then swap, then forget the old one. Two steps are live at once while pods restart. */
    @Test
    void theKeyChangesWithoutLosingAQuote() {
        String before = key(32);
        String after = key(32);
        List<QuoteTokens> steps = List.of(new QuoteTokens(before, List.of(), JSON), new QuoteTokens(before, List.of(after), JSON),
                new QuoteTokens(after, List.of(before), JSON), new QuoteTokens(after, List.of(), JSON));
        for (int i = 0; i + 1 < steps.size(); i++) {
            if (i < 2) {   // in the last step quotes of the old key have expired
                assertThat(steps.get(i + 1).read(steps.get(i).sign(quote))).isEqualTo(quote);
            }
            assertThat(steps.get(i).read(steps.get(i + 1).sign(quote))).as("a pod of step %d gets a quote of step %d", i, i + 1).isEqualTo(quote);
        }
        assertThatThrownBy(() -> steps.getLast().read(steps.getFirst().sign(quote))).as("the old key is worth nothing in the end").isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> new QuoteTokens(after, List.of(key(31)), JSON)).as("a weak one among the others")
                .hasMessageContaining("uber.pricing.quote.signing-key (one of the others)");
    }

    /** A forgotten or weak key stops the start; its value is in no message and no settings dump. */
    @Test
    void aBadKeyStopsTheStart() {
        for (String bad : new String[]{"", key(31), "dev-only-change-me-32-byte-hmac-key!!"}) {
            assertThatThrownBy(() -> new QuoteTokens(bad, List.of(), JSON)).as(bad).isInstanceOf(IllegalArgumentException.class)
                    .satisfies(e -> assertThat(bad.isEmpty() || !e.getMessage().contains(bad)).isTrue());
        }
        assertThat(new PricingProperties.QuoteSettings("s3cret", List.of(), java.time.Duration.ofMinutes(3)).toString()).doesNotContain("s3cret");
    }

    private void refused(String token, String why) {
        assertThatThrownBy(() -> tokens.read(token)).as(why).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("QUOTE_INVALID"));
    }

    private static String key(int bytes) {
        byte[] raw = new byte[bytes];
        new SecureRandom().nextBytes(raw);
        return Base64.getEncoder().encodeToString(raw);
    }
}
