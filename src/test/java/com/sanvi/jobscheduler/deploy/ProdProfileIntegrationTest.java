package com.sanvi.jobscheduler.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.valves.RemoteIpValve;
import org.apache.catalina.valves.ValveBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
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
    private static final String REQUEST_LOGGER = "com.sanvi.jobscheduler.web.RequestLogFilter";
    /** Logged requests sent by the current test; OutputCaptureExtension also captures per test. */
    private static int requestsSent;

    @BeforeEach
    void resetRequestCount() {
        requestsSent = 0;
    }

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

        assertThat(logAfterRequests(output)).contains("GET /api/config 200").contains("ip=203.0.113.9")
            .contains("\"client\":{\"ip\":\"203.0.113.9\"},\"url\":{\"scheme\":\"https\"}");
    }

    /**
     * A client can put anything at the start of X-Forwarded-For; the proxy appends the address it really saw. The
     * app uses the right-most address that isn't a trusted proxy, so the spoofed one is ignored.
     */
    @Test
    void spoofedForwardedForEntriesAreIgnored(CapturedOutput output) throws Exception {
        get("/api/config?probe=spoof", Map.of("X-Forwarded-For", "198.51.100.66, 203.0.113.10"));

        assertThat(logAfterRequests(output)).contains("ip=203.0.113.10").doesNotContain("ip=198.51.100.66");
    }

    /**
     * On Render the chain is browser → Cloudflare → Render's load balancer → app. Cloudflare appends the browser's
     * address, the load balancer appends the Cloudflare edge's, and the load balancer is the TCP peer (here:
     * 127.0.0.1, an internal proxy). Seen live: without trusting Cloudflare, the app took the edge for the client.
     */
    @Test
    void realClientBehindCloudflareAndRenderIsTheClientIp(CapturedOutput output) throws Exception {
        get("/api/config", Map.of("X-Forwarded-For", "203.0.113.21, 172.68.174.50", "X-Forwarded-Proto", "https"));
        get("/api/config", Map.of("X-Forwarded-For", "2001:db8::21, 2a06:98c1:3120::3"));

        assertThat(logAfterRequests(output)).contains("ip=203.0.113.21").contains("ip=2001:db8::21")
            .doesNotContain("ip=172.68.174.50").doesNotContain("ip=2a06:98c1:3120::3");
    }

    /**
     * What a client writes into X-Forwarded-For arrives in front of the address Cloudflare saw, so it is never
     * reached, even when it is a Cloudflare address itself (which would otherwise be skipped as trusted).
     */
    @Test
    void spoofedForwardedForBehindCloudflareIsIgnored(CapturedOutput output) throws Exception {
        get("/api/config", Map.of("X-Forwarded-For", "198.51.100.66, 203.0.113.22, 172.68.175.59"));
        get("/api/config", Map.of("X-Forwarded-For", "172.64.1.1, 203.0.113.23, 172.68.174.207"));
        get("/api/config", Map.of("X-Forwarded-For", "10.0.0.5, 203.0.113.24, 172.68.174.207"));

        assertThat(logAfterRequests(output)).contains("ip=203.0.113.22", "ip=203.0.113.23", "ip=203.0.113.24")
            .doesNotContain("ip=198.51.100.66").doesNotContain("ip=172.64.1.1").doesNotContain("ip=10.0.0.5");
    }

    /**
     * Proxy headers count only when the TCP peer is a proxy. A peer that is neither internal nor Cloudflare (e.g.
     * someone reaching the app directly) is itself the client, whatever its X-Forwarded-For says. Our test client
     * always connects from 127.0.0.1, so this runs a copy of the app's configured RemoteIpValve directly.
     */
    @Test
    void forwardedForFromAnUntrustedPeerIsIgnored() throws Exception {
        assertThat(clientIpSeenByTomcat("198.51.100.200", "203.0.113.25")).isEqualTo("198.51.100.200");
        assertThat(clientIpSeenByTomcat("198.51.100.200", "203.0.113.25, 172.68.174.50")).isEqualTo("198.51.100.200");
        // For contrast, with the same configuration: Render's load balancer (internal) and a Cloudflare edge
        // connecting directly are proxies, so the header is used.
        assertThat(clientIpSeenByTomcat("10.201.3.4", "203.0.113.25, 172.68.174.50")).isEqualTo("203.0.113.25");
        assertThat(clientIpSeenByTomcat("172.68.174.50", "203.0.113.25")).isEqualTo("203.0.113.25");
    }

    @Test
    void cloudflareRangesAreConfiguredForIpv4AndIpv6() {
        RemoteIpValve valve = configuredRemoteIpValve();
        assertThat(valve.getTrustedProxies()).contains("172.64.0.0/13", "104.16.0.0/13", "2606:4700::/32",
            "2a06:98c0::/29");
    }

    private String clientIpSeenByTomcat(String peer, String forwardedFor) throws Exception {
        RemoteIpValve configured = configuredRemoteIpValve();
        RemoteIpValve valve = new RemoteIpValve(); // a copy: the running one must not get a new "next" valve
        valve.setInternalProxies(configured.getInternalProxies());
        valve.setTrustedProxies(configured.getTrustedProxies());
        valve.setRemoteIpHeader(configured.getRemoteIpHeader());
        valve.setProtocolHeader(configured.getProtocolHeader());
        AtomicReference<String> seen = new AtomicReference<>();
        valve.setNext(new ValveBase() {
            @Override
            public void invoke(Request request, Response response) {
                seen.set(request.getRemoteAddr());
            }
        });
        Tomcat tomcat = ((TomcatWebServer) ((ServletWebServerApplicationContext) context).getWebServer()).getTomcat();
        Request request = new Request(tomcat.getConnector(), new org.apache.coyote.Request());
        request.setRemoteAddr(peer);
        request.setRemoteHost(peer);
        request.getCoyoteRequest().getMimeHeaders().addValue("X-Forwarded-For").setString(forwardedFor);
        valve.invoke(request, new Response(new org.apache.coyote.Response()));
        return seen.get();
    }

    private RemoteIpValve configuredRemoteIpValve() {
        Tomcat tomcat = ((TomcatWebServer) ((ServletWebServerApplicationContext) context).getWebServer()).getTomcat();
        return Arrays.stream(tomcat.getEngine().getPipeline().getValves())
            .filter(RemoteIpValve.class::isInstance).map(RemoteIpValve.class::cast)
            .findFirst().orElseThrow(() -> new AssertionError("no RemoteIpValve: forward headers are not handled"));
    }

    @Test
    void requestLogNeverContainsTheQueryString(CapturedOutput output) throws Exception {
        get("/verify-email?token=one-time-secret-token", Map.of());

        assertThat(logAfterRequests(output)).contains("GET /verify-email 200").doesNotContain("one-time-secret-token");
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

    /**
     * The request log line is written after the response has been sent, so the client can see the response a moment
     * before the line appears: wait until every request made so far has been logged.
     */
    private static String logAfterRequests(CapturedOutput output) {
        await().atMost(Duration.ofSeconds(5)).until(() -> countOf(output.getOut(), "\"logger\":\"" + REQUEST_LOGGER)
            >= requestsSent);
        return output.getOut();
    }

    private static int countOf(String text, String part) {
        int count = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + 1)) {
            count++;
        }
        return count;
    }

    private static HttpResponse<String> get(String path, Map<String, String> headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + PORT + path));
        headers.forEach(request::header);
        HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (!path.startsWith("/actuator/health")) {
            requestsSent++; // counted per test method (reset below); health checks aren't logged
        }
        return response;
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
