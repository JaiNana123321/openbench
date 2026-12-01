package edu.cwru.openbench.showcase;

import edu.cwru.openbench.allocation.Decision;
import edu.cwru.openbench.allocation.ReleasePart;
import edu.cwru.openbench.common.Actor;
import edu.cwru.openbench.common.MemberId;
import edu.cwru.openbench.common.RequestId;
import edu.cwru.openbench.common.RequestLineId;
import edu.cwru.openbench.common.ResourceId;
import edu.cwru.openbench.common.ResourceTypeId;
import edu.cwru.openbench.common.SkillId;
import edu.cwru.openbench.common.WeeklyRecurrence;
import edu.cwru.openbench.inventory.InventoryQueries;
import edu.cwru.openbench.inventory.Resource;
import edu.cwru.openbench.inventory.ResourceType;
import edu.cwru.openbench.members.MemberService;
import edu.cwru.openbench.members.SignedInMember;
import edu.cwru.openbench.members.Skill;
import edu.cwru.openbench.requests.ApprovalView;
import edu.cwru.openbench.requests.NewLine;
import edu.cwru.openbench.requests.RequestLifecycleService;
import edu.cwru.openbench.requests.RequestService;
import edu.cwru.openbench.requests.RequestState;
import edu.cwru.openbench.requests.Suggestion;
import edu.cwru.openbench.requests.SuggestionService;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.stereotype.Component;

/**
 * The showcase world of the final demo (issue #39): on a fresh demo database, a history of about a
 * dozen Requests across Platform, Research, and Operations, made at start-up through the application
 * services, each call signed in as the demo Member who would make it, so every {@code @PreAuthorize}
 * checks it and every row records its real actor. Nothing is written in SQL, so the Ledger, the
 * allocations, and the notifications are exactly what the application itself produces.
 *
 * <p>The history fills every panel of the dashboard: Allocated Exclusive and Metered lines, some
 * starting within the next hours (so that a reset on the evening before the demo shows utilization
 * to date), a weekly line, two formed Loans with their Earnings, a Release with its Refund, a Waiting
 * Request, a Pending Request awaiting Oscar's approval, and three Suggestions. It also prepares the
 * storyline: Microscope 1 and 8 GPU units stay free on Day D, Rita stays available on D, and
 * Research's standard Request "Live-cell imaging" holds Microscope 1 on D+7 10:00-12:00 for Alice's
 * Priority line to Bump. Last come two of Alice's Drafts, so that no window is typed on stage:
 * "Imaging study" with its Microscope 1 and GPU lines on D, to which she adds the Person line, and
 * "Urgent imaging" with Microscope 1 on D+7, on which she turns Priority on.
 *
 * <p>Day D is computed as V1003 computes it: the first Wednesday at least 14 days after today, in the
 * company zone, from the injected Clock. Runs only when no Request exists; otherwise it logs that it
 * skipped and changes nothing. A refusal from any service stops the start-up: reset the database and
 * start again.
 */
