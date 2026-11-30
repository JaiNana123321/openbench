package edu.cwru.openbench.members;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET /api/demo/accounts, under the profile {@code demo} only and open without sign-in
 * ({@code SecurityConfig} opens the path under that profile alone). Under any other profile the
 * path is an unknown /api path: 401 when signed out, 404 when signed in.
 */
@RestController
@Profile("demo")
class DemoAccountsController {

    private final DemoAccountService demo;

    DemoAccountsController(DemoAccountService demo) {
        this.demo = demo;
    }

    @GetMapping("/api/demo/accounts")
    DemoAccounts accounts() {
        return demo.accounts();
    }
}
