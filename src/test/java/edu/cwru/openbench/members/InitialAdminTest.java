package edu.cwru.openbench.members;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import edu.cwru.openbench.BrowserSession;
import edu.cwru.openbench.OpenBenchApplication;
import edu.cwru.openbench.PostgresTest;
import edu.cwru.openbench.TestData;
import java.sql.DriverManager;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.Driver;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.GenericWebApplicationContext;

/** Real application starts, each on a separate PostgreSQL database in the shared container. */
@ExtendWith(OutputCaptureExtension.class)
class InitialAdminTest {

    private static final String PASSWORD = "first-start-2026";
    private static final String PREFIX = "OPENBENCH_INITIAL_ADMIN_";

    @Test
    void firstStartUsesDefaultsAndCanSignInAndAdminister() throws Exception {
        String url = emptyDatabase();
        try (var context = start(url, credentials())) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForMap("SELECT name, email, username, active, created_by FROM member"))
                    .containsEntry("name", "Administrator").containsEntry("email", "first@localhost")
                    .containsEntry("username", "first").containsEntry("active", true).containsEntry("created_by", null);
            assertThat(jdbc.queryForMap("SELECT name, created_by FROM team"))
                    .containsEntry("name", "Administration").containsEntry("created_by", null);
            assertThat(jdbc.queryForMap("SELECT role, created_by FROM member_role"))
                    .containsEntry("role", "ADMIN").containsEntry("created_by", null);
            String hash = jdbc.queryForObject("SELECT password_hash FROM member", String.class);
            assertThat(hash).startsWith("{bcrypt}").doesNotContain(PASSWORD);
            assertThat(context.getBean(PasswordEncoder.class).matches(PASSWORD, hash)).isTrue();
            assertThat(jdbc.queryForList("SELECT kind FROM admin_change ORDER BY id", String.class))
                    .containsExactly("TEAM_CREATED", "MEMBER_CREATED", "ROLE_GRANTED");
            assertThat(jdbc.queryForList("SELECT actor_id FROM admin_change", Long.class)).containsOnlyNulls();
            assertThat(jdbc.queryForMap("SELECT old_value, new_value FROM admin_change WHERE kind = 'ROLE_GRANTED'"))
                    .containsEntry("old_value", "MEMBER").containsEntry("new_value", "MEMBER, ADMIN");