@Component
@Profile("showcase")
class ShowcaseWorld implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ShowcaseWorld.class);

    private final UserDetailsService users;
    private final RequestService requests;
    private final RequestLifecycleService lifecycle;
    private final SuggestionService suggestions;
    private final InventoryQueries inventory;
    private final MemberService members;
    private final Clock clock;

    /** The Requests made by this run, in order, for the summary at its end. */
    private final List<Made> made = new ArrayList<>();

    ShowcaseWorld(ShowcaseProfileCheck demoIsActive, UserDetailsService users, RequestService requests,
            RequestLifecycleService lifecycle, SuggestionService suggestions, InventoryQueries inventory,
            MemberService members, Clock clock) {
        this.users = users;
        this.requests = requests;
        this.lifecycle = lifecycle;
        this.suggestions = suggestions;
        this.inventory = inventory;
        this.members = members;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        seed();
    }

    /**
     * Creates the showcase history, unless a Request already exists. Returns whether it did.
     *
     * @throws IllegalStateException if a Request does not end in the state the storyline needs
     */
    boolean seed() {
        long existing = as("erin", erin -> requests.list(erin, null, null, 0, 1).getTotalElements());
        if (existing > 0) {
            log.info("event=showcase_skipped reason=requests_exist requests={}", existing);
            return false;
        }
        made.clear();
        World world = new World();
        Days days = new Days();
        log.info("event=showcase_started day_d={} soon={}", days.d, days.soon);

        // Suggestions from Members to their Managers; Oscar declines Dave's.
        suggest("ben", world.metered(world.gpu, 4, days.at(days.weekdayFrom(3), 13), days.at(days.weekdayFrom(3), 17)),
                "Extra GPUs for the hyperparameter sweep.");
        suggest("rita", world.exclusive(world.microscope1, days.at(days.d.plusDays(2), 14), days.at(days.d.plusDays(2), 16)),
                "Follow-up imaging for the live-cell study.");
        Suggestion room = suggest("dave", world.exclusive(world.roomB, days.at(days.d.plusDays(2), 13),
                days.at(days.d.plusDays(2), 14)), "A room for the vendor follow-up.");
        as("oscar", oscar -> suggestions.decline(oscar, room.id(), "The vendor demo is cancelled."));

        // Starting within the next hours: in the past by the next day, so utilization to date shows them.
        Instant soon = days.soon;
        submit("alice", "Model training run", RequestState.ALLOCATED,
                world.metered(world.gpu, 8, soon, soon.plus(8, ChronoUnit.HOURS)));
        submit("bob", "Imaging calibration", RequestState.ALLOCATED,
                world.exclusive(world.microscope1, soon, soon.plus(2, ChronoUnit.HOURS)));
        submit("oscar", "Log analytics batch", RequestState.ALLOCATED,
                world.metered(world.gpu, 2, soon, soon.plus(4, ChronoUnit.HOURS)));

        // The coming week, for idle capacity over the next 7 days.
        LocalDate sync = days.weekdayFrom(1);
        submit("oscar", "Weekly operations sync", RequestState.ALLOCATED,
                world.weekly(world.roomA, days.at(sync, 9), days.at(sync, 10), 4));
        LocalDate benchmark = days.weekdayFrom(2);
        submit("alice", "Inference benchmark", RequestState.ALLOCATED,
                world.metered(world.gpu, 4, days.at(benchmark, 9), days.at(benchmark, 17)));

        // Around Day D. Both rooms are taken on D+1 14:00-15:00, so Research's lab meeting waits.
        LocalDate d = days.d;
        submit("alice", "Sprint review", RequestState.ALLOCATED,
                world.exclusive(world.roomB, days.at(d.plusDays(1), 14), days.at(d.plusDays(1), 16)));
        submit("oscar", "Quarterly planning", RequestState.ALLOCATED,
                world.exclusive(world.roomA, days.at(d.plusDays(1), 13), days.at(d.plusDays(1), 16)));
        submit("bob", "Lab meeting", RequestState.WAITING,
                world.anyRoom(days.at(d.plusDays(1), 14), days.at(d.plusDays(1), 15)));
        // The standard line Alice's Priority line Bumps in the demo (step 3): more than the cutoff ahead.
        submit("bob", "Live-cell imaging", RequestState.ALLOCATED,
                world.exclusive(world.microscope1, days.at(d.plusDays(7), 10), days.at(d.plusDays(7), 12)));

        // A Release with its Refund: 75% of the Charge, seven days or more ahead.
        Created vendorDemo = submit("oscar", "Vendor demo", RequestState.ALLOCATED,
                world.exclusive(world.roomB, days.at(d.plusDays(2), 10), days.at(d.plusDays(2), 12)));
        as("oscar", oscar -> lifecycle.releaseLine(oscar, vendorDemo.id(), vendorDemo.lines().getFirst(),
                new ReleasePart.WholeLine()));
        log.info("event=showcase_release name=\"Vendor demo\" request={} line={}", vendorDemo.id().value(),
                vendorDemo.lines().getFirst().value());

        // Loans: Rita lent to Operations, Dave lent to Platform, each approved by the lending Manager.
        LocalDate loanDay = days.loanStart();
        lend("oscar", "Microscope training", world.microscopy, loanDay, loanDay, world.rita, "bob",
                "Rita can train your staff that day.");
        lend("alice", "Survey data analysis", world.statistics, loanDay, loanDay.plusDays(1), world.dave, "oscar",
                "Dave is free those two days.");
        // Pending: Research asks for Dave, and Oscar has not decided yet.
        LocalDate annotation = days.weekdayFrom(loanDay.plusDays(2));
        lend("bob", "Dataset annotation", world.statistics, annotation, annotation, world.dave, null, null);

        // Alice's two Drafts, last so the history keeps its ids, so that no window is typed on stage
        // (#43): she adds the Person line to "Imaging study" and submits it (step 1), and turns Priority
        // on for "Urgent imaging" and submits it (step 3).
        draft("alice", "Imaging study",
                world.exclusive(world.microscope1, days.at(d, 10), days.at(d, 12)),
                world.metered(world.gpu, 8, days.at(d, 13), days.at(d, 17)));
        draft("alice", "Urgent imaging",
                world.exclusive(world.microscope1, days.at(d.plusDays(7), 10), days.at(d.plusDays(7), 12)));

        // The summary, one line per Request in its final state (scripts/demo-reset.sh prints it).
        for (Made request : made) {
            RequestState state = as(request.manager(), actor -> lifecycle.detail(actor, request.id()).request().state());
            log.info("event=showcase_request name=\"{}\" request={} manager={} state={}", request.name(),
                    request.id().value(), request.manager(), state);
        }
        log.info("event=showcase_seeded day_d={} requests={}", d, made.size());
        return true;
    }

    // ---------------------------------------------------------------- the steps

    private Suggestion suggest(String member, NewLine proposal, String note) {
        Suggestion suggestion = as(member, actor -> suggestions.create(actor, proposal, note));
        log.info("event=showcase_suggestion suggestion={} member={} type=\"{}\"", suggestion.id().value(), member,
                suggestion.typeName());
        return suggestion;
    }

    /** A Draft of the Manager's Team with these lines, submitted; it must end in {@code expected}. */
    private Created submit(String manager, String name, RequestState expected, NewLine... lines) {
        Created created = as(manager, actor -> {
            Created draft = create(actor, lines);
            return new Created(draft.id(), draft.lines(), lifecycle.submit(actor, draft.id()).state());
        });
        made.add(new Made(name, created.id(), manager));
        log.info("event=showcase_submitted name=\"{}\" request={} manager={} state={}", name, created.id().value(),
                manager, created.state());
        require(created.id(), name, created.state(), expected);
        return created;
    }

    /** A Draft of the Manager's Team with these lines, left for the demo to finish and submit. */
    private void draft(String manager, String name, NewLine... lines) {
        Created created = as(manager, actor -> create(actor, lines));
        made.add(new Made(name, created.id(), manager));
        log.info("event=showcase_draft name=\"{}\" request={} manager={} lines={}", name, created.id().value(), manager,
                created.lines().size());
    }

    private Created create(Actor actor, NewLine... lines) {
        RequestId id = requests.create(actor).id();
        List<RequestLineId> added = new ArrayList<>();
        for (NewLine line : lines) {
            added.add(requests.addLine(actor, id, line).id());
        }
        return new Created(id, added, RequestState.DRAFT);
    }

    /**
     * A Request for one Person with the skill over the days, inclusive: submitted (Pending), the
     * Candidate selected, and, when {@code lender} is given, approved by the Candidate's Manager, which
     * allocates it and forms the Loan.
     */
    private void lend(String manager, String name, SkillId skill, LocalDate from, LocalDate to, MemberId candidate,
            String lender, String reason) {
        NewLine person = new NewLine(personType(), 1, midnight(from), midnight(to.plusDays(1)), null, null, null,
                List.of(skill), null);
        Created created = submit(manager, name, RequestState.PENDING, person);
        RequestLineId line = created.lines().getFirst();
        as(manager, actor -> lifecycle.selectCandidates(actor, created.id(), line, List.of(candidate)));
        if (lender == null) {
            log.info("event=showcase_pending name=\"{}\" request={} awaiting=approval", name, created.id().value());
            return;
        }
        as(lender, actor -> {
            ApprovalView approval = lifecycle.approvals(actor).stream()
                    .filter(view -> view.lineId().equals(line))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("No approval for line " + line.value() + " reached " + lender));
            return lifecycle.decideApproval(actor, approval.id(), Decision.APPROVE, reason);
        });
        RequestState state = as(manager, actor -> lifecycle.detail(actor, created.id()).request().state());
        log.info("event=showcase_loan name=\"{}\" request={} lender={} state={}", name, created.id().value(), lender, state);
        require(created.id(), name, state, RequestState.ALLOCATED);
    }

    private static void require(RequestId id, String name, RequestState state, RequestState expected) {
        if (state != expected) {
            throw new IllegalStateException("The showcase Request \"" + name + "\" (" + id.value() + ") is " + state
                    + ", not " + expected + "; reset the database and start again.");
        }
    }

    private record Created(RequestId id, List<RequestLineId> lines, RequestState state) {}

    private record Made(String name, RequestId id, String manager) {}

    // ---------------------------------------------------------------- signing in

    /**
     * Runs the work signed in as the Member, with the same Authentication a sign-in produces (the
     * Member's {@link SignedInMember} with their roles as authorities), then clears it.
     */
    private <T> T as(String username, Function<Actor, T> work) {
        UserDetails member = users.loadUserByUsername(username);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(member, null, member.getAuthorities()));
        SecurityContextHolder.setContext(context);
        try {
            return work.apply(((SignedInMember) member).actor());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Actor actor(String username) {
        return ((SignedInMember) users.loadUserByUsername(username)).actor();
    }

    // ---------------------------------------------------------------- the demo world's names

    private ResourceTypeId personType() {
        return type("Person");
    }

    private ResourceTypeId type(String name) {
        return as("erin", erin -> inventory.browseTypes(false)).stream()
                .filter(type -> type.name().equals(name))
                .map(ResourceType::id)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("The demo world has no Resource Type " + name + "."));
    }

    private Instant midnight(LocalDate day) {
        return day.atStartOfDay(clock.getZone()).toInstant();
    }

    /** The demo world's types, Resources, skills, and Members, found by name as the demo seeds name them. */
    private final class World {

        final ResourceTypeId room = type("Meeting room");
        final ResourceTypeId microscope = type("Confocal microscope");
        final ResourceTypeId gpu = type("GPU");
        final ResourceId roomA = resource(room, "Room A");
        final ResourceId roomB = resource(room, "Room B");
        final ResourceId microscope1 = resource(microscope, "Microscope 1");
        final SkillId statistics = skill("Statistics");
        final SkillId microscopy = skill("Microscopy");
        final MemberId rita = actor("rita").memberId();
        final MemberId dave = actor("dave").memberId();

        NewLine exclusive(ResourceId resource, Instant start, Instant end) {
            return new NewLine(inventory.resource(resource).typeId(), 1, start, end, resource, null, null, null, null);
        }

        NewLine weekly(ResourceId resource, Instant start, Instant end, int occurrences) {
            return new NewLine(inventory.resource(resource).typeId(), 1, start, end, resource,
                    new WeeklyRecurrence(occurrences), null, null, null);
        }

        NewLine anyRoom(Instant start, Instant end) {
            return new NewLine(room, 1, start, end, null, null, null, null, null);
        }

        NewLine metered(ResourceTypeId type, int units, Instant start, Instant end) {
            return new NewLine(type, units, start, end, null, null, null, null, null);
        }

        private ResourceId resource(ResourceTypeId type, String name) {
            return inventory.instancesOf(type).stream()
                    .filter(resource -> resource.name().equals(name))
                    .map(Resource::id)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("The demo world has no Resource " + name + "."));
        }

        private SkillId skill(String name) {
            return as("erin", erin -> members.skills(false)).stream()
                    .filter(skill -> skill.name().equals(name))
                    .map(Skill::id)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("The demo world has no skill " + name + "."));
        }
    }

    /** The days of the showcase, from the injected Clock in the company zone. */
    private final class Days {

        final ZoneId zone = clock.getZone();
        final LocalDate today = LocalDate.now(clock);
        /** Day D as V1003 computes it: the first Wednesday at least 14 days after today. */
        final LocalDate d = today.plusDays(14).with(TemporalAdjusters.nextOrSame(DayOfWeek.WEDNESDAY));
        /** The whole hour two hours from now at the latest, at least one hour ahead. */
        final Instant soon = clock.instant().atZone(zone).truncatedTo(ChronoUnit.HOURS).plusHours(2).toInstant();

        Instant at(LocalDate day, int hour) {
            return day.atTime(LocalTime.of(hour, 0)).atZone(zone).toInstant();
        }

        /** The first Monday-to-Friday day at least this many days after today. */
        LocalDate weekdayFrom(int daysAhead) {
            return weekdayFrom(today.plusDays(daysAhead));
        }

        LocalDate weekdayFrom(LocalDate day) {
            LocalDate weekday = day;
            while (weekday.getDayOfWeek() == DayOfWeek.SATURDAY || weekday.getDayOfWeek() == DayOfWeek.SUNDAY) {
                weekday = weekday.plusDays(1);
            }
            return weekday;
        }

        /** The first Monday to Thursday after today, so that it and the next day are both working days. */
        LocalDate loanStart() {
            LocalDate day = today.plusDays(1);
            while (day.getDayOfWeek().getValue() > DayOfWeek.THURSDAY.getValue()) {
                day = day.plusDays(1);
            }
            return day;
        }
    }
}
