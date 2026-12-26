package com.uber.auth.message;

import com.uber.auth.crypto.PhoneNumbers;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

/**
 * Stands in for an SMS service while nothing may cost money: a Telegram bot writes every
 * text into one chat, that of the developer. So it can show codes on a real phone, and
 * must never run where real people sign up ({@link Providers} makes sure of that).
 *
 * <p>The bot's token is part of the URL. That is why this uses a client of its own
 * without Spring Boot's metrics and traces, and why no exception gets out.
 */
class TelegramSms implements Provider {

    private final RestClient client;
    private final String chatId;
    private final URI sendMessage;

    TelegramSms(MessageProperties.Telegram config, Duration timeout) {
        if (!config.botToken().matches("[0-9]+:[A-Za-z0-9_-]+")) {
            throw new IllegalStateException("uber.messages.telegram.bot-token is not a bot token (<number>:<letters>)");
        }
        this.chatId = config.chatId();
        // Not as a URI template: that writes the colon as %3A.
        this.sendMessage = URI.create(config.apiUrl() + "/bot" + config.botToken() + "/sendMessage");
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(timeout).build());
        requests.setReadTimeout(timeout);
        this.client = RestClient.builder().requestFactory(requests).build();
    }

    @Override
    public String name() {
        return "telegram";
    }

    @Override
    public void send(String phone, String subject, String text) throws Failed {
        try {
            client.post().uri(sendMessage)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("chat_id", chatId, "text", "To " + PhoneNumbers.masked(phone) + ": " + text))
                    .retrieve().toBodilessEntity();
        } catch (RestClientResponseException e) {
            throw new Failed("HTTP " + e.getStatusCode().value());   // 401: wrong token, 400: wrong chat, 429: too many
        } catch (RestClientException e) {
            throw new Failed(e.getClass().getSimpleName());
        }
    }
}
