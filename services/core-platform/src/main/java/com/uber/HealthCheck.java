package com.uber;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;

/**
 * Asked by Docker whether the app in this container can take requests: the image has no
 * shell and no curl to do it with. (Kubernetes asks the port itself.) Uses nothing but
 * Java, so that it answers in a fraction of a second.
 */
final class HealthCheck {

    public static void main(String[] args) {
        System.exit(ready(System.getenv().getOrDefault("MANAGEMENT_SERVER_PORT", "8081")) ? 0 : 1);
    }

    static boolean ready(String port) {
        try {
            HttpURLConnection app = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/actuator/health/readiness").toURL().openConnection();
            app.setConnectTimeout(1000);
            app.setReadTimeout(3000);
            return app.getResponseCode() == HttpURLConnection.HTTP_OK;
        } catch (IOException e) {
            return false;
        }
    }

    private HealthCheck() {
    }
}
