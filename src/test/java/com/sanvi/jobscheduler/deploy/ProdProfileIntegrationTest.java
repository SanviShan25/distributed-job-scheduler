package com.sanvi.jobscheduler.deploy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.sanvi.jobscheduler.pulsecheck.PulseCheckProperties;
import com.sanvi.jobscheduler.schedule.ScheduleRunner;
import com.sanvi.jobscheduler.support.TestcontainersConfiguration;
import com.sanvi.jobscheduler.worker.WorkerLoop;

/**
 * The production setup: api, worker and prod profiles in one process on one port, served by a real Tomcat (the
 * proxy-header handling lives in Tomcat's RemoteIpValve, which MockMvc doesn't have). "prod" is last, as on Render,
 * so it overrides the test profile's settings too.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT, properties = {
    "pulsecheck.app.base-url=https://pulsecheck-demo.onrender.com",
    "pulsecheck.email.provider=resend",
    "pulsecheck.email.resend.api-key=re_test_not_used",
    "security.api-keys=prod-test-key"})
@ActiveProfiles({"api", "worker", "test", "prod"})
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
@DirtiesContext
class ProdProfileIntegrationTest {
    private static final int PORT = freePort();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void port(DynamicPropertyRegistry registry) {
        registry.add("PORT", () -> PORT); // what Render sets
    }

    @Autowired ApplicationContext context;
    @Autowired PulseCheckProperties pulseCheck;

    @Test
    void apiAndWorkerRunInOneProcess() {
        assertThat(context.getBean(WorkerLoop.class).isRunning()).isTrue();
        assertThat(context.getBeansOfType(ScheduleRunner.class)).hasSize(1);
        assertThat(context.getEnvironment().getProperty("worker.concurrency")).isEqualTo("2");
    }

    @Test
    void healthIsOnTheMainPortAndSaysOnlyUpOrDown() throws Exception {
        HttpResponse<String> health = get("/actuator/health", Map.of());

        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body()).isEqualTo("{\"status\":\"UP\"}");
        assertThat(get("/actuator/health/db", Map.of()).statusCode()).isEqualTo(404);
        assertThat(get("/actuator/health/redis", Map.of()).statusCode()).isEqualTo(404);
    }

    @Test
    void metricsDocsAndOtherInternalsAreNotReachable() throws Exception {
        for (String path : new String[] {"/actuator/prometheus", "/actuator/metrics", "/actuator/env",
                "/actuator/info", "/actuator/beans", "/actuator/loggers", "/actuator/heapdump", "/actuator",
                "/swagger-ui.html", "/swagger-ui/index.html", "/v3/api-docs"}) {
            HttpResponse<String> response = get(path, Map.of());
            assertThat(response.statusCode()).as(path).isIn(401, 403, 404);
            // No metrics, OpenAPI document, configuration or Swagger UI page in the body.
            assertThat(response.body()).as(path)
                .doesNotContain("jvm_", "\"openapi\"", "propertySources", "<title>Swagger UI</title>");
        }
        // Not even with the API key.
        assertThat(get("/actuator/prometheus", Map.of("X-API-Key", "prod-test-key")).statusCode()).isEqualTo(404);
    }

    @Test
    void schedulerApiStillNeedsTheApiKey() throws Exception {
        assertThat(get("/jobs", Map.of()).statusCode()).isEqualTo(401);
        assertThat(get("/jobs", Map.of("X-API-Key", "wrong")).statusCode()).isEqualTo(401);
        assertThat(get("/jobs", Map.of("X-API-Key", "prod-test-key")).statusCode()).isEqualTo(200);
    }

    @Test
    void sessionCookieIsAlwaysSecure() {
        assertThat(pulseCheck.session().secureCookie()).isEqualTo(PulseCheckProperties.SecureCookie.ALWAYS);
    }

    /** The test request comes from 127.0.0.1, which Tomcat trusts as an internal proxy (like Render's). */
    @Test
    void clientIpAndSchemeComeFromTheTrustedProxysHeaders(CapturedOutput output) throws Exception {
        get("/api/config", Map.of("X-Forwarded-For", "203.0.113.9", "X-Forwarded-Proto", "https"));

        assertThat(output.getOut()).contains("GET /api/config 200").contains("ip=203.0.113.9")
            .contains("\"client\":{\"ip\":\"203.0.113.9\"},\"url\":{\"scheme\":\"https\"}");
    }

    /**
     * A client can put anything at the start of X-Forwarded-For; the proxy appends the address it really saw. The
     * app uses the right-most address that isn't a trusted proxy, so the spoofed one is ignored.
     */
    @Test
    void spoofedForwardedForEntriesAreIgnored(CapturedOutput output) throws Exception {
        get("/api/config?probe=spoof", Map.of("X-Forwarded-For", "198.51.100.66, 203.0.113.10"));

        assertThat(output.getOut()).contains("ip=203.0.113.10").doesNotContain("ip=198.51.100.66");
    }

    @Test
    void requestLogNeverContainsTheQueryString(CapturedOutput output) throws Exception {
        get("/verify-email?token=one-time-secret-token", Map.of());

        assertThat(output.getOut()).contains("GET /verify-email 200").doesNotContain("one-time-secret-token");
    }

    @Test
    void indexHtmlGetsAbsolutePublicUrls() throws Exception {
        String login = get("/login?next=/dashboard", Map.of()).body();
        assertThat(login)
            .contains("<link rel=\"canonical\" href=\"https://pulsecheck-demo.onrender.com/login\" />")
            .contains("<meta property=\"og:url\" content=\"https://pulsecheck-demo.onrender.com/login\" />")
            .contains("<meta property=\"og:image\" content=\"https://pulsecheck-demo.onrender.com/og-image.png\" />")
            .doesNotContain("next=");

        // "/" is forwarded to /index.html internally; its canonical URL is still "/".
        assertThat(get("/", Map.of()).body())
            .contains("<link rel=\"canonical\" href=\"https://pulsecheck-demo.onrender.com/\" />");
    }

    private static HttpResponse<String> get(String path, Map<String, String> headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + PORT + path));
        headers.forEach(request::header);
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
