package com.uber.routing;

import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import com.uber.support.TestApi;
import com.uber.support.TestApi.Answer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/** GET /api/v1/routes over HTTP, with no map service running (IntegrationTest points to a closed port). */
@ExtendWith(OutputCaptureExtension.class)
class RouteApiIT extends IntegrationTest {

    @Autowired
    @AsAdmin
    StringRedisTemplate redis;
    @Value("${local.server.port}")
    int port;

    @Test
    void aTripCanBeMeasuredEvenWithoutTheMapService(CapturedOutput output) {
        TestApi api = new TestApi(port, redis);
        String token = api.rider().token();
        Answer answer = api.get(path("12.9716", "77.5946", "13.1989", "77.7066"), token);
        assertThat(answer.status()).as(answer.text()).isEqualTo(200);
        assertThat(answer.body().path("estimated").asBoolean()).isTrue();
        assertThat(answer.body().path("distanceMeters").asLong()).isBetween(31_000L, 38_000L);

        assertThat(api.get(path("12.9716", "77.5946", "13.1989", "77.7066"), null).status()).isEqualTo(401);
        Answer delhi = api.get(path("28.6139", "77.2090", "13.1989", "77.7066"), token);
        assertThat(delhi.status()).isEqualTo(422);
        assertThat(delhi.code()).isEqualTo("OUTSIDE_SERVICE_AREA");
        for (String lat : new String[]{"NaN", "91", "Infinity", "abc", "", "1e999"}) {
            assertThat(api.get(path(lat.isEmpty() ? "" : lat, "77.5946", "13.1989", "77.7066"), token).status()).as(lat).isEqualTo(400);
        }
        assertThat(withoutTimes(output.getAll())).as("where people go is nobody's business").doesNotContain("12.9716", "77.5946", "28.6139");
    }

    private static String path(String fromLat, String fromLng, String toLat, String toLng) {
        return "/api/v1/routes?fromLat=" + fromLat + "&fromLng=" + fromLng + "&toLat=" + toLat + "&toLng=" + toLng;
    }
}
