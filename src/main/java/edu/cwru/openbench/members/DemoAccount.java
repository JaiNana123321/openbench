package edu.cwru.openbench.members;

import edu.cwru.openbench.common.Role;
import java.util.List;

/** One demo Member for the quick sign-in; the roles are those besides {@code MEMBER}, by name. */
public record DemoAccount(String username, String name, TeamSummary team, List<Role> roles) {}
