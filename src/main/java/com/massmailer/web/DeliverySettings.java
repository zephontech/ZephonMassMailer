package com.massmailer.web;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class DeliverySettings {
    private final Snapshot defaults;
    private final String smtpUsername;
    private final String smtpPassword;
    private final java.util.List<String> redirectTo;

    DeliverySettings(
            @Value("${massmailer.smtp.host:}") String host,
            @Value("${massmailer.smtp.port:25}") int port,
            @Value("${massmailer.smtp.username:}") String username,
            @Value("${massmailer.smtp.password:}") String password,
            @Value("${massmailer.smtp.auth:}") Boolean auth,
            @Value("${massmailer.smtp.starttls:false}") boolean tls,
            @Value("${massmailer.from-email:}") String from,
            @Value("${massmailer.delivery-disabled:false}") boolean disabled,
            @Value("${massmailer.redirect-to:}") String redirect,
            @Value("${massmailer.signing-enabled:false}") boolean signing,
            @Value("${massmailer.max-per-hour:5000}") int hourly,
            @Value("${massmailer.max-per-day:100000}") int daily) {
        if (hourly < 1 || daily < 1 || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid sending limits or SMTP port.");
        }
        if (!from.isBlank()) validateEmail(from.trim());
        redirectTo = redirect.isBlank() ? java.util.List.of()
                : java.util.Arrays.stream(redirect.split(",", -1)).map(String::trim).toList();
        redirectTo.forEach(DeliverySettings::validateEmail);
        smtpUsername = username.trim();
        smtpPassword = password;
        boolean useAuth = auth == null ? !username.isBlank() : auth;
        boolean ready = !disabled && !host.isBlank() && !from.isBlank()
                && (!useAuth || (!username.isBlank() && !password.isEmpty()));
        defaults = new Snapshot(from.trim(), host.trim(), port, hourly, daily, ready, disabled,
                !redirectTo.isEmpty(), signing, true, useAuth, tls, "");
    }

    java.util.List<String> redirectTo() { return redirectTo; }
    int maxPerHour() { return defaults.maxPerHour(); }
    int maxPerDay() { return defaults.maxPerDay(); }
    String smtpUsername() { return smtpUsername; }
    String smtpPassword() { return smtpPassword; }
    boolean smtpConfigured() { return defaults.smtpConfigured(); }

    Snapshot snapshot(String node) {
        return new Snapshot(defaults.fromEmail(), defaults.smtpHost(), defaults.smtpPort(),
                maxPerHour(), maxPerDay(), smtpConfigured(), defaults.allEmailsDisabled(),
                defaults.overrideEnabled(), defaults.signingEnabled(), true, defaults.smtpAuthEnabled(),
                defaults.startTlsEnabled(), node == null ? "" : node);
    }

    static void validateEmail(String email) {
        if (email == null || email.isBlank()) {
            throw new IllegalArgumentException("Use one bare email address per row.");
        }
        try {
            InternetAddress address = new InternetAddress(email, true);
            address.validate();
            if (email.length() > 320 || address.isGroup() || !email.equals(address.getAddress())) {
                throw new AddressException();
            }
        } catch (AddressException exception) {
            throw new IllegalArgumentException("Use one bare email address per row.");
        }
    }

    record Snapshot(
            String fromEmail,
            String smtpHost,
            int smtpPort,
            int maxPerHour,
            int maxPerDay,
            boolean smtpConfigured,
            boolean allEmailsDisabled,
            boolean overrideEnabled,
            boolean signingEnabled,
            boolean htmlEnabled,
            boolean smtpAuthEnabled,
            boolean startTlsEnabled,
            String workerNode) {
    }
}
