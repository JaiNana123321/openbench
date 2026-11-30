package edu.cwru.openbench.members;

import edu.cwru.openbench.common.MemberId;
import edu.cwru.openbench.common.Role;
import java.util.Comparator;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The quick sign-in of the demo (issue #38): the demo world's Members, so the sign-in page can offer
 * one button per Member. Exists only under the profile {@code demo}, whose seed
 * ({@code db/demo/V1000__demo_members.sql}) creates these Members with the password {@code demo}.
 * Without that profile there is no such bean, no endpoint, and no account listed anywhere.
 */
@Service
@Profile("demo")
@Transactional(readOnly = true)
public class DemoAccountService {

    /** The usernames the demo seed creates; only those still present and active are listed. */
    static final List<String> SEEDED_USERNAMES = List.of("alice", "ben", "bob", "rita", "oscar", "carol", "dave", "erin");

    /** The password the demo seed gives every Member (DemoSeedTest checks it). */
    static final String SEEDED_PASSWORD = "demo";

    private final MemberRepository members;
    private final MemberService memberService;

    DemoAccountService(MemberRepository members, MemberService memberService) {
        this.members = members;
        this.memberService = memberService;
    }

    /** Open without sign-in: the sign-in page asks before anyone is signed in. */
    @PreAuthorize("permitAll()")
    public DemoAccounts accounts() {
        List<MemberId> ids = members.findActiveIdsByUsernameIn(SEEDED_USERNAMES).stream().map(MemberId::new).toList();
        List<DemoAccount> accounts = memberService.summaries(ids).values().stream()
                .sorted(Comparator.comparing(summary -> summary.id().value()))
                .map(DemoAccountService::account)
                .toList();
        return new DemoAccounts(SEEDED_PASSWORD, accounts);
    }

    private static DemoAccount account(MemberSummary member) {
        List<Role> roles = member.roles().stream()
                .filter(role -> role != Role.MEMBER)
                .sorted(Comparator.comparing(Role::name))
                .toList();
        return new DemoAccount(member.username(), member.name(), member.team(), roles);
    }
}