            MockMvc mvc = mvc(context);
            BrowserSession admin = BrowserSession.signIn(mvc, "first", PASSWORD);
            mvc.perform(get("/api/me").with(admin)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.roles", hasItem("ADMIN")));
            mvc.perform(get("/api/admin/teams").with(admin)).andExpect(status().isOk());
            String body = mvc.perform(post("/api/admin/teams").with(admin)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Research\"}"))
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
            long team = ((Number) JsonPath.read(body, "$.id")).longValue();
            mvc.perform(post("/api/admin/members").with(admin).contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"name":"Second Member","email":"second@localhost","username":"second",
                                     "password":"second-start-2026","teamId":%d}
                                    """.formatted(team)))
                    .andExpect(status().isCreated());
        }
    }

    @Test
    void secondStartChangesNothingIncludingThePassword(CapturedOutput output) throws Exception {
        String url = emptyDatabase();
        List<Map<String, Object>> members;
        List<Map<String, Object>> teams;
        List<Map<String, Object>> roles;
        List<Map<String, Object>> changes;
        Map<String, Object> initial = credentials();
        initial.put(PREFIX + "TEAM", "System office");
        initial.put(PREFIX + "NAME", "First Administrator");
        initial.put(PREFIX + "EMAIL", "admin@example.org");
        try (var context = start(url, initial)) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT name FROM team", String.class)).isEqualTo("System office");
            assertThat(jdbc.queryForMap("SELECT name, email FROM member"))
                    .containsEntry("name", "First Administrator").containsEntry("email", "admin@example.org");
            members = jdbc.queryForList("SELECT * FROM member");
            teams = jdbc.queryForList("SELECT * FROM team");
            roles = jdbc.queryForList("SELECT * FROM member_role");
            changes = jdbc.queryForList("SELECT * FROM admin_change");
        }
        Map<String, Object> changed = credentials();
        changed.put(PREFIX + "USERNAME", "replacement");
        changed.put(PREFIX + "PASSWORD", "replacement-password");
        changed.put(PREFIX + "TEAM", "Replacement team");
        try (var context = start(url, changed)) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForList("SELECT * FROM member")).isEqualTo(members);
            assertThat(jdbc.queryForList("SELECT * FROM team")).isEqualTo(teams);
            assertThat(jdbc.queryForList("SELECT * FROM member_role")).isEqualTo(roles);
            assertThat(jdbc.queryForList("SELECT * FROM admin_change")).isEqualTo(changes);
            BrowserSession.signIn(mvc(context), "first", PASSWORD);
            BrowserSession.attemptSignIn(mvc(context), "first", "replacement-password")
                    .andExpect(status().isUnauthorized());
        }
        assertIgnoredWarning(output);
        assertThat(output).doesNotContain(PASSWORD, "replacement-password");
    }

    @ParameterizedTest
    @ValueSource(strings = {"USERNAME", "PASSWORD"})
    void halfSetConfigurationFailsToStart(String only, CapturedOutput output) throws Exception {
        String url = emptyDatabase();
        assertThatThrownBy(() -> start(url, Map.of(PREFIX + only, only.equals("USERNAME") ? "first" : PASSWORD)))
                .hasStackTraceContaining(PREFIX + "USERNAME").hasStackTraceContaining(PREFIX + "PASSWORD");
        assertEmpty(url);
        assertThat(output).doesNotContain(PASSWORD);
    }

    @ParameterizedTest
    @MethodSource("refusedPasswords")
    void refusedPasswordFailsToStartWithoutPartialWrites(String password, CapturedOutput output) throws Exception {
        String url = emptyDatabase();
        Map<String, Object> initial = credentials();
        initial.put(PREFIX + "PASSWORD", password);
        assertThatThrownBy(() -> start(url, initial)).hasStackTraceContaining(PREFIX + "PASSWORD");
        assertEmpty(url);
        assertThat(output).doesNotContain("first-start-2026");
        if (!password.isBlank()) {
            assertThat(output).doesNotContain(password);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"USERNAME", "EMAIL", "NAME", "TEAM"})
    void invalidIdentityFailsToStart(String field) throws Exception {
        String url = emptyDatabase();
        Map<String, Object> initial = credentials();
        initial.put(PREFIX + field, field.equals("EMAIL") ? "not-an-email" : " ");
        assertThatThrownBy(() -> start(url, initial)).hasStackTraceContaining(PREFIX + field);
        assertEmpty(url);
    }

    @Test
    void absentCredentialsLeaveAnEmptyDatabaseAlone() throws Exception {
        String url = emptyDatabase();
        try (var ignored = start(url, Map.of())) {
            assertEmpty(url);
        }
    }

    @Test
    void existingInactiveMemberAlsoPreventsInitialization(CapturedOutput output) throws Exception {
        String url = emptyDatabase();
        List<Map<String, Object>> before;
        try (var context = start(url, Map.of())) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            TestData data = new TestData(jdbc);
            long team = data.team("Existing");
            long member = data.member(team, "existing");
            data.deactivate(member);
            before = jdbc.queryForList("SELECT * FROM member");
        }
        Map<String, Object> invalid = credentials();
        invalid.put(PREFIX + "PASSWORD", "bad");
        invalid.put(PREFIX + "EMAIL", "invalid");
        try (var context = start(url, invalid)) {
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForList("SELECT * FROM member")).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM team", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM member_role", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_change", Integer.class)).isZero();
        }
        assertIgnoredWarning(output);
    }

    @Test
    void failureWhileGrantingTheRoleRollsBackEveryWrite() throws Exception {
        String url = emptyDatabase();
        try (var ignored = start(url, Map.of())) {
            JdbcTemplate jdbc = owner(url);
            jdbc.execute("""
                    CREATE FUNCTION refuse_initial_role() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RAISE EXCEPTION 'Role grant refused for transaction test'; END $$
                    """);
            jdbc.execute("""
                    CREATE TRIGGER refuse_initial_role BEFORE INSERT ON member_role
                    FOR EACH ROW EXECUTE FUNCTION refuse_initial_role()
                    """);
        }
        assertThatThrownBy(() -> start(url, credentials()))
                .hasStackTraceContaining("Role grant refused for transaction test");
        assertEmpty(url);
    }

    private static List<String> refusedPasswords() {
        return List.of("short", "        ", "a".repeat(73), "é".repeat(37));
    }

    private static Map<String, Object> credentials() {
        return new LinkedHashMap<>(Map.of(PREFIX + "USERNAME", "first", PREFIX + "PASSWORD", PASSWORD));
    }

    private static void assertIgnoredWarning(CapturedOutput output) {
        assertThat(output.getAll().lines().filter(line -> line.contains("variables are set and ignored")))
                .singleElement().asString().contains("WARN", "unset them");
    }

    private static void assertEmpty(String url) {
        JdbcTemplate jdbc = owner(url);
        for (String table : List.of("team", "member", "member_role", "admin_change")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
        }
    }

    private static String emptyDatabase() throws Exception {
        String database = "initial_admin_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(PostgresTest.POSTGRES.getJdbcUrl(),
                PostgresTest.POSTGRES.getUsername(), PostgresTest.POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }
        return "jdbc:postgresql://%s:%d/%s".formatted(PostgresTest.POSTGRES.getHost(),
                PostgresTest.POSTGRES.getMappedPort(5432), database);
    }

    private static JdbcTemplate owner(String url) {
        return new JdbcTemplate(new SimpleDriverDataSource(new Driver(), url,
                PostgresTest.POSTGRES.getUsername(), PostgresTest.POSTGRES.getPassword()));
    }

    private static ConfigurableApplicationContext start(String url, Map<String, Object> environment) {
        SpringApplication application = new SpringApplication(OpenBenchApplication.class);
        // Mock servlet hosting runs the real startup lifecycle and security without binding a host port.
        application.setApplicationContextFactory(type -> {
            var context = new GenericWebApplicationContext();
            context.setServletContext(new MockServletContext());
            return context;
        });
        application.addInitializers(context -> context.getEnvironment().getPropertySources()
                .addFirst(new SystemEnvironmentPropertySource("initialAdminTestEnvironment", environment)));
        return application.run(
                "--spring.profiles.active=prod",
                "--spring.docker.compose.enabled=false",
                "--spring.datasource.url=" + url,
                "--spring.datasource.username=openbench_app",
                "--spring.datasource.password=openbench_app",
                "--spring.flyway.user=" + PostgresTest.POSTGRES.getUsername(),
                "--spring.flyway.password=" + PostgresTest.POSTGRES.getPassword(),
                "--openbench.jobs.enabled=false");
    }

    private static MockMvc mvc(ConfigurableApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup((GenericWebApplicationContext) context)
                .apply(springSecurity()).build();
    }
}
