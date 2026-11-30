package edu.cwru.openbench.members;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import edu.cwru.openbench.BrowserSession;
import edu.cwru.openbench.PostgresTest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;

/**
 * GET /api/demo/accounts under the profile {@code demo} (issue #38): the whole application with the
 * demo seeds, in a database of its own in the shared container, so the demo world never meets the
 * other tests' rows. {@link DemoAccountsAbsentTest} covers every other profile.
 */
@DisplayName("Quick sign-in: the demo Members under the demo profile")
@SpringBootTest(properties = "openbench.jobs.enabled=false")
@ActiveProfiles("demo")
@AutoConfigureMockMvc
class DemoAccountsTest {

    private static final String DATABASE = "demo_accounts";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void aDatabaseOfItsOwn(DynamicPropertyRegistry registry) throws SQLException {
        try (Connection owner = DriverManager.getConnection(
                        PostgresTest.POSTGRES.getJdbcUrl(), PostgresTest.POSTGRES.getUsername(), PostgresTest.POSTGRES.getPassword());
                Statement statement = owner.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + DATABASE);
            statement.execute("CREATE DATABASE " + DATABASE);
        }
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://%s:%d/%s".formatted(
                PostgresTest.POSTGRES.getHost(), PostgresTest.POSTGRES.getMappedPort(5432), DATABASE));
        registry.add("spring.datasource.username", PostgresTest.POSTGRES::getUsername);
        registry.add("spring.datasource.password", PostgresTest.POSTGRES::getPassword);
    }

    @Test
    void listsTheDemoMembersWithoutSignIn() throws Exception {
        mvc.perform(get("/api/demo/accounts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.password").value("demo"))
                .andExpect(jsonPath("$.accounts[*].username")
                        .value(contains("alice", "ben", "bob", "rita", "oscar", "carol", "dave", "erin")))
                .andExpect(content().json("""
                        {"accounts": [
                          {"username": "alice", "name": "Alice Chen", "team": {"id": 1, "name": "Platform"}, "roles": ["MANAGER"]},
                          {"username": "ben", "name": "Ben Ortiz", "team": {"id": 1, "name": "Platform"}, "roles": []},
                          {"username": "bob", "name": "Bob Patel", "team": {"name": "Research"}, "roles": ["MANAGER"]},
                          {"username": "rita", "name": "Rita Gomez", "team": {"name": "Research"}, "roles": []},
                          {"username": "oscar", "name": "Oscar Reed", "team": {"name": "Operations"}, "roles": ["MANAGER"]},
                          {"username": "carol", "name": "Carol Davis", "team": {"name": "Operations"}, "roles": ["ADMIN"]},
                          {"username": "dave", "name": "Dave Kim", "team": {"name": "Operations"}, "roles": ["RESOURCE_OWNER"]},
                          {"username": "erin", "name": "Erin Walsh", "team": {"name": "Operations"}, "roles": ["PLANNER"]}
                        ]}""", JsonCompareMode.LENIENT));
    }

    @Test
    void signsInWithTheListedPassword() throws Exception {
        String body = mvc.perform(get("/api/demo/accounts")).andReturn().getResponse().getContentAsString();
        String password = JsonPath.read(body, "$.password");
        String username = JsonPath.read(body, "$.accounts[4].username");

        BrowserSession oscar = BrowserSession.signIn(mvc, username, password);
        mvc.perform(get("/api/me").with(oscar))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("oscar"));
    }

    @Test
    void leavesOutADeactivatedMember() throws Exception {
        jdbc.update("UPDATE member SET active = false WHERE username = 'rita'");
        try {
            String body = mvc.perform(get("/api/demo/accounts")).andReturn().getResponse().getContentAsString();
            assertThat(JsonPath.<List<String>>read(body, "$.accounts[*].username"))
                    .containsExactly("alice", "ben", "bob", "oscar", "carol", "dave", "erin");
        } finally {
            jdbc.update("UPDATE member SET active = true WHERE username = 'rita'");
        }
    }
}
