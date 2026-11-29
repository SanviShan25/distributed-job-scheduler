package com.sanvi.jobscheduler.pulsecheck.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.session.data.redis.config.ConfigureNotifyKeyspaceEventsAction;
import org.springframework.session.data.redis.config.ConfigureRedisAction;

import lombok.extern.slf4j.Slf4j;

/**
 * The indexed Redis session repository turns on Redis keyspace notifications at startup ({@code CONFIG SET
 * notify-keyspace-events}), so it hears about expired sessions and can drop them from the per-user index. Some
 * managed Redis/Valkey services refuse {@code CONFIG}. Spring Session would then fail the whole startup; this
 * tries the same thing and, if Redis refuses, logs a warning and carries on.
 *
 * <p>Without the notifications nothing user-visible changes: sessions still expire through their Redis TTL, and
 * logging out, password resets and account deletion delete sessions directly. Only the per-user index keeps ids
 * of expired sessions a little longer (a few bytes each).
 */
@Configuration(proxyBeanMethods = false)
@Slf4j
public class SessionKeyspaceEventsConfig {

    /** Replaces Spring Boot's own (it backs off when one exists). */
    @Bean
    ConfigureRedisAction configureRedisAction() {
        ConfigureRedisAction delegate = new ConfigureNotifyKeyspaceEventsAction();
        return connection -> {
            try {
                delegate.configure(connection);
            } catch (RuntimeException e) {
                log.warn("Redis refused CONFIG for keyspace notifications ({}); continuing without them. Sessions "
                    + "still expire normally.", e.getClass().getSimpleName());
            }
        };
    }
}
