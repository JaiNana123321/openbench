package edu.cwru.openbench.members;

import static edu.cwru.openbench.TestData.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edu.cwru.openbench.PostgresTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

/** Without the profile {@code demo}, GET /api/demo/accounts is an unknown /api path (issue #38). */
@DisplayName("Quick sign-in: no demo Members without the demo profile")
class DemoAccountsAbsentTest extends PostgresTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void answersLikeAnyUnknownApiPath() throws Exception {
        assertThat(context.getBeanNamesForType(DemoAccountService.class)).isEmpty();

        mvc.perform(get("/api/demo/accounts"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));

        String username = unique("alice");
        testData().member(testData().team(unique("Platform")), username);
        mvc.perform(get("/api/demo/accounts").with(signedInAs(username)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(get("/api/no-such-path").with(signedInAs(username)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }
}
