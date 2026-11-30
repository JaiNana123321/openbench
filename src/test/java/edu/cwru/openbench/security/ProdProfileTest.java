package edu.cwru.openbench.security;

import static edu.cwru.openbench.TestData.unique;
import static org.assertj.core.api.Assertions.assertThat;

import edu.cwru.openbench.PostgresTest;
import edu.cwru.openbench.TestData;
import edu.cwru.openbench.common.Role;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The {@code prod} profile over real TLS: the embedded Tomcat on a random port with a keystore made
 * for this run, called by an HTTPS client that trusts only that certificate. The application connects
 * as {@code openbench_app} and Flyway as the schema owner, against the shared test database.
 */
@DisplayName("SE-https: the prod profile serves HTTPS with a Secure session cookie and HSTS")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "openbench.jobs.enabled=false")
@ActiveProfiles("prod")
class ProdProfileTest {

    /** A throwaway password for a keystore that exists only for this run. */
    private static final String KEYSTORE_PASSWORD = "test-only-keystore-password";

    private static Path keystore;

    @LocalServerPort
    private int port;

    @Autowired
    private DataSource dataSource;

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) throws IOException, InterruptedException {
        keystore = selfSignedKeystore();
        // What the environment variables of application-prod.yaml supply in production.
        registry.add("OPENBENCH_TLS_KEYSTORE", () -> keystore.toUri().toString());
        registry.add("OPENBENCH_TLS_KEYSTORE_PASSWORD", () -> KEYSTORE_PASSWORD);
        registry.add("spring.datasource.url", PostgresTest.POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.password", () -> "openbench_app");
        registry.add("spring.flyway.user", PostgresTest.POSTGRES::getUsername);
        registry.add("spring.flyway.password", PostgresTest.POSTGRES::getPassword);
    }

    /** A Manager written as the schema owner; the context has migrated the database by now. */
    private static String createAMember() {
        DataSource owner = new DriverManagerDataSource(
                PostgresTest.POSTGRES.getJdbcUrl(), PostgresTest.POSTGRES.getUsername(), PostgresTest.POSTGRES.getPassword());
        TestData data = new TestData(new JdbcTemplate(owner));
        String username = unique("alice");
        data.member(data.team(unique("Platform")), username, Role.MANAGER);
        return username;
    }

    @Test
    void connectsAsTheApplicationRole() {
        assertThat(new JdbcTemplate(dataSource).queryForObject("SELECT current_user", String.class))
                .isEqualTo("openbench_app");
    }

    @Test
    void sendsHstsAndASecureSessionCookieOverHttps() throws Exception {
        String username = createAMember();
        HttpClient client = HttpClient.newBuilder().sslContext(trustingTheTestCertificate()).build();

        HttpResponse<String> signedOut = client.send(request("/api/me").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(signedOut.statusCode()).isEqualTo(401);
        assertThat(signedOut.headers().firstValue("Strict-Transport-Security"))
                .hasValueSatisfying(hsts -> assertThat(hsts).contains("max-age="));
        String xsrfCookie = cookie(signedOut, "XSRF-TOKEN");
        assertThat(xsrfCookie).contains("Secure");
        String token = xsrfCookie.substring("XSRF-TOKEN=".length(), xsrfCookie.indexOf(';'));

        String form = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8) + "&password=" + TestData.PASSWORD;
        HttpResponse<String> signedIn = client.send(request("/api/login")
                .header("Cookie", "XSRF-TOKEN=" + token)
                .header("X-XSRF-TOKEN", token)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(signedIn.statusCode()).isEqualTo(200);
        assertThat(signedIn.headers().firstValue("Strict-Transport-Security")).isPresent();
        String sessionCookie = cookie(signedIn, "JSESSIONID");
        assertThat(sessionCookie).contains("; Secure").contains("; HttpOnly").contains("SameSite=Lax");

        // Swagger UI is off: its path is an unknown /api path, 404 to a signed-in Member.
        String session = sessionCookie.substring(0, sessionCookie.indexOf(';'));
        HttpResponse<String> docs = client.send(request("/api/docs/ui").header("Cookie", session).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(docs.statusCode()).isEqualTo(404);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("https://localhost:" + port + path));
    }

    /** The Set-Cookie header that sets this cookie. */
    private static String cookie(HttpResponse<?> response, String name) {
        List<String> cookies = response.headers().allValues("Set-Cookie");
        return cookies.stream().filter(c -> c.startsWith(name + "=")).reduce((first, second) -> second)
                .orElseThrow(() -> new AssertionError("No " + name + " cookie in " + cookies));
    }

    /** A self-signed certificate for localhost, made with the JDK's keytool as the README describes. */
    private static Path selfSignedKeystore() throws IOException, InterruptedException {
        Path directory = Files.createTempDirectory("openbench-test-tls");
        Path file = directory.resolve("test-only-localhost.p12");
        Process keytool = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "openbench", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=localhost", "-ext", "san=dns:localhost,ip:127.0.0.1", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", file.toString(), "-storepass", KEYSTORE_PASSWORD)
                .redirectErrorStream(true)
                .start();
        String output = new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!keytool.waitFor(60, TimeUnit.SECONDS) || keytool.exitValue() != 0) {
            throw new IllegalStateException("keytool failed: " + output);
        }
        file.toFile().deleteOnExit();
        directory.toFile().deleteOnExit();
        return file;
    }

    private static SSLContext trustingTheTestCertificate() throws IOException, GeneralSecurityException {
        KeyStore server = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            server.load(in, KEYSTORE_PASSWORD.toCharArray());
        }
        Certificate certificate = server.getCertificate("openbench");
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("openbench", certificate);
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        return context;
    }
}
