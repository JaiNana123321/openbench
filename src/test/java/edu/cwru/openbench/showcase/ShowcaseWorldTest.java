package edu.cwru.openbench.showcase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import edu.cwru.openbench.BrowserSession;
import edu.cwru.openbench.PostgresTest;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * The final demo after a reset (issue #39): the whole application under the profiles {@code demo}
 * and {@code showcase}, in a database of its own in the shared container, as
 * {@code scripts/demo-reset.sh --showcase} starts it. The storyline's four steps run through the
 * HTTP API as the demo Members, each signed in through POST /api/login, with no preparation.
 *
 * <p>The Clock is the real one: the demo seeds compute their days from the database's {@code now()},
 * and the showcase from the Clock, so the two must agree.
 */
@DisplayName("The showcase world: the final demo's storyline after a reset")
@SpringBootTest(properties = "openbench.jobs.enabled=false")
@ActiveProfiles({"demo", "showcase"})
@AutoConfigureMockMvc
class ShowcaseWorldTest {

    private static final String DATABASE = "showcase_world";

    @Autowired
    private MockMvc mvc;

    /** Connected as the schema owner: reads any table. */
    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    @Autowired
    private ShowcaseWorld showcase;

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
    @DisplayName("Plays the storyline: the mixed Request, the approval, the Bump, and the Planner's view, with every dashboard panel filled")
    void playsTheDemoStorylineEndToEnd() throws Exception {
        BrowserSession alice = signIn("alice");
        BrowserSession bob = signIn("bob");
        BrowserSession rita = signIn("rita");
        BrowserSession oscar = signIn("oscar");
        BrowserSession erin = signIn("erin");
        BrowserSession dave = signIn("dave");
        LocalDate d = LocalDate.now(clock).plusDays(14).with(TemporalAdjusters.nextOrSame(DayOfWeek.WEDNESDAY));
        long platform = id("SELECT id FROM team WHERE name = 'Platform'");
        long research = id("SELECT id FROM team WHERE name = 'Research'");
        long operations = id("SELECT id FROM team WHERE name = 'Operations'");
        long person = id("SELECT id FROM resource_type WHERE name = 'Person'");
        long gpu = id("SELECT id FROM resource_type WHERE name = 'GPU'");
        long microscope = id("SELECT id FROM resource_type WHERE name = 'Confocal microscope'");
        long microscope1 = id("SELECT id FROM resource WHERE name = 'Microscope 1'");
        long microscopy = id("SELECT id FROM skill WHERE name = 'Microscopy'");
        long ritaId = id("SELECT id FROM member WHERE username = 'rita'");

        // The history: 13 Requests across the three Teams, then Alice's two Drafts (#43); Oscar has
        // Research's approval to decide; Ben's Suggestion waits for Alice.
        mvc.perform(get("/api/requests").with(erin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(15))
                .andExpect(jsonPath("$.content[*].state", hasItem("ALLOCATED")))
                .andExpect(jsonPath("$.content[*].state", hasItem("WAITING")))
                .andExpect(jsonPath("$.content[*].state", hasItem("PENDING")))
                .andExpect(jsonPath("$.content[*].state", hasItem("DRAFT")));
        assertThat(id("SELECT count(*) FROM request WHERE state = 'DRAFT'")).isEqualTo(2);
        assertThat(id("SELECT max(id) FROM request WHERE state <> 'DRAFT'")).isEqualTo(13);
        mvc.perform(get("/api/approvals").with(oscar))
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].candidateName").value("Dave Kim"))
                .andExpect(jsonPath("$[0].requestingTeam.name").value("Research"));
        mvc.perform(get("/api/approvals").with(bob)).andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/suggestions/team").with(alice))
                .andExpect(jsonPath("$.content[*].memberName", contains("Ben Ortiz")));

        // 1. Alice's mixed Request "Imaging study", seeded as a Draft with its Microscope 1 and GPU lines:
        // she adds the Person line and submits; Pending with Holds; Rita is the only Candidate.
        long imaging = draftWithLineAt(platform, microscope1, at(d, 10));
        long microscopeLine = id("SELECT id FROM request_line WHERE request_id = %d AND type_id = %d"
                .formatted(imaging, microscope));
        long gpuLine = id("SELECT id FROM request_line WHERE request_id = %d AND type_id = %d AND units = 8"
                .formatted(imaging, gpu));
        assertThat(id("SELECT count(*) FROM request_line WHERE request_id = " + imaging)).isEqualTo(2);
        long personLine = addLine(alice, imaging, """
                {"typeId": %d, "quantity": 1, "start": "%s", "end": "%s", "skills": [%d]}"""
                .formatted(person, midnight(d), midnight(d.plusDays(1)), microscopy));
        mvc.perform(post("/api/requests/{id}/submit", imaging).with(alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("PENDING"));
        detail(alice, imaging)
                .andExpect(jsonPath("$.lines[0].line.state").value("HELD"))
                .andExpect(jsonPath("$.lines[1].line.state").value("HELD"))
                .andExpect(jsonPath("$.lines[2].line.state").value("AWAITING_APPROVAL"));
        mvc.perform(get("/api/requests/{id}/lines/{line}/shortlist", imaging, personLine).with(alice))
                .andExpect(jsonPath("$.candidates[*].name", contains("Rita Gomez")));
        mvc.perform(post("/api/requests/{id}/lines/{line}/candidates", imaging, personLine).with(alice)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"members\": [" + ritaId + "]}"))
                .andExpect(status().isOk());

        // 2. Bob approves Rita: Allocated, the Charges post, the Loan forms, Research earns, Rita is told.
        String approvals = mvc.perform(get("/api/approvals").with(bob))
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].candidateName").value("Rita Gomez"))
                .andReturn().getResponse().getContentAsString();
        long approval = ((Number) JsonPath.read(approvals, "$[0].id")).longValue();
        mvc.perform(post("/api/approvals/{id}/decision", approval).with(bob)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\": \"APPROVE\", \"reason\": \"Rita is free that day.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("APPROVED"));
        detail(alice, imaging)
                .andExpect(jsonPath("$.request.state").value("ALLOCATED"))
                .andExpect(jsonPath("$.lines[0].line.state").value("ALLOCATED"))
                .andExpect(jsonPath("$.lines[1].line.state").value("ALLOCATED"))
                .andExpect(jsonPath("$.lines[2].line.state").value("LOANED"));
        // Microscope 1, 2 h x 40.00 x 1.5; 8 GPU units, 4 h x 5.00 x 1.5; one person-day at the Day Rate.
        assertThat(amount("CHARGE", platform, microscopeLine)).isEqualByComparingTo("120.00");
        assertThat(amount("CHARGE", platform, gpuLine)).isEqualByComparingTo("240.00");
        assertThat(amount("EARNING", research, personLine)).isEqualByComparingTo("400.00");
        assertThat(kinds(rita)).contains("LOAN_FORMED");

        // 3. The Bump: Alice's Priority line for Microscope 1 on D+7 Bumps Research's "Live-cell imaging".
        long liveCell = id("""
                SELECT l.request_id FROM request_line l JOIN request r ON r.id = l.request_id
                WHERE r.team_id = %d AND l.named_resource_id = %d AND l.starts_at = '%s'"""
                .formatted(research, microscope1, at(d.plusDays(7), 10)));
        long liveCellLine = id("SELECT id FROM request_line WHERE request_id = " + liveCell);
        detail(bob, liveCell).andExpect(jsonPath("$.request.state").value("ALLOCATED"))
                .andExpect(jsonPath("$.lines[0].line.priority").value(false));
        BigDecimal liveCellCharge = amount("CHARGE", research, liveCellLine);

        // Seeded as Alice's Draft "Urgent imaging", a standard line; she turns Priority on, which doubles its Quote.
        long priority = draftWithLineAt(platform, microscope1, at(d.plusDays(7), 10));
        long priorityLine = id("SELECT id FROM request_line WHERE request_id = " + priority);
        detail(alice, priority).andExpect(jsonPath("$.lines[0].line.priority").value(false));
        mvc.perform(put("/api/requests/{id}/lines/{line}/priority", priority, priorityLine).with(alice)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"priority\": true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.quote").value(240.00));
        mvc.perform(post("/api/requests/{id}/submit", priority).with(alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("ALLOCATED"));
        detail(bob, liveCell)
                .andExpect(jsonPath("$.request.state").value("WAITING"))
                .andExpect(jsonPath("$.lines[0].line.state").value("WAITING"))
                .andExpect(jsonPath("$.lines[0].reason").value("BUMPED"))
                .andExpect(jsonPath("$.lines[0].waitlistPosition").value(1));
        assertThat(amount("REFUND", research, liveCellLine)).isEqualByComparingTo(liveCellCharge);
        assertThat(kinds(bob)).contains("BUMPED");

        // 4. The Planner's view. erin: every dashboard panel shows data.
        long current = id("SELECT id FROM period WHERE current_date BETWEEN starts_on AND ends_on");
        // The history's first windows start within two hours and its Loans within days, so read the
        // Periods they fall in (the current one, except near a Period's end).
        long soonPeriod = periodOf("SELECT min(starts_at) FROM metered_allocation WHERE state = 'ALLOCATED'");
        long loanPeriod = periodOf("SELECT min(starts_on) FROM loan");
        assertThat(sum(dashboard(erin, "/api/dashboard/utilization?periodId=" + soonPeriod), "allocatedHours"))
                .isPositive();
        assertThat(sum(dashboard(erin, "/api/dashboard/idle"), "allocatedHours")).isPositive();
        assertThat(sum(dashboard(erin, "/api/dashboard/waiting"), "waiting")).isGreaterThanOrEqualTo(BigDecimal.TWO);
        List<Map<String, Object>> credits = dashboard(erin, "/api/dashboard/credits");
        assertThat(sum(credits, "charges")).isPositive();
        assertThat(sum(credits, "earnings")).isPositive();
        assertThat(sum(credits, "refunds")).isPositive();
        assertThat(sum(dashboard(erin, "/api/dashboard/person-days?periodId=" + loanPeriod), "lent")).isPositive();
        assertThat(sum(dashboard(erin, "/api/dashboard/usage?periodId=" + soonPeriod), "unrecorded")).isPositive();

        // erin: Platform's Statement, with the Charges of the history and the demo.
        mvc.perform(get("/api/ledger/statements/{team}/{period}", platform, current).with(erin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transactions[*].kind", hasItem("CHARGE")));

        // dave: Microscope 1's timeline from D to D+7: Platform's line on D and its Priority line on D+7.
        mvc.perform(get("/api/inventory/resources/{id}/holders", microscope1).with(dave)
                        .param("from", midnight(d).toString())
                        .param("to", midnight(d.plusDays(8)).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.state == 'ALLOCATED')].request", containsInAnyOrder(
                        (int) imaging, (int) priority)))
                .andExpect(jsonPath("$[?(@.state == 'ALLOCATED')].team.id", contains((int) platform, (int) platform)));

        // Every Team's Account still equals the fold of its Transactions and Holds.
        for (long team : List.of(platform, research, operations)) {
            assertThat(jdbc.queryForMap("SELECT granted, earned, held FROM account WHERE team_id = ?", team))
                    .isEqualTo(jdbc.queryForMap("""
                            SELECT coalesce(sum(CASE kind WHEN 'CHARGE' THEN -granted_part ELSE granted_part END), 0)::numeric(12,2)
                                       AS granted,
                                   coalesce(sum(CASE kind WHEN 'CHARGE' THEN -earned_part ELSE earned_part END), 0)::numeric(12,2)
                                       AS earned,
                                   (SELECT coalesce(sum(amount), 0) FROM held_credit WHERE team_id = :team)::numeric(12,2) AS held
                            FROM transaction WHERE team_id = :team""".replace(":team", Long.toString(team))));
        }
    }

    @Test
    @DisplayName("Skips a database that has Requests: a second run of the step changes nothing")
    void aSecondRunChangesNothing() {
        long requests = id("SELECT count(*) FROM request");
        long transactions = id("SELECT count(*) FROM transaction");
        long notifications = id("SELECT count(*) FROM notification");

        assertThat(showcase.seed()).isFalse();

        assertThat(id("SELECT count(*) FROM request")).isEqualTo(requests).isGreaterThanOrEqualTo(15);
        assertThat(id("SELECT count(*) FROM transaction")).isEqualTo(transactions);
        assertThat(id("SELECT count(*) FROM notification")).isEqualTo(notifications);
    }

    // ---------------------------------------------------------------- helpers

    private BrowserSession signIn(String username) throws Exception {
        return BrowserSession.signIn(mvc, username, "demo");
    }

    /** The Team's seeded Draft with a line on the Resource starting at this instant. */
    private long draftWithLineAt(long team, long resource, Instant start) {
        return id("""
                SELECT r.id FROM request r JOIN request_line l ON l.request_id = r.id
                WHERE r.state = 'DRAFT' AND r.team_id = %d AND l.named_resource_id = %d AND l.starts_at = '%s'"""
                .formatted(team, resource, start));
    }

    private long addLine(BrowserSession manager, long draft, String line) throws Exception {
        String body = mvc.perform(post("/api/requests/{id}/lines", draft).with(manager)
                        .contentType(MediaType.APPLICATION_JSON).content(line))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private ResultActions detail(BrowserSession member, long request) throws Exception {
        return mvc.perform(get("/api/requests/{id}", request).with(member)).andExpect(status().isOk());
    }

    /** The kinds of the Member's unread notifications. */
    private List<String> kinds(BrowserSession member) throws Exception {
        String body = mvc.perform(get("/api/notifications").param("size", "200").with(member))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.content[*].kind");
    }

    private List<Map<String, Object>> dashboard(BrowserSession member, String path) throws Exception {
        String body = mvc.perform(get(path).with(member))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<Map<String, Object>> rows = JsonPath.read(body, "$");
        assertThat(rows).as(path).isNotEmpty();
        return rows;
    }

    private static BigDecimal sum(List<Map<String, Object>> rows, String field) {
        return rows.stream().map(row -> new BigDecimal(row.get(field).toString())).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** The one Transaction of this kind for the Team and line. */
    private BigDecimal amount(String kind, long team, long line) {
        return jdbc.queryForObject("SELECT amount FROM transaction WHERE kind = ? AND team_id = ? AND line_id = ?",
                BigDecimal.class, kind, team, line);
    }

    private long periodOf(String firstDay) {
        return id("SELECT id FROM period WHERE (" + firstDay + ")::date BETWEEN starts_on AND ends_on");
    }

    private long id(String sql) {
        return jdbc.queryForObject(sql, Long.class);
    }

    private Instant midnight(LocalDate day) {
        return day.atStartOfDay(clock.getZone()).toInstant();
    }

    private Instant at(LocalDate day, int hour) {
        return day.atTime(LocalTime.of(hour, 0)).atZone(clock.getZone()).toInstant();
    }
}
