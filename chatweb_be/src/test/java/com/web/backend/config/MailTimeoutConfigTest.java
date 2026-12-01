package com.web.backend.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.mail.MailSenderAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MailTimeoutConfigTest {
    @ParameterizedTest
    @ValueSource(strings = {"dev", "prod"})
    void profileMailSenderReceivesConfiguredFiniteTimeouts(String profile) {
        mailContext(profile).run(context -> {
            assertThat(context).hasSingleBean(JavaMailSenderImpl.class);
            assertThat(context.getBean(JavaMailSenderImpl.class).getJavaMailProperties())
                    .containsEntry("mail.smtp.connectiontimeout", "5000")
                    .containsEntry("mail.smtp.timeout", "10000")
                    .containsEntry("mail.smtp.writetimeout", "10000");
        });
    }

    @Test
    void deploymentCanOverrideEachTimeout() {
        mailContext("prod").withPropertyValues(
                "MAIL_SMTP_CONNECTION_TIMEOUT_MS=7000",
                "MAIL_SMTP_READ_TIMEOUT_MS=12000",
                "MAIL_SMTP_WRITE_TIMEOUT_MS=15000")
                .run(context -> assertThat(context.getBean(JavaMailSenderImpl.class).getJavaMailProperties())
                        .containsEntry("mail.smtp.connectiontimeout", "7000")
                        .containsEntry("mail.smtp.timeout", "12000")
                        .containsEntry("mail.smtp.writetimeout", "15000"));
    }

    @Test
    void anUnresponsiveLocalSmtpServerDoesNotBlockTheWorkerIndefinitely() throws Exception {
        try (ServerSocket smtp = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                var worker = Executors.newSingleThreadExecutor()) {
            smtp.setSoTimeout(3000);
            mailContext("prod").withPropertyValues(
                    "spring.mail.host=127.0.0.1",
                    "spring.mail.port=" + smtp.getLocalPort(),
                    "spring.mail.properties.mail.smtp.auth=false",
                    "spring.mail.properties.mail.smtp.starttls.enable=false",
                    "MAIL_SMTP_CONNECTION_TIMEOUT_MS=500",
                    "MAIL_SMTP_READ_TIMEOUT_MS=200",
                    "MAIL_SMTP_WRITE_TIMEOUT_MS=500")
                    .run(context -> {
                        var sender = context.getBean(JavaMailSenderImpl.class);
                        SimpleMailMessage message = new SimpleMailMessage();
                        message.setFrom("sender@example.invalid");
                        message.setTo("recipient@example.invalid");
                        message.setSubject("Local timeout test");
                        message.setText("Not delivered to an external SMTP server");
                        var sending = worker.submit(() -> sender.send(message));

                        try (Socket peer = smtp.accept()) {
                            assertThat(peer.isConnected()).isTrue();
                            assertThatThrownBy(() -> sending.get(3, TimeUnit.SECONDS))
                                    .isInstanceOf(ExecutionException.class)
                                    .hasCauseInstanceOf(MailSendException.class)
                                    .hasRootCauseInstanceOf(SocketTimeoutException.class);
                        }
                    });
        }
    }

    private ApplicationContextRunner mailContext(String profile) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(MailSenderAutoConfiguration.class))
                .withInitializer(context -> {
                    var loader = new YamlPropertySourceLoader();
                    try {
                        for (String file : new String[]{"application.yml", "application-" + profile + ".yml"}) {
                            loader.load(file, new ClassPathResource(file))
                                    .forEach(source -> context.getEnvironment().getPropertySources().addLast(source));
                        }
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                })
                .withPropertyValues(
                        "spring.mail.host=smtp.example.invalid",
                        "spring.mail.username=mailer",
                        "spring.mail.password=test-only",
                        "spring.mail.test-connection=false",
                        "MAIL_SMTP_CONNECTION_TIMEOUT_MS=5000",
                        "MAIL_SMTP_READ_TIMEOUT_MS=10000",
                        "MAIL_SMTP_WRITE_TIMEOUT_MS=10000");
    }
}
