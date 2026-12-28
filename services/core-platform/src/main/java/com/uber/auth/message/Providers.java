package com.uber.auth.message;

import com.uber.auth.AuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Who delivers messages, in the order in which they are tried.
 *
 * <p>Checked when the app starts, not at the first sign-up: at least one provider per
 * channel, and none that is only for development unless {@code
 * uber.auth.dev-integrations-allowed} says so. With such a one, codes would go into a
 * test chat or unencrypted over the network, and everything would look fine.
 */
@Component
public class Providers {

    private static final Logger log = LoggerFactory.getLogger(Providers.class);

    /**
     * People who exist only in a test: the numbers our scripts make up (scripts/lib/apps.py), and
     * addresses in domains that nobody can own (RFC 2606).
     */
    private static final Pattern MADE_UP = Pattern.compile("\\+916000\\d{6}|.*@(.+\\.)?(example\\.(com|net|org)|example|test|invalid|localhost)",
            Pattern.CASE_INSENSITIVE);

    private final List<Provider> sms;
    private final List<Provider> email;

    @Autowired
    public Providers(MessageProperties config, AuthProperties auth, StringRedisTemplate redis) {
        this(sms(config, auth.devIntegrationsAllowed(), redis), email(config, auth.devIntegrationsAllowed()));
        log.atInfo().addKeyValue("sms", sms.stream().map(Provider::name).toList())
                .addKeyValue("email", email.stream().map(Provider::name).toList()).log("message_providers");
    }

    /** For tests. */
    Providers(List<Provider> sms, List<Provider> email) {
        this.sms = sms;
        this.email = email;
    }

    List<Provider> sms() {
        return sms;
    }

    List<Provider> email() {
        return email;
    }

    List<Provider> smsTo(String phone) {
        return fitting(sms, phone);
    }

    List<Provider> emailTo(String address) {
        return fitting(email, address);
    }

    /**
     * With the login of a real service on a developer's machine, a test would send its codes there and
     * wait for them here. And mails to addresses that do not exist cost the sender their good name.
     * So where there is a stand-in, it alone gets what is for people who are made up.
     */
    private static List<Provider> fitting(List<Provider> all, String to) {
        if (!MADE_UP.matcher(to).matches()) {
            return all;
        }
        List<Provider> here = all.stream().filter(Provider::staysHere).toList();
        return here.isEmpty() ? all : here;
    }

    private static List<Provider> sms(MessageProperties config, boolean devAllowed, StringRedisTemplate redis) {
        List<Provider> found = new ArrayList<>();
        for (String name : config.sms()) {
            Provider provider = switch (name) {
                case "telegram" -> blank(config.telegram().botToken()) || blank(config.telegram().chatId()) ? null
                        : new TelegramSms(config.telegram(), config.timeout());
                case "dev-outbox" -> new DevOutboxSms(redis);
                default -> throw new IllegalStateException("Unknown SMS provider '" + name + "' in uber.messages.sms. A real one has to be added first.");
            };
            if (provider != null) {
                onlyIn(devAllowed, name, "it sends no SMS");
                found.add(provider);
            }
        }
        return atLeastOne("sms", found);
    }

    private static List<Provider> email(MessageProperties config, boolean devAllowed) {
        List<Provider> found = new ArrayList<>();
        for (MessageProperties.Smtp server : config.email()) {
            if (server.login() && (blank(server.username()) || blank(server.password()))) {
                continue;
            }
            if (!server.tls()) {
                onlyIn(devAllowed, server.name(), "its mails travel unencrypted");
            }
            found.add(new SmtpEmail(server, config.from(), config.timeout()));
        }
        return atLeastOne("email", found);
    }

    private static void onlyIn(boolean devAllowed, String name, String why) {
        if (!devAllowed) {
            throw new IllegalStateException("The message provider '" + name + "' is for development only (" + why + "). Configure a real one, "
                    + "or set uber.auth.dev-integrations-allowed=true (local development only).");
        }
    }

    private static List<Provider> atLeastOne(String channel, List<Provider> found) {
        if (found.isEmpty()) {
            throw new IllegalStateException("No provider in uber.messages." + channel + " has a login: nobody would get a code");
        }
        return List.copyOf(found);
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }
}
