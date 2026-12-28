package com.uber.auth.message;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;

import java.time.Duration;
import java.util.Properties;

/** A mail server: Brevo for real inboxes, Mailpit on this machine. */
class SmtpEmail implements Provider {

    private final String name;
    private final String from;
    private final boolean encrypted;
    private final JavaMailSenderImpl sender = new JavaMailSenderImpl();

    SmtpEmail(MessageProperties.Smtp config, String from, Duration timeout) {
        this.name = config.name();
        this.from = from;
        this.encrypted = config.tls();
        sender.setHost(config.host());
        sender.setPort(config.port());
        sender.setDefaultEncoding("UTF-8");
        Properties mail = sender.getJavaMailProperties();
        // The library waits for ever by default, for each of the three.
        for (String limit : new String[]{"connectiontimeout", "timeout", "writetimeout"}) {
            mail.put("mail.smtp." + limit, String.valueOf(timeout.toMillis()));
        }
        mail.put("mail.smtp.localhost", "core-platform");   // instead of asking the DNS for this machine's name on every mail
        // Encrypted from the first byte. "Encrypt if the server offers it" is something an attacker in between can switch off.
        mail.put("mail.smtp.ssl.enable", String.valueOf(config.tls()));
        mail.put("mail.smtp.ssl.checkserveridentity", "true");
        if (config.login()) {
            sender.setUsername(config.username());
            sender.setPassword(config.password());
            mail.put("mail.smtp.auth", "true");
        }
    }

    @Override
    public String name() {
        return name;
    }

    /** Without encryption only Mailpit, on this machine or beside it ({@link Providers} lets no other in). */
    @Override
    public boolean staysHere() {
        return !encrypted;
    }

    @Override
    public void send(String address, String subject, String text) throws Failed {
        try {
            MimeMessage mail = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mail, "UTF-8");
            helper.setFrom(from);
            helper.setTo(address);
            helper.setSubject(subject);
            helper.setText(text);
            mail.setHeader("Auto-Submitted", "auto-generated");   // no "out of office" answers
            sender.send(mail);
        } catch (MailException | MessagingException e) {
            throw new Failed(e.getClass().getSimpleName());
        }
    }
}
