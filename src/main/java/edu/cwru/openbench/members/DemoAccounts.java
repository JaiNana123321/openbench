package edu.cwru.openbench.members;

import java.util.List;

/**
 * The body of GET /api/demo/accounts: the demo password and the active demo Members in the seed's
 * order, such as {@code {"password": "demo", "accounts": [{"username": "alice", "name": "Alice Chen",
 * "team": {"id": 1, "name": "Platform"}, "roles": ["MANAGER"]}]}}.
 */
public record DemoAccounts(String password, List<DemoAccount> accounts) {}
