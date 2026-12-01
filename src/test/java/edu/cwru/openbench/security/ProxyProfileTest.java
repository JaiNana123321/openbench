package edu.cwru.openbench.security;

import static edu.cwru.openbench.TestData.unique;
import static org.assertj.core.api.Assertions.assertThat;

import edu.cwru.openbench.PostgresTest;
import edu.cwru.openbench.TestData;
import edu.cwru.openbench.common.Role;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Real HTTP requests exercise Tomcat's RemoteIpValve, which MockMvc bypasses. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "openbench.jobs.enabled=false", "openbench.sign-in-throttle.address-failures=2",
        "openbench.sign-in-throttle.first-backoff=15m"})
@ActiveProfiles({"prod", "proxy"})
abstract class ProxyProfileTest {

    @LocalServerPort
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PostgresTest.POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.password", () -> "openbench_app");
        registry.add("spring.flyway.user", PostgresTest.POSTGRES::getUsername);
        registry.add("spring.flyway.password", PostgresTest.POSTGRES::getPassword);
    }

    HttpResponse<String> signedOut(String address) throws Exception {
        return client.send(request("/api/me", address).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> signIn(String address, String username, String password) throws Exception {
        String xsrf = cookie(signedOut(address), "XSRF-TOKEN");
        String form = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        return client.send(request("/api/login", address)
                .header("Cookie", xsrf.substring(0, xsrf.indexOf(';')))
                .header("X-XSRF-TOKEN", xsrf.substring("XSRF-TOKEN=".length(), xsrf.indexOf(';')))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
    }

    void failsSignIn(String address) throws Exception {
        HttpResponse<String> response = signIn(address, unique("wrong-password"), "wrong");
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("BAD_CREDENTIALS");
    }

    void isThrottled(String address) throws Exception {
        // A different username each time proves that the address limit, not the username limit, acts.
        HttpResponse<String> response = signIn(address, unique("throttled"), "wrong");
        assertThat(response.statusCode()).isEqualTo(429);
        assertThat(response.body()).contains("SIGN_IN_THROTTLED");
        assertThat(response.headers().firstValue("Retry-After")).isPresent();
    }

    static String createAMember() {
        var owner = new DriverManagerDataSource(PostgresTest.POSTGRES.getJdbcUrl(),
                PostgresTest.POSTGRES.getUsername(), PostgresTest.POSTGRES.getPassword());
        TestData data = new TestData(new JdbcTemplate(owner));
        String username = unique("proxy-manager");
        data.member(data.team(unique("Proxy team")), username, Role.MANAGER);
        return username;
    }

    static String cookie(HttpResponse<?> response, String name) {
        return response.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith(name + "=")).reduce((first, second) -> second)
                .orElseThrow(() -> new AssertionError("No " + name + " cookie"));
    }

    private HttpRequest.Builder request(String path, String address) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-For", address)
                .header("X-Forwarded-Proto", "https");
    }
}
