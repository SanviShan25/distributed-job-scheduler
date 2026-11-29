package com.sanvi.jobscheduler.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.mock.env.MockEnvironment;

class PlatformEnvironmentPostProcessorTest {

    @Test
    void rendersPostgresUrlBecomesJdbcUrlUserAndPassword() {
        Map<String, String> settings = PlatformEnvironmentPostProcessor.jdbcSettings(
            "postgresql://pulsecheck_user:s3cr3t@dpg-abc123-a:5432/pulsecheck_xyz");

        assertThat(settings).containsExactly(
            Map.entry("DB_URL", "jdbc:postgresql://dpg-abc123-a:5432/pulsecheck_xyz"),
            Map.entry("DB_USER", "pulsecheck_user"),
            Map.entry("DB_PASSWORD", "s3cr3t"));
    }

    @Test
    void postgresSchemeWithoutPortAndWithParametersIsAccepted() {
        Map<String, String> settings = PlatformEnvironmentPostProcessor.jdbcSettings(
            "postgres://u:p@db.example.com/jobs?sslmode=require");

        assertThat(settings.get("DB_URL")).isEqualTo("jdbc:postgresql://db.example.com/jobs?sslmode=require");
    }

    @Test
    void percentEncodedCredentialsAreDecodedAndPlusStaysPlus() {
        Map<String, String> settings = PlatformEnvironmentPostProcessor.jdbcSettings(
            "postgresql://us%40er:p%3Aa%2Fss+word@host:5432/db");

        assertThat(settings.get("DB_USER")).isEqualTo("us@er");
        assertThat(settings.get("DB_PASSWORD")).isEqualTo("p:a/ss+word");
    }

    @Test
    void jdbcUrlIsUsedAsItIs() {
        assertThat(PlatformEnvironmentPostProcessor.jdbcSettings("jdbc:postgresql://h:5432/db"))
            .containsExactly(Map.entry("DB_URL", "jdbc:postgresql://h:5432/db"));
    }

    @Test
    void badUrlsFailWithoutRevealingThePassword() {
        assertThatThrownBy(() -> PlatformEnvironmentPostProcessor.jdbcSettings("mysql://u:hunter2@h/db"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageNotContaining("hunter2");
        assertThatThrownBy(() -> PlatformEnvironmentPostProcessor.jdbcSettings("postgresql://u:hunter2@h"))
            .hasMessageContaining("database")
            .hasMessageNotContaining("hunter2");
        assertThatThrownBy(() -> PlatformEnvironmentPostProcessor.jdbcSettings("postgresql://u:hun ter2@h/db"))
            .hasMessage("DATABASE_URL is not a valid URL");
    }

    @Test
    void redisUrlsWithAndWithoutTlsAndPassword() {
        assertThat(PlatformEnvironmentPostProcessor.redisUrl("redis://red-abc123:6379"))
            .isEqualTo("redis://red-abc123:6379");
        assertThat(PlatformEnvironmentPostProcessor.redisUrl("rediss://default:pw@oregon-keyvalue.render.com:6379"))
            .isEqualTo("rediss://default:pw@oregon-keyvalue.render.com:6379");
        assertThatThrownBy(() -> PlatformEnvironmentPostProcessor.redisUrl("http://default:pw@host:6379"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageNotContaining("pw");
    }

    @Test
    void derivesEverythingFromRenderStyleVariables() {
        MockEnvironment env = new MockEnvironment()
            .withProperty("DATABASE_URL", "postgresql://u:p@dpg-1:5432/db")
            .withProperty("REDIS_URL", "redis://red-1:6379")
            .withProperty("RENDER_EXTERNAL_URL", "https://pulsecheck.onrender.com/");

        assertThat(PlatformEnvironmentPostProcessor.derive(env)).containsOnly(
            Map.entry("DB_URL", "jdbc:postgresql://dpg-1:5432/db"),
            Map.entry("DB_USER", "u"),
            Map.entry("DB_PASSWORD", "p"),
            Map.entry("spring.data.redis.url", "redis://red-1:6379"),
            Map.entry("PULSECHECK_APP_BASE_URL", "https://pulsecheck.onrender.com"));
    }

    @Test
    void explicitDbUrlTurnsTheDatabaseUrlTranslationOff() {
        MockEnvironment env = new MockEnvironment()
            .withProperty("DATABASE_URL", "postgresql://u:p@dpg-1:5432/db")
            .withProperty("DB_URL", "jdbc:postgresql://elsewhere/db");

        assertThat(PlatformEnvironmentPostProcessor.derive(env)).isEmpty();
    }

    @Test
    void nothingIsAddedWithoutPlatformVariables() {
        assertThat(PlatformEnvironmentPostProcessor.derive(new MockEnvironment())).isEmpty();
    }

    @Test
    void explicitSettingsWinOverDerivedOnes() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("explicit", Map.of(
            "RENDER_EXTERNAL_URL", "https://pulsecheck.onrender.com",
            "PULSECHECK_APP_BASE_URL", "https://status.example.com",
            "DATABASE_URL", "postgresql://u:p@dpg-1/db",
            "DB_PASSWORD", "from-explicit")));

        new PlatformEnvironmentPostProcessor().postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("PULSECHECK_APP_BASE_URL")).isEqualTo("https://status.example.com");
        assertThat(env.getProperty("DB_PASSWORD")).isEqualTo("from-explicit");
        assertThat(env.getProperty("DB_URL")).isEqualTo("jdbc:postgresql://dpg-1/db");
        assertThat(env.getPropertySources().stream().reduce((a, b) -> b).orElseThrow().getName())
            .isEqualTo(PlatformEnvironmentPostProcessor.PROPERTY_SOURCE_NAME);
    }
}
