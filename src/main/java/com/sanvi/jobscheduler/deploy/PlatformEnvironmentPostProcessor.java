package com.sanvi.jobscheduler.deploy;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertyResolver;

/**
 * Translates the connection settings a hosting platform provides (Render, and most others) into the ones this
 * app reads, so the same image runs unchanged on any host:
 * <ul>
 *   <li>{@code DATABASE_URL} ({@code postgresql://user:password@host:port/db?params}, also {@code postgres://})
 *       becomes {@code DB_URL} ({@code jdbc:postgresql://host:port/db?params}), {@code DB_USER} and
 *       {@code DB_PASSWORD}. A {@code jdbc:} value is used as it is.</li>
 *   <li>{@code REDIS_URL} ({@code redis://} or, with TLS, {@code rediss://}, optionally with
 *       {@code user:password@}) becomes {@code spring.data.redis.url}, which takes precedence over
 *       {@code REDIS_HOST}/{@code REDIS_PORT}/{@code REDIS_PASSWORD}.</li>
 *   <li>{@code RENDER_EXTERNAL_URL} (the service's public {@code https://…onrender.com} address, set by Render)
 *       becomes {@code PULSECHECK_APP_BASE_URL}, the address used in email links, the canonical URL and
 *       {@code og:image}.</li>
 * </ul>
 * The derived values go into a property source of the <em>lowest</em> priority, so anything set explicitly
 * ({@code DB_URL}, {@code PULSECHECK_APP_BASE_URL}, {@code SPRING_DATA_REDIS_URL}, …) always wins. An explicit
 * {@code DB_URL} turns the {@code DATABASE_URL} translation off entirely, so user and password are never mixed
 * from two sources. Error messages never contain the URLs, which hold passwords.
 */
public class PlatformEnvironmentPostProcessor implements EnvironmentPostProcessor {
    static final String PROPERTY_SOURCE_NAME = "platformConnectionSettings";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> derived = derive(environment);
        if (!derived.isEmpty()) {
            environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME, derived));
        }
    }

    static Map<String, Object> derive(PropertyResolver env) {
        Map<String, Object> derived = new LinkedHashMap<>();
        String databaseUrl = env.getProperty("DATABASE_URL");
        if (hasText(databaseUrl) && !hasText(env.getProperty("DB_URL"))) {
            derived.putAll(jdbcSettings(databaseUrl.trim()));
        }
        String redisUrl = env.getProperty("REDIS_URL");
        if (hasText(redisUrl)) {
            derived.put("spring.data.redis.url", redisUrl(redisUrl.trim()));
        }
        String externalUrl = env.getProperty("RENDER_EXTERNAL_URL");
        if (hasText(externalUrl)) {
            derived.put("PULSECHECK_APP_BASE_URL", stripTrailingSlash(externalUrl.trim()));
        }
        return derived;
    }

    /** {@code postgres(ql)://user:password@host:port/db?params} → {@code DB_URL}, {@code DB_USER}, {@code DB_PASSWORD}. */
    static Map<String, String> jdbcSettings(String databaseUrl) {
        if (databaseUrl.startsWith("jdbc:")) {
            return Map.of("DB_URL", databaseUrl);
        }
        URI uri = parse(databaseUrl, "DATABASE_URL");
        String scheme = String.valueOf(uri.getScheme()).toLowerCase(Locale.ROOT);
        if (!scheme.equals("postgres") && !scheme.equals("postgresql")) {
            throw new IllegalStateException("DATABASE_URL must start with postgresql://, postgres:// or jdbc:postgresql://");
        }
        String host = uri.getHost();
        String database = uri.getRawPath() == null ? "" : uri.getRawPath().replaceFirst("^/", "");
        if (host == null || database.isEmpty()) {
            throw new IllegalStateException("DATABASE_URL must name a host and a database (postgresql://user:password@host:port/database)");
        }
        StringBuilder jdbc = new StringBuilder("jdbc:postgresql://").append(host);
        if (uri.getPort() != -1) {
            jdbc.append(':').append(uri.getPort());
        }
        jdbc.append('/').append(database);
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            jdbc.append('?').append(uri.getRawQuery()); // e.g. sslmode=require, which pgjdbc understands too
        }

        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("DB_URL", jdbc.toString());
        String userInfo = uri.getRawUserInfo();
        if (userInfo != null) {
            int colon = userInfo.indexOf(':');
            settings.put("DB_USER", decode(colon < 0 ? userInfo : userInfo.substring(0, colon)));
            if (colon >= 0) {
                settings.put("DB_PASSWORD", decode(userInfo.substring(colon + 1)));
            }
        }
        return settings;
    }

    static String redisUrl(String redisUrl) {
        URI uri = parse(redisUrl, "REDIS_URL");
        String scheme = String.valueOf(uri.getScheme()).toLowerCase(Locale.ROOT);
        if (!scheme.equals("redis") && !scheme.equals("rediss")) {
            throw new IllegalStateException("REDIS_URL must start with redis:// or rediss:// (TLS)");
        }
        if (uri.getHost() == null) {
            throw new IllegalStateException("REDIS_URL must name a host (redis://host:port)");
        }
        return redisUrl;
    }

    private static URI parse(String value, String name) {
        try {
            return new URI(value);
        } catch (URISyntaxException e) {
            // Not e.getMessage(): it quotes the input, password included.
            throw new IllegalStateException(name + " is not a valid URL");
        }
    }

    /** Percent-decoding for URL user info, where "+" is a literal plus (unlike in form data). */
    private static String decode(String raw) {
        return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
