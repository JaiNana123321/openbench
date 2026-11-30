package edu.cwru.openbench.requests;

import edu.cwru.openbench.allocation.AllocationLock;
import edu.cwru.openbench.allocation.AllocationQueries;
import edu.cwru.openbench.allocation.Allocator;
import edu.cwru.openbench.allocation.AllocatorRegistry;
import edu.cwru.openbench.allocation.Approval;
import edu.cwru.openbench.allocation.ApprovalDriven;
import edu.cwru.openbench.allocation.ApprovalState;
import edu.cwru.openbench.allocation.BumpPlan;
import edu.cwru.openbench.allocation.Bumpable;
import edu.cwru.openbench.allocation.Decision;
import edu.cwru.openbench.allocation.Evaluation;
import edu.cwru.openbench.allocation.LineSnapshot;
import edu.cwru.openbench.allocation.Loan;
import edu.cwru.openbench.allocation.LoanService;
import edu.cwru.openbench.allocation.ReleasePart;
import edu.cwru.openbench.allocation.Released;
import edu.cwru.openbench.allocation.Shortlist;
import edu.cwru.openbench.allocation.WaitingLine;
import edu.cwru.openbench.allocation.Waitlistable;
import edu.cwru.openbench.common.Actor;
import edu.cwru.openbench.common.ApprovalId;
import edu.cwru.openbench.common.Credits;
import edu.cwru.openbench.common.DateRange;
import edu.cwru.openbench.common.ForbiddenException;
import edu.cwru.openbench.common.LoanId;
import edu.cwru.openbench.common.MemberId;
import edu.cwru.openbench.common.NotFoundException;
import edu.cwru.openbench.common.RequestId;
import edu.cwru.openbench.common.RequestLineId;
import edu.cwru.openbench.common.ResourceId;
import edu.cwru.openbench.common.ResourceTypeId;
import edu.cwru.openbench.common.Role;
import edu.cwru.openbench.common.SkillId;
import edu.cwru.openbench.common.RuleViolation;
import edu.cwru.openbench.common.TeamId;
import edu.cwru.openbench.common.TimeWindow;
import edu.cwru.openbench.inventory.AllocationClass;
import edu.cwru.openbench.inventory.InventoryQueries;
import edu.cwru.openbench.ledger.ChargeSpec;
import edu.cwru.openbench.ledger.EarningSpec;
import edu.cwru.openbench.ledger.LedgerService;
import edu.cwru.openbench.members.MemberService;
import edu.cwru.openbench.members.MemberSummary;
import edu.cwru.openbench.notifications.NotificationKind;
import edu.cwru.openbench.notifications.Notifier;
import edu.cwru.openbench.settings.PlannerSettings;
import edu.cwru.openbench.settings.SettingsService;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The Request lifecycle (design Section 4.8, {@code RequestLifecycleService}): submission to
 * Allocated, Pending, or Waiting, withdrawal, the Request detail, and the Matched steps: the
 * Shortlist, the Manager's selection, the lending Managers' decisions, and the Objection Window's
 * lapse. A Request whose Required Person lines need approval is Pending: its Exclusive and Metered
 * lines are Held with their credits until the window ends. The last Required approval allocates it
 * ({@code allocateApproved}): the Holds commit, the Charges post, each Approved Candidate becomes a
 * Loan, and each Loan posts its Earning, in one transaction.
 *
 * <p>One transaction per transition, and always this lock order: (0) the Request row, before its
 * lines' type ids are read, so no Draft edit adds a line of a type left unlocked; (1) the lines'
 * Resource Types, ascending ({@link AllocationLock}), the Person type included; (2) the account
 * rows, inside {@link LedgerService#holdCredits} and {@link LedgerService#commitCharges}, or, when
 * Loans form, the requesting and lending Teams' accounts in ascending Team id first. The early
 * {@link LedgerService#requireAffordable} takes no lock. A deadlock or lock timeout rolls the whole
 * transition back; the controller retries it once ({@code ConcurrencyRetry}).
 *
 * <p>Every change of a Request's or a line's state writes a {@code request_event} in the same
 * transaction. A line's misfit reason is the note of its event, reason code first, such as
 * {@code "QUOTA_EXCEEDED: ..."}; the detail reads it back from there.
 */
@Service
@Transactional(readOnly = true)
public class RequestLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(RequestLifecycleService.class);

    /** A misfit note: the reason code, a colon, and the message. */
    private static final Pattern REASON_NOTE = Pattern.compile("^([A-Z_]+): (.*)$", Pattern.DOTALL);

    private final RequestLineRepository lines;
    private final RequestEventRepository events;
    private final RequestAccess access;
    private final LineRules rules;
    private final RequestViews views;
    private final AllocationLock typeLock;
    private final AllocatorRegistry allocators;
    private final AllocationQueries allocation;
    private final LedgerService ledger;
    private final SettingsService settings;
    private final InventoryQueries inventory;
    private final MemberService members;
    private final EntityManager entityManager;
    private final Clock clock;
    private final Notifier notifier;
    private final TransactionTemplate transactions;
    private final Refunds refunds;
    private final PersonLineRules personRules;
    private final RequestRepository requests;
    private final LoanService loans;

    RequestLifecycleService(RequestLineRepository lines, RequestEventRepository events, RequestAccess access,
            LineRules rules, RequestViews views, AllocationLock typeLock, AllocatorRegistry allocators,
            AllocationQueries allocation, LedgerService ledger, SettingsService settings, InventoryQueries inventory,
            MemberService members, EntityManager entityManager, Clock clock, Notifier notifier,
            TransactionTemplate transactions, Refunds refunds, PersonLineRules personRules, RequestRepository requests,
            LoanService loans) {
        this.personRules = personRules;
        this.requests = requests;
        this.notifier = notifier;
        this.transactions = transactions;
        this.lines = lines;
        this.events = events;
        this.access = access;
        this.rules = rules;
        this.views = views;
        this.typeLock = typeLock;
        this.allocators = allocators;
        this.allocation = allocation;
        this.ledger = ledger;
        this.settings = settings;
        this.inventory = inventory;
        this.members = members;
        this.entityManager = entityManager;
        this.clock = clock;
        this.refunds = refunds;
        this.loans = loans;
    }

    // ---------------------------------------------------------------- submit

    /**
     * POST /api/requests/{id}/submit (Draft.Submit.Lock, Lifecycle.Evaluate, Lifecycle.Allocate). In
     * one transaction: refuse early if the Required Quotes exceed the Available Balance; lock the
     * Request; check every line again and lock its Quote; lock the types; evaluate every line. If
     * every Required line fits, each fitting line is held with its credits, then committed and
     * charged, and the Request is Allocated; an Optional line that does not fit, or no longer fits
     * the Balance, is Dropped. Otherwise the Request is Waiting: unfit Required lines join their
     * type's waitlist, unfit Optional lines are Dropped, and nothing is held. Returns the Request in
     * its new state. A Priority line, or a tiered Metered line, that does not fit counts as a fit when
     * it can Bump lower-ranked lines; the Bump is applied where its line is held, in this transaction (design scenario S5).
     *
     * @throws RuleViolation {@code INSUFFICIENT_BALANCE} with {@code shortfall}, {@code required},
     *     and {@code available}, while the Request stays a Draft; {@code WRONG_STATE} unless it is a
     *     Draft; {@code EMPTY_REQUEST} without lines; any line rule's code (such as
     *     {@code WINDOW_NOT_FUTURE})
     */
    @PreAuthorize("hasAuthority('MANAGER')")
    @Transactional
    public Request submit(Actor actor, RequestId id) {
        refuseEarly(actor, id);
        // Forget every entity read without a lock: what follows reads them again after the Request lock.
        entityManager.clear();

        RequestRow request = access.lockForChange(actor, id);
        requireState(request, RequestState.SUBMITTED, "submitted");
        List<RequestLineRow> rows = lines.findByRequestIdOrderById(request.id());
        requireLines(request, rows);
        Instant now = clock.instant();
        PlannerSettings current = settings.current();
        for (RequestLineRow row : rows) {
            if (row.allocationClass() == AllocationClass.MATCHED) {
                checkPersonLine(request, row);
            } else {
                rules.check(new ResourceTypeId(row.typeId()), row.amount(), row.startsAt(), row.endsAt(),
                        row.namedResourceId() == null ? null : new ResourceId(row.namedResourceId()));
            }
            rules.checkRecurrence(new ResourceTypeId(row.typeId()), row.startsAt(), row.endsAt(), row.recurrence());
            rules.checkPriority(new ResourceTypeId(row.typeId()), row.priority());
            row.lockQuote(views.currentQuote(row, current).map(Credits::amount).orElse(null));
            row.lockTierPremium(views.currentTierPremium(row, current).orElse(null));
        }
        request.submit(now);
        record(request, null, RequestState.DRAFT.name(), RequestState.SUBMITTED.name(), actor, now, "Quotes locked.");

        typeLock.lockTypes(new TreeSet<>(rows.stream().map(row -> new ResourceTypeId(row.typeId())).toList()));
        List<Evaluated> evaluated = rows.stream().map(row -> evaluateOrPlanBump(request, row)).toList();
        lockForBumps(request, evaluated);

        if (request.windowEndsAt() == null && evaluated.stream().anyMatch(Evaluated::needsApproval)) {
            request.startWindow(ObjectionWindow.endsAt(now, current.objectionWindowWorkingDays(), clock.getZone()));
        }
        settleMatchedLines(request, evaluated, actor, now);
        boolean awaitingApproval = evaluated.stream().anyMatch(line -> line.required() && line.needsApproval());
        boolean matchedLineShort = evaluated.stream()
                .anyMatch(line -> line.required() && line.matched() && !line.fits() && !line.needsApproval());
        boolean everyRequiredLineFits = evaluated.stream().filter(Evaluated::required).allMatch(Evaluated::fits);
        if (everyRequiredLineFits) {
            allocate(request, evaluated, actor, now);
        } else if (awaitingApproval && !matchedLineShort && request.windowRunsAt(now)) {
            toPending(request, evaluated, actor, now);
        } else {
            toWaiting(request, evaluated, actor, now);
        }
        routeApprovals(request, evaluated);
        log.info("event=request_submitted request={} team={} state={} actor={}", request.id(), request.teamId(),
                request.state(), actor.memberId().value());
        return views.session().request(request);
    }

    /**
     * The checks before any lock: scope (404), the Team's Manager (403), a Draft with lines, and the
     * Required Quotes within the Available Balance. Under the locks the state and lines are checked
     * again, and the Ledger checks the Balance again under the account lock.
     */
    private void refuseEarly(Actor actor, RequestId id) {
        RequestRow request = access.visible(actor, id);
        RequestAccess.requireTeamsManager(actor, request.teamId());
        requireState(request, RequestState.SUBMITTED, "submitted");
        List<RequestLineRow> rows = lines.findByRequestIdOrderById(request.id());
        requireLines(request, rows);
        Credits required = RequestViews.sum(views.session().lines(request, rows), true);
        ledger.requireAffordable(new TeamId(request.teamId()), required);
    }

    /**
     * Every Required line fits: hold the lines and their credits, Required lines first, each
     * evaluated again just before its Hold so that lines of this Request competing for the same
     * capacity see each other's Holds; then commit every Hold, post the Charges, and the Request is
     * Allocated. If a Required line stops fitting only because of this Request's own earlier Holds,
     * those Holds are cancelled and the Request waits instead.
     */
    private void allocate(RequestRow request, List<Evaluated> evaluated, Actor actor, Instant now) {
        TeamId team = new TeamId(request.teamId());
        List<Evaluated> held = new ArrayList<>();
        List<Evaluated> outcome = new ArrayList<>(evaluated);
        Map<Long, String> bumpNotes = new HashMap<>();
        List<RequestLineRow> freedByBumps = new ArrayList<>();
        for (Evaluated line : requiredFirst(evaluated)) {
            if (line.matched()) {
                continue;
            }
            Evaluation fit = line.fits() ? allocatorOf(line.row()).evaluate(line.snapshot()) : line.evaluation();
            Optional<BumpPlan> bump = fit.fits() ? Optional.empty() : planBumpAgain(line);
            if (bump.isPresent()) {
                fit = Evaluation.satisfiable();
            }
            if (!fit.fits() && line.required()) {
                for (Evaluated hold : held) {
                    allocatorOf(hold.row()).cancel(hold.snapshot());
                    ledger.releaseCredits(team, hold.snapshot().lineId());
                }
                outcome.set(outcome.indexOf(line), line.with(fit));
                toWaiting(request, outcome, actor, now);
                if (!bumpNotes.isEmpty()) {
                    // This Request's own Bumps were for nothing: the instances they cleared go to the
                    // waitlist, where the Bumped lines come first.
                    held.forEach(hold -> freedByBumps.add(hold.row()));
                }
                offerFreedCapacity(freedByBumps, now);
                return;
            }
            if (!fit.fits()) {
                drop(request, line.row(), fit.reason(), fit.message(), actor, now);
                continue;
            }
            BigDecimal quote = line.row().lockedQuote();
            if (!line.required() && quote != null && !affordable(team, quote)) {
                drop(request, line.row(), "INSUFFICIENT_BALANCE", "The Optional line's Quote of " + new Credits(quote)
                        + " credits no longer fits the Available Balance.", actor, now);
                continue;
            }
            if (bump.isPresent()) {
                BumpOutcome bumped = bump(request, line.row(), bump.get(), actor, now);
                bumpNotes.put(line.row().id(), bumped.note());
                freedByBumps.addAll(bumped.freed());
            } else {
                allocatorOf(line.row()).hold(line.snapshot());
            }
            if (quote != null) {
                ledger.holdCredits(team, line.snapshot().lineId(), new Credits(quote));
            }
            held.add(line);
        }

        List<ChargeSpec> charges = new ArrayList<>();
        for (Evaluated line : held) {
            allocatorOf(line.row()).commit(line.snapshot());
            BigDecimal quote = line.row().lockedQuote();
            if (quote != null) {
                charges.add(new ChargeSpec(team, line.snapshot().lineId(), new Credits(quote)));
            }
        }
        ledger.commitCharges(new RequestId(request.id()), charges);
        for (Evaluated line : held) {
            BigDecimal quote = line.row().lockedQuote();
            changeLine(request, line.row(), RequestLineState.ALLOCATED, actor, now,
                    (quote == null ? "No Charge: the type has no pricing settings." : "Charged " + new Credits(quote) + " credits.")
                            + bumpNotes.getOrDefault(line.row().id(), ""));
        }
        request.moveTo(RequestState.ALLOCATED);
        record(request, null, RequestState.SUBMITTED.name(), RequestState.ALLOCATED.name(), actor, now, null);
        Credits charged = charges.stream().map(ChargeSpec::amount).reduce(Credits.ZERO, Credits::plus);
        notifyManager(request, "Request " + request.id() + " is Allocated; its Charges total " + charged + " credits.");
        offerFreedCapacity(freedByBumps, now);
    }

    /**
     * A Required line does not fit: unfit Required lines join their type's waitlist, unfit Optional
     * lines are Dropped, the lines that fit wait with their Request, and nothing is held.
     */
    private void toWaiting(RequestRow request, List<Evaluated> evaluated, Actor actor, Instant now) {
        int waiting = 0;
        for (Evaluated line : evaluated) {
            if (line.matched()) {
                waiting += line.row().state() == RequestLineState.WAITING ? 1 : 0;
                continue;
            }
            if (line.fits()) {
                changeLine(request, line.row(), RequestLineState.EVALUATED, actor, now,
                        "Fits now; waits for the Request's other lines.");
            } else if (line.required()) {
                waitlistOf(line.row()).join(line.snapshot());
                changeLine(request, line.row(), RequestLineState.WAITING, actor, now,
                        line.evaluation().reason() + ": " + line.evaluation().message());
                waiting++;
            } else {
                drop(request, line.row(), line.evaluation().reason(), line.evaluation().message(), actor, now);
            }
        }
        request.moveTo(RequestState.WAITING);
        record(request, null, RequestState.SUBMITTED.name(), RequestState.WAITING.name(), actor, now,
                waiting == 1 ? "1 Required line waits for capacity." : waiting + " Required lines wait for capacity.");
        notifyManager(request, "Request " + request.id() + " is Waiting: "
                + (waiting == 1 ? "1 Required line waits for capacity." : waiting + " Required lines wait for capacity."));
    }

    private void drop(RequestRow request, RequestLineRow line, String reason, String message, Actor actor, Instant now) {
        changeLine(request, line, RequestLineState.DROPPED, actor, now, reason + ": " + message);
        notifyManager(request, "An Optional line of Request " + request.id() + " was Dropped: " + message);
    }

    /** Whether the Available Balance, Holds already placed in this transaction included, covers the Quote. */
    private boolean affordable(TeamId team, BigDecimal quote) {
        return quote.compareTo(ledger.account(team).available().amount()) <= 0;
    }

    private static List<Evaluated> requiredFirst(List<Evaluated> evaluated) {
        return evaluated.stream().sorted(Comparator.comparing(line -> !line.required())).toList();
    }

    // ---------------------------------------------------------------- withdraw

    /**
     * POST /api/requests/{id}/withdraw, from Draft or Waiting (Pending in a later increment): every
     * line is Canceled, which takes it off its waitlist and expires any Hold, and held credits are
     * released. Returns the Request, now Withdrawn. A Waiting Request that still has an Allocated,
     * PartlyReleased, or Loaned line, as a Bump leaves it, is refused as {@link #reopenForEdit} refuses
     * it: cancelling would leave that line's capacity taken and its Charge standing (#27). The Manager
     * Releases those lines first.
     *
     * @throws RuleViolation {@code WRONG_STATE} from any other state, such as Allocated, or while a line
     *     is still allocated
     */
    @PreAuthorize("hasAuthority('MANAGER')")
    @Transactional
    public Request withdraw(Actor actor, RequestId id) {
        RequestRow request = access.lockForChange(actor, id);
        requireState(request, RequestState.WITHDRAWN, "withdrawn");
        List<RequestLineRow> rows = lines.findByRequestIdOrderById(request.id());
        if (rows.stream().anyMatch(row -> row.state() == RequestLineState.ALLOCATED
                || row.state() == RequestLineState.PARTLY_RELEASED || row.state() == RequestLineState.LOANED)) {
            throw new RuleViolation("WRONG_STATE", "Release its allocated lines first");
        }
        Instant now = clock.instant();
        String from = request.state().name();
        List<RequestLineRow> held = rows.stream().filter(row -> row.state() == RequestLineState.HELD).toList();
        if (!request.isDraft()) {
            TeamId team = new TeamId(request.teamId());
            typeLock.lockTypes(new TreeSet<>(rows.stream().map(row -> new ResourceTypeId(row.typeId())).toList()));
            for (RequestLineRow row : rows) {
                allocatorOf(row).cancel(snapshot(request, row));
                ledger.releaseCredits(team, new RequestLineId(row.id()));
            }
        }
        for (RequestLineRow row : rows) {
            if (row.state() != RequestLineState.DROPPED) {
                changeLine(request, row, RequestLineState.CANCELED, actor, now, null);
            }
        }
        request.moveTo(RequestState.WITHDRAWN);
        record(request, null, from, RequestState.WITHDRAWN.name(), actor, now, null);
        notifyManager(request, "Request " + request.id() + " was withdrawn.");
        log.info("event=request_withdrawn request={} team={} from={} actor={}", request.id(), request.teamId(), from,
                actor.memberId().value());
        for (RequestLineRow row : held) {
            onCapacityFreed(row.allocationClass(), new ResourceTypeId(row.typeId()), RequestViews.window(row), now);
        }
        return views.session().request(request);
    }

    // ---------------------------------------------------------------- detail

    /**
     * GET /api/requests/{id}: the Request's state; each line with its state, the Resources it is
     * allocated on, its locked Quote, why it waits or was Dropped, and its waitlist position; and the
     * history, oldest first. A Capacity Planner may read any Team's.
     */
    @PreAuthorize("hasAnyAuthority('MANAGER', 'PLANNER')")
    public RequestDetail detail(Actor actor, RequestId id) {
        return detailOf(access.visible(actor, id));
    }

    private RequestDetail detailOf(RequestRow request) {
        List<RequestEventRow> history = events.findByRequestIdOrderByAtAscIdAsc(request.id());
        Map<Long, String> lastNoteByLine = new HashMap<>();
        for (RequestEventRow event : history) {
            if (event.lineId() != null) {
                lastNoteByLine.put(event.lineId(), event.note());
            }
        }
        RequestViews.Session session = views.session();
        List<LineDetail> shown = lines.findByRequestIdOrderById(request.id()).stream()
                .map(row -> lineDetail(session.line(request, row), lastNoteByLine.get(row.id())))
                .toList();
        Map<Long, String> names = new HashMap<>();
        List<RequestEvent> timeline = history.stream().map(event -> new RequestEvent(
                event.at(),
                event.lineId() == null ? null : new RequestLineId(event.lineId()),
                event.fromState(),
                event.toState(),
                event.actorId() == null ? null : new MemberId(event.actorId()),
                event.actorId() == null ? null
                        : names.computeIfAbsent(event.actorId(), member -> members.summary(new MemberId(member)).name()),
                event.note())).toList();
        return new RequestDetail(session.request(request), shown, timeline);
    }

    private LineDetail lineDetail(RequestLine line, String lastNote) {
        String reason = null;
        String message = null;
        boolean explained = line.state() == RequestLineState.WAITING || line.state() == RequestLineState.DROPPED
                || line.state() == RequestLineState.REFUSED || line.state() == RequestLineState.CANCELED;
        if (explained && lastNote != null) {
            Matcher matcher = REASON_NOTE.matcher(lastNote);
            if (matcher.matches()) {
                reason = matcher.group(1);
                message = matcher.group(2);
            }
        }
        List<LineDetail.AssignedResource> assigned = line.allocationClass() == AllocationClass.EXCLUSIVE
                ? allocation.resourcesOf(line.id()).stream()
                        .map(resource -> new LineDetail.AssignedResource(resource, inventory.resource(resource).name()))
                        .toList()
                : List.of();
        Integer position = line.state() == RequestLineState.WAITING
                ? allocation.waitlistPosition(line.id()).orElse(null)
                : null;
        boolean matched = line.allocationClass() == AllocationClass.MATCHED;
        return new LineDetail(line, assigned, reason, message, position, allocation.allocatedParts(line.id()),
                matched ? candidatesOf(line.id()) : List.of(), matched ? allocation.loansFor(line.id()) : List.of());
    }

    // ---------------------------------------------------------------- steps

    /** @throws RuleViolation {@code WRONG_STATE} unless a transition leads from the Request's state to {@code next} */
    private static void requireState(RequestRow request, RequestState next, String verb) {
        if (!request.state().canBecome(next)) {
            throw new RuleViolation("WRONG_STATE", "Request " + request.id() + " is "
                    + request.state().name().toLowerCase() + "; it cannot be " + verb + ".");
        }
    }

    private static void requireLines(RequestRow request, List<RequestLineRow> rows) {
        if (rows.isEmpty()) {
            throw new RuleViolation("EMPTY_REQUEST", "Request " + request.id() + " has no lines; add one before submitting.");
        }
    }

    /** The copy of a submitted line that Allocation works on, with its occurrences in the company time zone. */
    private LineSnapshot snapshot(RequestRow request, RequestLineRow row) {
        boolean metered = row.allocationClass() == AllocationClass.METERED;
        return new LineSnapshot(
                new RequestLineId(row.id()),
                new RequestId(request.id()),
                new TeamId(request.teamId()),
                new ResourceTypeId(row.typeId()),
                row.allocationClass(),
                metered ? 1 : row.amount(),
                metered ? row.amount() : null,
                RequestViews.window(row),
                Optional.ofNullable(row.namedResourceId()).map(ResourceId::new),
                row.required(),
                row.priority(),
                request.submittedAt(),
                row.bumped(),
                row.occurrences(clock.getZone()),
                Optional.ofNullable(row.namedMemberId()).map(MemberId::new),
                row.skills().stream().map(SkillId::new).collect(Collectors.toSet()),
                row.tierPremium());
    }

    private Allocator allocatorOf(RequestLineRow row) {
        return allocators.forClass(row.allocationClass());
    }

    private Waitlistable waitlistOf(RequestLineRow row) {
        return allocators.capability(row.allocationClass(), Waitlistable.class)
                .orElseThrow(() -> new IllegalStateException(row.allocationClass() + " lines do not wait."));
    }

    private void changeLine(RequestRow request, RequestLineRow line, RequestLineState to, Actor actor, Instant at,
            String note) {
        String from = line.state().name();
        line.setState(to);
        record(request, line.id(), from, to.name(), actor, at, note);
    }

    /** Writes one {@code request_event}; a null actor is the system. */
    private void record(RequestRow request, Long lineId, String from, String to, Actor actor, Instant at, String note) {
        events.save(new RequestEventRow(request.id(), lineId, from, to,
                actor == null ? null : actor.memberId().value(), at, note));
    }

    /**
     * A line with its evaluation under the type locks; {@code plan} is the Bump plan that made a
     * Priority line count as a fit at submission ({@link #evaluateOrPlanBump}), empty otherwise.
     */
    private record Evaluated(RequestLineRow row, LineSnapshot snapshot, Evaluation evaluation,
            Optional<BumpPlan> plan) {

        Evaluated(RequestLineRow row, LineSnapshot snapshot, Evaluation evaluation) {
            this(row, snapshot, evaluation, Optional.empty());
        }

        boolean required() {
            return row.required();
        }

        boolean fits() {
            return evaluation.fits();
        }

        boolean matched() {
            return row.allocationClass() == AllocationClass.MATCHED;
        }

        boolean needsApproval() {
            return evaluation.outcome() == Evaluation.Outcome.NEEDS_APPROVAL;
        }

        Evaluated with(Evaluation newer) {
            return new Evaluated(row, snapshot, newer, plan);
        }
    }

    // ---------------------------------------------------------------- jobs: waitlist expiry

    /**
     * (Unscoped, for {@code DueWorkJob}) Takes every waiting line whose window started at or before
     * {@code now} off its waitlist (SRS Exclusive.Waitlist.Expire): the line stays Waiting, and so
     * does its Request, until the Manager edits or withdraws it; a line event records the expiry with
     * the system as actor. A line whose window has not started is never touched.
     *
     * <p>Each line is its own transaction, in the lock order of every transition (the Request, then
     * the line's type), and is checked again under the locks. A line that fails is logged with its
     * id and the run moves on; the next run retries it, since its entry is still there. Returns the
     * number of lines taken off.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int expireWaitingLines(Instant now) {
        int expired = 0;
        for (WaitingLine waiting : allocation.waitingStartedBy(now)) {
            try {
                if (Boolean.TRUE.equals(transactions.execute(status -> expireWaitingLine(waiting.lineId(), now)))) {
                    expired++;
                }
            } catch (RuntimeException e) {
                log.error("event=waitlist_expiry_failed line={} cause=\"{}\"", waiting.lineId().value(), e.getMessage(), e);
            }
        }
        return expired;
    }

    /** One line's expiry, in the caller's transaction. False when there was nothing to do. */
    private boolean expireWaitingLine(RequestLineId lineId, Instant now) {
        Long requestId = lines.findRequestIdById(lineId.value())
                .orElseThrow(() -> new IllegalStateException("Line " + lineId.value() + " does not exist."));
        RequestRow request = access.lockForSystem(new RequestId(requestId));
        RequestLineRow row = lines.findById(lineId.value()).orElseThrow();
        if (row.startsAt().isAfter(now)) {
            return false;
        }
        typeLock.lockTypes(new TreeSet<>(List.of(new ResourceTypeId(row.typeId()))));
        if (allocation.waitlistPosition(lineId).isEmpty()) {
            return false;
        }
        if (row.state() != RequestLineState.WAITING) {
            throw new IllegalStateException("Line " + lineId.value() + " is on the waitlist but is "
                    + row.state().name().toLowerCase() + ", not waiting.");
        }
        waitlistOf(row).leave(snapshot(request, row));
        record(request, row.id(), RequestLineState.WAITING.name(), RequestLineState.WAITING.name(), null, now,
                "WINDOW_STARTED: The line's window started before capacity freed, so it left the waitlist."
                        + " Edit or withdraw the Request.");
        log.info("event=waitlist_expired request={} line={} actor=system", request.id(), row.id());
        return true;
    }

    /** A {@code REQUEST_UPDATE} notice to the Manager of the Request's Team, linking to the Request. */
    private void notifyManager(RequestRow request, String text) {
        members.findManagerOf(new TeamId(request.teamId())).ifPresent(manager ->
                notifier.notify(manager, NotificationKind.REQUEST_UPDATE, text, "/requests/" + request.id()));
    }

    /**
     * The line's number in its Request ({@link LineNumbers}), reading the Request's lines; for a text
     * whose caller has not loaded them.
     */
    private int numberOf(RequestLineRow line) {
        return LineNumbers.of(lines.findByRequestIdOrderById(line.requestId()), line);
    }

    // ---------------------------------------------------------------- release and the waitlist fill

    /**
     * POST /api/requests/{id}/lines/{lineId}/release (Release.Line, Release.Refund; design scenario
     * S6). In one transaction: lock the Request, then the line's type; give back the part
     * ({@link Allocator#release}), the rest keeping its instances and prices; post one Refund, the
     * sum over the released pieces of their share of the locked Quote times the Refund Schedule's
     * fraction for the lead time to the start of their occurrence; record the Release, with the part,
     * lead times, fractions, and Refund, in the line's history; and offer the freed capacity to the
     * waitlist ({@link #onCapacityFreed}). The line is Released when nothing of it stays allocated,
     * PartlyReleased otherwise. Returns the line and its Refund.
     *
     * @throws NotFoundException for another Team's Request, or a line not on it
     * @throws RuleViolation {@code NOT_ALLOCATED} unless the line is an allocated Exclusive or Metered
     *     line and the part lies inside its live allocation and has not started; the other codes of
     *     {@link Allocator#release}
     */
    @PreAuthorize("hasAuthority('MANAGER')")
    @Transactional
    public ReleaseOutcome releaseLine(Actor actor, RequestId id, RequestLineId lineId, ReleasePart part) {
        RequestRow request = access.lockForChange(actor, id);
        RequestLineRow line = releasableLine(request, lineId);
        Instant now = clock.instant();
        ResourceTypeId type = new ResourceTypeId(line.typeId());
        typeLock.lockTypes(new TreeSet<>(List.of(type)));

        Released released = allocatorOf(line).release(snapshot(request, line), part);
        RefundQuote refund = refunds.quote(line, released, now);
        ledger.refund(new TeamId(request.teamId()), lineId, refund.refund());
        changeLine(request, line, released.nothingLeft() ? RequestLineState.RELEASED : RequestLineState.PARTLY_RELEASED,
                actor, now, refunds.note(refund, describe(part)));
        notifyManager(request, "Line " + numberOf(line) + " of Request " + request.id() + " was "
                + (released.nothingLeft() ? "Released" : "partly Released") + "; Refund " + refund.refund() + " credits.");
        log.info("event=line_released request={} line={} team={} refund={} actor={}", request.id(), line.id(),
                request.teamId(), refund.refund(), actor.memberId().value());

        onCapacityFreed(line.allocationClass(), type, freedWindow(released), now);
        return new ReleaseOutcome(views.session().line(request, line), refund);
    }

    /**
     * GET /api/requests/{id}/lines/{lineId}/release-preview: the Refund a Release of this part would
     * post now, for the Manager to see before confirming. Changes nothing and takes no lock.
     *
     * @throws RuleViolation the codes of {@link #releaseLine}
     */
    @PreAuthorize("hasAuthority('MANAGER')")
    public RefundQuote previewRelease(Actor actor, RequestId id, RequestLineId lineId, ReleasePart part) {
        RequestRow request = access.visible(actor, id);
        RequestAccess.requireTeamsManager(actor, request.teamId());
        RequestLineRow line = releasableLine(request, lineId);
        Released released = allocation.previewRelease(snapshot(request, line), part);
        return refunds.quote(line, released, clock.instant());
    }

    /** The line, if it is on the Request ({@code NotFoundException}) and allocated ({@code NOT_ALLOCATED}). */
    private RequestLineRow releasableLine(RequestRow request, RequestLineId lineId) {
        RequestLineRow line = lines.findById(lineId.value())
                .filter(row -> row.requestId().equals(request.id()))
                .orElseThrow(() -> new NotFoundException(
                        "Line " + lineId.value() + " is not on Request " + request.id() + "."));
        boolean allocated = line.state() == RequestLineState.ALLOCATED
                || line.state() == RequestLineState.PARTLY_RELEASED;
        if (!allocated || line.allocationClass() == AllocationClass.MATCHED) {
            throw new RuleViolation("NOT_ALLOCATED", "Line " + numberOf(line) + " is "
                    + line.state().name().toLowerCase().replace('_', ' ')
                    + "; only an allocated Exclusive or Metered line can be released.");
        }
        return line;
    }

    private String describe(ReleasePart part) {
        return switch (part) {
            case ReleasePart.WholeLine whole -> "the whole line";
            case ReleasePart.Occurrences occurrences -> occurrences.starts().stream().map(refunds::describe)
                    .collect(Collectors.joining(", ", "the occurrences of ", ""));
            case ReleasePart.EarlierEnd earlier -> "the hours from " + refunds.describe(earlier.newEnd());
            case ReleasePart.FewerUnits fewer -> "units, keeping " + fewer.newUnits();
        };
    }

    /** From the earliest released hour to the latest. */
    private static TimeWindow freedWindow(Released released) {
        Instant start = released.pieces().stream().map(piece -> piece.released().start())
                .min(Comparator.naturalOrder()).orElseThrow();
        Instant end = released.pieces().stream().map(piece -> piece.released().end())
                .max(Comparator.naturalOrder()).orElseThrow();
        return new TimeWindow(start, end);
    }

    /**
     * Offers capacity freed on a type to its waitlist (Lifecycle.Waiting.Reevaluate; design
     * {@code onCapacityFreed}): for each waiting line overlapping the freed window, in waitlist order
     * (Bumped, Priority, submission time), its Request is allocated at its locked Quotes if every
     * Required line fits at once and the Team can still afford them; otherwise it keeps its places
     * and the next is tried. A line whose start has passed is skipped. Runs inside the freeing
     * transaction, which holds the freed type; it then locks each waiting Request, its types, and its
     * account, the one path that takes a type after an account, which the one retry covers.
     */
    private void onCapacityFreed(AllocationClass allocationClass, ResourceTypeId type, TimeWindow freed, Instant now) {
        Optional<Waitlistable> waitlist = allocators.capability(allocationClass, Waitlistable.class);
        if (waitlist.isEmpty()) {
            return;
        }
        Set<Long> tried = new HashSet<>();
        for (WaitingLine waiting : waitlist.get().waitingFor(type, freed)) {
            if (!waiting.window().start().isAfter(now)) {
                continue;
            }
            lines.findRequestIdById(waiting.lineId().value())
                    .filter(tried::add)
                    .ifPresent(request -> fillFromWaitlist(request, now));
        }
    }

    /**
     * Allocates a waiting Request if every Required line fits now and its Team can afford the Required
     * Quotes (Lifecycle.Waiting.Reevaluate): all or nothing, never part of the Request.
     */
    private void fillFromWaitlist(Long requestId, Instant now) {
        RequestRow request = access.lockForSystem(new RequestId(requestId));
        List<RequestLineRow> all = lines.findByRequestIdOrderById(request.id());
        boolean hasPersonLines = all.stream().anyMatch(row -> row.allocationClass() == AllocationClass.MATCHED
                && row.state() != RequestLineState.CANCELED && row.state() != RequestLineState.DROPPED);
        if (hasPersonLines && requiredPersonLinesApproved(all)
                && EnumSet.of(RequestState.PENDING, RequestState.WAITING).contains(request.state())) {
            typeLock.lockTypes(new TreeSet<>(all.stream().map(row -> new ResourceTypeId(row.typeId())).toList()));
            allocateApproved(request, all, null, now);
            return;
        }
        if (request.state() != RequestState.WAITING) {
            return;
        }
        List<RequestLineRow> open = all.stream()
                .filter(row -> row.state() == RequestLineState.WAITING || row.state() == RequestLineState.EVALUATED)
                .toList();
        typeLock.lockTypes(new TreeSet<>(open.stream().map(row -> new ResourceTypeId(row.typeId())).toList()));
        List<Evaluated> evaluated = open.stream().map(row -> {
            LineSnapshot snapshot = snapshot(request, row);
            return new Evaluated(row, snapshot, allocatorOf(row).evaluate(snapshot));
        }).toList();
        if (!evaluated.stream().filter(Evaluated::required).allMatch(Evaluated::fits)) {
            return;
        }
        boolean hasRequiredPersonLines = all.stream().anyMatch(row -> row.required()
                && row.allocationClass() == AllocationClass.MATCHED && row.state() != RequestLineState.CANCELED);
        if (hasRequiredPersonLines) {
            // Approvals are missing (when all are in, allocateApproved ran above): back to Pending while
            // the window runs.
            if (request.windowRunsAt(now) && personLinesOpen(all)) {
                backToPending(request, evaluated, null, now);
            }
            return;
        }
        TeamId team = new TeamId(request.teamId());
        BigDecimal required = evaluated.stream()
                .filter(Evaluated::required)
                .map(line -> line.row().lockedQuote())
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (required.compareTo(ledger.lockedAvailable(team).amount()) > 0) {
            log.info("event=waitlist_fill_unaffordable request={} team={} required={}", request.id(), team.value(),
                    required);
            return;
        }
        allocateFromWaitlist(request, evaluated, now);
    }

    /**
     * Allocates a waiting Request whose Required lines fit, by the steps of {@code allocate}: hold
     * each line, Required first, evaluated again so its own lines see each other; drop an Optional
     * line that no longer fits or is unaffordable; then commit, charge the locked Quotes, and take the
     * lines off the waitlist. If a Required line stops fitting only because of this Request's own
     * Holds, they are undone and the Request keeps its places. The system is the actor.
     */
    private void allocateFromWaitlist(RequestRow request, List<Evaluated> evaluated, Instant now) {
        TeamId team = new TeamId(request.teamId());
        List<Evaluated> held = new ArrayList<>();
        for (Evaluated line : requiredFirst(evaluated)) {
            Evaluation fit = line.fits() ? allocatorOf(line.row()).evaluate(line.snapshot()) : line.evaluation();
            if (!fit.fits() && line.required()) {
                for (Evaluated hold : held) {
                    allocatorOf(hold.row()).cancel(hold.snapshot());
                    ledger.releaseCredits(team, hold.snapshot().lineId());
                    if (hold.row().state() == RequestLineState.WAITING) {
                        waitlistOf(hold.row()).join(hold.snapshot());
                    }
                }
                return;
            }
            if (!fit.fits()) {
                drop(request, line.row(), fit.reason(), fit.message(), null, now);
                continue;
            }
            BigDecimal quote = line.row().lockedQuote();
            if (!line.required() && quote != null && !affordable(team, quote)) {
                drop(request, line.row(), "INSUFFICIENT_BALANCE", "The Optional line's Quote of " + new Credits(quote)
                        + " credits no longer fits the Available Balance.", null, now);
                continue;
            }
            allocatorOf(line.row()).hold(line.snapshot());
            if (quote != null) {
                ledger.holdCredits(team, line.snapshot().lineId(), new Credits(quote));
            }
            held.add(line);
        }

        List<ChargeSpec> charges = new ArrayList<>();
        for (Evaluated line : held) {
            allocatorOf(line.row()).commit(line.snapshot());
            if (line.row().state() == RequestLineState.WAITING) {
                waitlistOf(line.row()).leave(line.snapshot());
            }
            BigDecimal quote = line.row().lockedQuote();
            if (quote != null) {
                charges.add(new ChargeSpec(team, line.snapshot().lineId(), new Credits(quote)));
            }
        }
        ledger.commitChargesBySystem(new RequestId(request.id()), charges);
        for (Evaluated line : held) {
            BigDecimal quote = line.row().lockedQuote();
            changeLine(request, line.row(), RequestLineState.ALLOCATED, null, now, "Allocated from the waitlist: "
                    + (quote == null ? "no Charge, the type has no pricing settings." : "charged the locked Quote of "
                            + new Credits(quote) + " credits."));
        }
        request.moveTo(RequestState.ALLOCATED);
        record(request, null, RequestState.WAITING.name(), RequestState.ALLOCATED.name(), null, now,
                "Capacity freed and every Required line fits: allocated from the waitlist.");
        members.findManagerOf(team).ifPresent(manager -> notifier.notify(manager, NotificationKind.WAITLIST_FILLED,
                "Request " + request.id() + " is Allocated from the waitlist: capacity freed and every Required"
                        + " line fits.", "/requests/" + request.id()));
        log.info("event=waitlist_filled request={} team={} lines={}", request.id(), team.value(), held.size());
    }

    // ---------------------------------------------------------------- Person lines: submission

    /** Checks a submitted Person line again, as when it was added ({@link PersonLineRules}). */
    private void checkPersonLine(RequestRow request, RequestLineRow row) {
        personRules.check(new TeamId(request.teamId()), new ResourceTypeId(row.typeId()), row.amount(), row.startsAt(),
                row.endsAt(), null, row.namedMemberId() == null ? null : new MemberId(row.namedMemberId()),
                row.skills().stream().map(SkillId::new).toList());
    }

    /**
     * The Person lines' states at submission: a line that needs approval awaits its Candidates'
     * selection or approval; a Required line with too few eligible Members waits with its reason; an
     * Optional one is Dropped.
     */
    private void settleMatchedLines(RequestRow request, List<Evaluated> evaluated, Actor actor, Instant now) {
        for (Evaluated line : evaluated) {
            if (!line.matched()) {
                continue;
            }
            if (line.needsApproval()) {
                changeLine(request, line.row(), RequestLineState.AWAITING_APPROVAL, actor, now,
                        line.row().namedMemberId() != null ? "Awaiting the approval of the named Person's Manager."
                                : "Awaiting the selection of " + line.row().amount() + " from the Shortlist.");
            } else if (!line.fits() && line.required()) {
                changeLine(request, line.row(), RequestLineState.WAITING, actor, now,
                        line.evaluation().reason() + ": " + line.evaluation().message());
            } else if (!line.fits()) {
                drop(request, line.row(), line.evaluation().reason(), line.evaluation().message(), actor, now);
            }
        }
    }

    /**
     * A Required Person line needs approval: the Request is Pending until its Objection Window ends,
     * with its Exclusive and Metered lines Held ({@link #placeHolds}).
     */
    private void toPending(RequestRow request, List<Evaluated> evaluated, Actor actor, Instant now) {
        placeHolds(request, evaluated, actor, now);
        request.moveTo(RequestState.PENDING);
        record(request, null, RequestState.SUBMITTED.name(), RequestState.PENDING.name(), actor, now,
                "Objection Window until " + refunds.describe(request.windowEndsAt()) + ".");
        notifyManager(request, "Request " + request.id() + " is Pending until " + refunds.describe(request.windowEndsAt())
                + ": its Person lines await selection and approval, and its other lines are Held.");
    }

    /**
     * Holds the Request's Exclusive and Metered lines that fit, with their credits, Required lines
     * first, each evaluated again so the Request's own Holds count (design {@code placeHolds}). A
     * Required line that does not fit waits on its type's waitlist; an Optional one that does not fit,
     * or no longer fits the Balance, is Dropped. Does nothing once the window has ended.
     */
    private void placeHolds(RequestRow request, List<Evaluated> evaluated, Actor actor, Instant now) {
        if (!request.windowRunsAt(now)) {
            return;
        }
        TeamId team = new TeamId(request.teamId());
        List<RequestLineRow> freedByBumps = new ArrayList<>();
        for (Evaluated line : requiredFirst(evaluated)) {
            if (line.matched()) {
                continue;
            }
            Evaluation fit = allocatorOf(line.row()).evaluate(line.snapshot());
            Optional<BumpPlan> bump = fit.fits() ? Optional.empty() : planBumpAgain(line);
            if (bump.isPresent()) {
                fit = Evaluation.satisfiable();
            }
            if (!fit.fits() && line.required()) {
                waitlistOf(line.row()).join(line.snapshot());
                if (line.row().state() != RequestLineState.WAITING) {
                    changeLine(request, line.row(), RequestLineState.WAITING, actor, now, fit.reason() + ": " + fit.message());
                }
                continue;
            }
            if (!fit.fits()) {
                drop(request, line.row(), fit.reason(), fit.message(), actor, now);
                continue;
            }
            BigDecimal quote = line.row().lockedQuote();
            if (!line.required() && quote != null && !affordable(team, quote)) {
                drop(request, line.row(), "INSUFFICIENT_BALANCE", "The Optional line's Quote of " + new Credits(quote)
                        + " credits no longer fits the Available Balance.", actor, now);
                continue;
            }
            if (line.row().state() == RequestLineState.WAITING) {
                waitlistOf(line.row()).leave(line.snapshot());
            }
            String bumpNote = "";
            if (bump.isPresent()) {
                BumpOutcome bumped = bump(request, line.row(), bump.get(), actor, now);
                bumpNote = bumped.note();
                freedByBumps.addAll(bumped.freed());
            } else {
                allocatorOf(line.row()).hold(line.snapshot());
            }
            if (quote != null) {
                ledger.holdCredits(team, line.snapshot().lineId(), new Credits(quote));
            }
            changeLine(request, line.row(), RequestLineState.HELD, actor, now, "Held until the Objection Window ends at "
                    + refunds.describe(request.windowEndsAt()) + (quote == null ? "." : "; " + new Credits(quote)
                    + " credits held.") + bumpNote);
        }
        offerFreedCapacity(freedByBumps, now);
    }

    /** Selects each named Person whose line needs approval: naming counts as the Manager's selection. */
    private void routeApprovals(RequestRow request, List<Evaluated> evaluated) {
        for (Evaluated line : evaluated) {
            if (line.matched() && line.needsApproval() && line.row().namedMemberId() != null) {
                approvalDriven().select(line.snapshot(), List.of(new MemberId(line.row().namedMemberId())));
            }
        }
    }

    /**
     * Whether every Required Person line is awaiting approval or approved: no Required Person line
     * lacks Candidates for good. Only then may a Waiting Request go back to Pending.
     */
    private static boolean personLinesOpen(List<RequestLineRow> rows) {
        return rows.stream()
                .filter(row -> row.required() && row.allocationClass() == AllocationClass.MATCHED)
                .allMatch(row -> row.state() == RequestLineState.AWAITING_APPROVAL
                        || row.state() == RequestLineState.APPROVED);
    }

    /**
     * Waiting back to Pending while the window runs (design: {@code placeHolds}, window not
     * restarted): the lines that fit are Held again if the Team can afford the Required ones, which is
     * checked under the account lock first so that nothing throws inside another transition. Returns
     * whether the Request is Pending now.
     */
    private boolean backToPending(RequestRow request, List<Evaluated> evaluated, Actor actor, Instant now) {
        TeamId team = new TeamId(request.teamId());
        BigDecimal required = evaluated.stream()
                .filter(line -> !line.matched() && line.required())
                .map(line -> line.row().lockedQuote())
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (required.compareTo(ledger.lockedAvailable(team).amount()) > 0) {
            log.info("event=pending_unaffordable request={} team={} required={}", request.id(), team.value(), required);
            return false;
        }
        placeHolds(request, evaluated, actor, now);
        request.moveTo(RequestState.PENDING);
        record(request, null, RequestState.WAITING.name(), RequestState.PENDING.name(), actor, now,
                "Approvals outstanding: Pending again; the Objection Window still ends at "
                        + refunds.describe(request.windowEndsAt()) + ".");
        notifyManager(request, "Request " + request.id() + " is Pending again until "
                + refunds.describe(request.windowEndsAt()) + ".");
        return true;
    }

    // ---------------------------------------------------------------- Person lines: Shortlist and selection

    /**
     * GET /api/requests/{id}/lines/{lineId}/shortlist (Matched.Shortlist.Build): the Person line's
     * Shortlist, computed now. The system selects no one. A Capacity Planner may read any Team's.
     *
     * @throws NotFoundException for a Request out of scope, or a line not on it
     * @throws RuleViolation {@code WRONG_STATE} for a line that is not a Person line, or a Request
     *     not yet submitted
     */
    @PreAuthorize("hasAnyAuthority('MANAGER', 'PLANNER')")
    public Shortlist shortlist(Actor actor, RequestId id, RequestLineId lineId) {
        RequestRow request = access.visible(actor, id);
        RequestLineRow line = personLine(request, lineId);
        return approvalDriven().buildShortlist(snapshot(request, line));
    }

    /**
     * POST /api/requests/{id}/lines/{lineId}/candidates (Matched.Approve.Route): the requesting
     * Manager selects Candidates from the Shortlist; together with those Outstanding or Approved they
     * must be exactly the line's quantity. Each gets an approval request to their own Manager and a
     * notice. A Waiting Request whose window still runs goes back to Pending with its Holds; the
     * window is not restarted. Returns the Request's detail.
     *
     * @throws RuleViolation {@code LINE_NOT_ATOMIC}, {@code NOT_A_CANDIDATE}, {@code OWN_TEAM};
     *     {@code WRONG_STATE} unless the Request is Pending, Waiting, or Allocated and the line awaits
     *     Candidates
     */
    @PreAuthorize("hasAuthority('MANAGER')")
    @Transactional
    public RequestDetail selectCandidates(Actor actor, RequestId id, RequestLineId lineId, List<MemberId> picked) {
        RequestRow request = access.lockForChange(actor, id);
        RequestLineRow line = personLine(request, lineId);
        boolean open = line.state() == RequestLineState.AWAITING_APPROVAL || line.state() == RequestLineState.WAITING
                || line.state() == RequestLineState.REFUSED;
        if (!open || !EnumSet.of(RequestState.PENDING, RequestState.WAITING, RequestState.ALLOCATED)
                .contains(request.state())) {
            throw new RuleViolation("WRONG_STATE", "Line " + numberOf(line) + " is "
                    + line.state().name().toLowerCase().replace('_', ' ') + " on a "
                    + request.state().name().toLowerCase() + " Request; it takes no Candidates now.");
        }
        Instant now = clock.instant();
        List<RequestLineRow> rows = lines.findByRequestIdOrderById(request.id());
        typeLock.lockTypes(new TreeSet<>(rows.stream().map(row -> new ResourceTypeId(row.typeId())).toList()));
        boolean lapsed = request.windowEndsAt() != null && !request.windowRunsAt(now);
        approvalDriven().select(snapshot(request, line), picked, lapsed);
        String names = picked.stream().map(member -> members.summary(member).name()).collect(Collectors.joining(", "));
        changeLine(request, line, RequestLineState.AWAITING_APPROVAL, actor, now, "Selected " + names
                + (lapsed ? "; the Objection Window has ended, so the Capacity Planner decides." : "; approval requested."));
        if (request.state() == RequestState.WAITING && request.windowRunsAt(now) && personLinesOpen(rows)) {
            List<Evaluated> capacity = rows.stream()
                    .filter(row -> row.allocationClass() != AllocationClass.MATCHED)
                    .filter(row -> row.state() == RequestLineState.EVALUATED || row.state() == RequestLineState.WAITING)
                    .map(row -> {
                        LineSnapshot snapshot = snapshot(request, row);
                        return new Evaluated(row, snapshot, allocatorOf(row).evaluate(snapshot));
                    })
                    .toList();
            backToPending(request, capacity, actor, now);
        }
        log.info("event=candidates_selected request={} line={} candidates={} actor={}", request.id(), line.id(),
                picked.stream().map(member -> Long.toString(member.value())).collect(Collectors.joining(",")),
                actor.memberId().value());
        return detailOf(request);
    }

    /** The line, if it is a Person line on the Request and the Request was submitted. */
    private RequestLineRow personLine(RequestRow request, RequestLineId lineId) {
        RequestLineRow line = lines.findById(lineId.value())
                .filter(row -> row.requestId().equals(request.id()))
                .orElseThrow(() -> new NotFoundException(
                        "Line " + lineId.value() + " is not on Request " + request.id() + "."));
        if (line.allocationClass() != AllocationClass.MATCHED || request.submittedAt() == null) {
            throw new RuleViolation("WRONG_STATE", "Line " + numberOf(line)
                    + (request.submittedAt() == null ? " is in a Draft; submit the Request first."
                            : " is not a Person line; it has no Shortlist."));
        }
        return line;
    }

    // ---------------------------------------------------------------- approvals

    /**
     * GET /api/approvals: the approvals the caller decides, oldest first, each with the requesting
     * Team, the days, the Earning, and the end of the Objection Window. For a lending Manager, the
     * Outstanding approvals addressed to them that are not escalated, and those a Capacity Planner
     * decided for them after escalation (state and decider shown); for a Capacity Planner, every
     * escalated Outstanding approval as well (SRS Matched.Escalate).
     */
    @PreAuthorize("hasAnyAuthority('MANAGER', 'PLANNER')")
    public List<ApprovalView> approvals(Actor actor) {
        List<Approval> shown = new ArrayList<>(allocation.approvalsAwaiting(actor.memberId()));
        shown.addAll(allocation.decidedOnEscalation(actor.memberId()));
        if (actor.has(Role.PLANNER)) {
            shown.addAll(allocation.escalatedOutstanding());
        }
        Map<Long, Approval> byId = new java.util.TreeMap<>();
        shown.forEach(approval -> byId.putIfAbsent(approval.id().value(), approval));
        return byId.values().stream().map(this::view).toList();
    }

    /**
     * GET /api/escalations (SRS Matched.Escalate, Planner.Settings; design {@code escalations()}): the
     * Requests with escalated Outstanding approvals, the longest lapsed first, each with its
     * Candidates, the silent lending Managers, and when the Objection Window lapsed. The Capacity
     * Planner decides each through {@link #decideApproval}.
     */
    @PreAuthorize("hasAuthority('PLANNER')")
    public List<EscalatedRequest> escalations(Actor actor) {
        Map<RequestId, List<Approval>> byRequest = allocation.escalatedOutstanding().stream()
                .collect(Collectors.groupingBy(Approval::requestId, java.util.LinkedHashMap::new, Collectors.toList()));
        BigDecimal dayRate = settings.current().dayRate().amount();
        List<EscalatedRequest> escalated = new ArrayList<>();
        for (Map.Entry<RequestId, List<Approval>> entry : byRequest.entrySet()) {
            RequestRow request = requests.findById(entry.getKey().value()).orElseThrow();
            List<EscalatedRequest.EscalatedApproval> approvals = entry.getValue().stream().map(approval -> {
                RequestLineRow line = lines.findById(approval.lineId().value()).orElseThrow();
                MemberSummary candidate = members.summary(approval.candidate());
                DateRange days = views.days(line);
                return new EscalatedRequest.EscalatedApproval(approval.id(), approval.lineId(), line.required(),
                        approval.candidate(), candidate.name(), candidate.team(), approval.approver(),
                        members.summary(approval.approver()).name(), days,
                        new Credits(dayRate.multiply(BigDecimal.valueOf(days.weekdays()))));
            }).toList();
            escalated.add(new EscalatedRequest(entry.getKey(), members.team(new TeamId(request.teamId())),
                    request.state(), request.windowEndsAt(), approvals));
        }
        escalated.sort(Comparator.comparing(EscalatedRequest::lapsedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(each -> each.id().value()));
        return escalated;
    }

    /**
     * POST /api/approvals/{id}/decision (Matched.Approve.Route): the lending Manager approves or
     * refuses with a reason; the decision is recorded with its actor and time. When the line has its
     * quantity approved it is Approved. A refusal leaves the line awaiting a replacement Candidate,
     * and the requesting Manager is told. Returns the approval as decided.
     *
     * @throws NotFoundException for an unknown approval
     * @throws edu.cwru.openbench.common.ForbiddenException unless the caller is the approver
     * @throws RuleViolation {@code ALREADY_DECIDED}, {@code WINDOW_LAPSED}, {@code NOT_A_CANDIDATE}
     */
    @PreAuthorize("hasAnyAuthority('MANAGER', 'PLANNER')")
    @Transactional
    public ApprovalView decideApproval(Actor actor, ApprovalId approvalId, Decision decision, String reason) {
        Approval approval = allocation.approval(approvalId)
                .orElseThrow(() -> new NotFoundException("Approval " + approvalId.value() + " does not exist."));
        RequestRow request = access.lockForSystem(approval.requestId());
        List<RequestLineRow> rows = lines.findByRequestIdOrderById(request.id());
        RequestLineRow line = rows.stream().filter(row -> row.id().equals(approval.lineId().value())).findFirst()
                .orElseThrow();
        typeLock.lockTypes(new TreeSet<>(rows.stream().map(row -> new ResourceTypeId(row.typeId())).toList()));
        requireOpen(request, approval, actor);
        Instant now = clock.instant();
        boolean lapsed = request.windowEndsAt() != null && !now.isBefore(request.windowEndsAt());
        Approval decided = approvalDriven().decide(snapshot(request, line), approvalId, decision, reason, actor, lapsed);

        String candidate = members.summary(decided.candidate()).name();
        boolean onBehalf = !decided.approver().equals(actor.memberId());
        String by = members.summary(actor.memberId()).name() + (onBehalf ? " (Capacity Planner, for "
                + members.summary(decided.approver()).name() + ")" : "");
        String because = reason == null || reason.isBlank() ? "" : ": " + reason;
        if (decision == Decision.APPROVE) {
            long approved = allocation.approvalsOf(approval.lineId()).stream()
                    .filter(each -> each.state() == ApprovalState.APPROVED).count();
            changeLine(request, line, approved >= line.amount() ? RequestLineState.APPROVED : line.state(), actor, now,
                    candidate + " approved by " + by + because);
            if (request.state() == RequestState.ALLOCATED) {
                if (line.state() == RequestLineState.APPROVED) {
                    allocateOpenLine(request, rows, line, actor, now);
                }
            } else if (EnumSet.of(RequestState.PENDING, RequestState.WAITING).contains(request.state())
                    && requiredPersonLinesApproved(rows)) {
                log.info("event=request_approved request={} next=allocate", request.id());
                allocateApproved(request, rows, actor, now);
            }
        } else {
            afterRefusal(request, rows, line, candidate + " refused by " + by + because + ".",
                    by + " refused " + candidate + " for Request " + request.id() + because, actor, now);
        }
        if (onBehalf) {
            notifier.notify(decided.approver(), NotificationKind.ESCALATED, members.summary(actor.memberId()).name()
                    + ", the Capacity Planner, " + (decision == Decision.APPROVE ? "approved" : "refused") + " lending "
                    + candidate + " for Request " + request.id() + " on your behalf" + because + ". Request "
                    + request.id() + " is " + request.state().name().toLowerCase() + ".", "/approvals");
        }
        log.info("event=approval_decided request={} line={} approval={} decision={} actor={}", request.id(), line.id(),
                approvalId.value(), decision, actor.memberId().value());
        return view(decided);
    }

    private ApprovalView view(Approval approval) {
        RequestRow request = requests.findById(approval.requestId().value()).orElseThrow();
        RequestLineRow line = lines.findById(approval.lineId().value()).orElseThrow();
        DateRange days = views.days(line);
        Credits earning = new Credits(settings.current().dayRate().amount().multiply(BigDecimal.valueOf(days.weekdays())));
        return new ApprovalView(approval.id(), approval.requestId(), approval.lineId(), approval.candidate(),
                members.summary(approval.candidate()).name(), members.team(approval.requestingTeam()), days, earning,
                request.windowEndsAt(), approval.state(), approval.escalated(),
                approval.decidedBy() == null ? null : members.summary(approval.decidedBy()).name(),
                approval.decidedAt(), approval.reason());
    }

    /**
     * A decision on a Refused or Withdrawn Request is refused with {@code WRONG_STATE}, for those who
     * may decide its approval (the approver or a Capacity Planner); anyone else is FORBIDDEN.
     */
    private static void requireOpen(RequestRow request, Approval approval, Actor actor) {
        if (request.state() != RequestState.REFUSED && request.state() != RequestState.WITHDRAWN) {
            return;
        }
        if (!approval.approver().equals(actor.memberId()) && !actor.has(Role.PLANNER)) {
            throw new ForbiddenException("Only the Manager of the Candidate's Team decides this approval.");
        }
        throw new RuleViolation("WRONG_STATE", "Request " + request.id() + " is "
                + request.state().name().toLowerCase() + "; its approvals take no decision.");
    }

    /**
     * What a refusal does to its line and Request (SRS Matched.Refuse.Replace; design Scenario S3).
     * If a replacement can still satisfy the line, the line is Refused, awaiting a replacement, and
     * the requesting Manager is asked for one; a Required line of a Pending Request then sends it to
     * Waiting, its Holds and held credits released and the freed capacity offered to the waitlist,
     * while an Optional line leaves the Request as it is. If the line named a Person, or no
     * Candidate is left, a Required line refuses the Request and an Optional one is Dropped.
     */
    private void afterRefusal(RequestRow request, List<RequestLineRow> rows, RequestLineRow line, String refused,
            String notice, Actor actor, Instant now) {
        boolean replaceable = approvalDriven().candidatesLeft(snapshot(request, line));
        String why = refused + (line.namedMemberId() != null ? " The line named that Person, so no replacement is possible."
                : " No other Candidate is left on the Shortlist.");
        if (!replaceable && line.required()) {
            refuseRequest(request, rows, line, why, actor, now);
            return;
        }
        if (!replaceable) {
            drop(request, line, "APPROVAL_REFUSED", why, actor, now);
            return;
        }
        changeLine(request, line, RequestLineState.REFUSED, actor, now, "REPLACEMENT_NEEDED: " + refused
                + " Select a replacement from the Shortlist.");
        notifyManager(request, notice + ". Select a replacement from the Shortlist.");
        if (line.required() && request.state() == RequestState.PENDING) {
            List<RequestLineRow> freed = releaseHolds(request, rows, actor, now,
                    "Hold released: a Required Person line needs a replacement.");
            request.moveTo(RequestState.WAITING);
            record(request, null, RequestState.PENDING.name(), RequestState.WAITING.name(), actor, now,
                    "A Required Person line needs a replacement; every Hold was released. The Objection Window still"
                            + " ends at " + refunds.describe(request.windowEndsAt()) + ".");
            notifyManager(request, "Request " + request.id() + " is Waiting until a replacement is selected; its Holds"
                    + " were released.");
            for (RequestLineRow row : freed) {
                onCapacityFreed(row.allocationClass(), new ResourceTypeId(row.typeId()), RequestViews.window(row), now);
            }
        }
    }

    /**
     * A Required line was refused with no replacement possible: the Request is Refused, a final state
     * (design Table "Request transitions"). Every line is canceled ({@link Allocator#cancel}), which
     * expires its Holds, takes it off its waitlist, and cancels its open approvals; held credits are
     * released and nothing is charged; the freed capacity is offered to the waitlist.
     */
    private void refuseRequest(RequestRow request, List<RequestLineRow> rows, RequestLineRow refusedLine, String why,
            Actor actor, Instant now) {
        TeamId team = new TeamId(request.teamId());
        String from = request.state().name();
        List<RequestLineRow> held = rows.stream().filter(row -> row.state() == RequestLineState.HELD).toList();
        for (RequestLineRow row : rows) {
            allocatorOf(row).cancel(snapshot(request, row));
            ledger.releaseCredits(team, new RequestLineId(row.id()));
        }
        for (RequestLineRow row : rows) {
            if (row.state() != RequestLineState.DROPPED) {
                changeLine(request, row, RequestLineState.CANCELED, actor, now,
                        row == refusedLine ? "APPROVAL_REFUSED: " + why : "Canceled: the Request was Refused.");
            }
        }
        request.moveTo(RequestState.REFUSED);
        record(request, null, from, RequestState.REFUSED.name(), actor, now, why);
        notifyManager(request, "Request " + request.id() + " is Refused: " + why + " Nothing was charged.");
        log.info("event=request_refused request={} team={} from={} actor={}", request.id(), request.teamId(), from,
                actor.memberId().value());
        for (RequestLineRow row : held) {
            onCapacityFreed(row.allocationClass(), new ResourceTypeId(row.typeId()), RequestViews.window(row), now);
        }
    }

    /** The Candidates of a Person line with their approvals, for the Request detail. */
    private List<LineDetail.CandidateApproval> candidatesOf(RequestLineId line) {
        return allocation.approvalsOf(line).stream().map(approval -> {
            MemberSummary candidate = members.summary(approval.candidate());
            return new LineDetail.CandidateApproval(approval.id(), approval.candidate(), candidate.name(),
                    candidate.team(), approval.state(), approval.escalated(),
                    approval.decidedBy() == null ? null : members.summary(approval.decidedBy()).name(),
                    approval.decidedAt(), approval.reason());
        }).toList();
    }

    private ApprovalDriven approvalDriven() {
        return allocators.capability(AllocationClass.MATCHED, ApprovalDriven.class)
                .orElseThrow(() -> new IllegalStateException("No allocator decides Matched approvals."));
    }

    // ---------------------------------------------------------------- jobs: the Objection Window's lapse

    /**
     * (Read-only, for {@code DueWorkJob}) The Pending, Waiting, or Allocated Requests whose Objection
     * Window ended at or before {@code now} with an approval still Outstanding and not yet escalated,
     * by id.
     */
    public List<RequestId> lapsedWindows(Instant now) {
        Set<RequestId> unescalated = allocation.requestsWithUnescalatedOutstanding();
        if (unescalated.isEmpty()) {
            return List.of();
        }
        return requests.findIdsWithWindowEndedBy(now,
                        List.of(RequestState.PENDING, RequestState.WAITING, RequestState.ALLOCATED)).stream()
                .map(RequestId::new)
                .filter(unescalated::contains)
                .toList();
    }

    /**
     * (Unscoped, for {@code DueWorkJob}; Lifecycle.Window.Start) The Objection Window lapsed: a
     * Pending Request goes to Waiting, releasing every Hold and its credits and offering the freed
     * capacity to the waitlist; then every Outstanding approval is escalated. A Waiting or Allocated
     * Request is escalated only. Idempotent: a Request whose window runs, or with no unescalated
     * Outstanding approval, is skipped. One transaction; the system is the actor. Every Capacity
     * Planner and the requesting Manager are told ({@code ESCALATED}), once per lapse.
     */
    @Transactional
    public void onWindowLapse(RequestId id) {
        RequestRow request = access.lockForSystem(id);
        Instant now = clock.instant();
        if (request.windowEndsAt() == null || request.windowRunsAt(now)) {
            return;
        }
        if (approvalDriven().outstanding(id).stream().allMatch(Approval::escalated)) {
            return;
        }
        List<RequestLineRow> rows = lines.findByRequestIdOrderById(request.id());
        typeLock.lockTypes(new TreeSet<>(rows.stream().map(row -> new ResourceTypeId(row.typeId())).toList()));
        List<RequestLineRow> freed = List.of();
        if (request.state() == RequestState.PENDING) {
            freed = releaseHolds(request, rows, null, now, "Hold released: the Objection Window ended.");
            request.moveTo(RequestState.WAITING);
            record(request, null, RequestState.PENDING.name(), RequestState.WAITING.name(), null, now,
                    "The Objection Window ended with approvals outstanding; every Hold was released.");
            notifyManager(request, "Request " + request.id() + " is Waiting: its Objection Window ended with approvals"
                    + " outstanding, so its Holds were released.");
        }
        List<Approval> escalated = approvalDriven().escalate(id);
        String outstanding = escalated.size() == 1 ? "1 approval is" : escalated.size() + " approvals are";
        record(request, null, request.state().name(), request.state().name(), null, now, "ESCALATED: "
                + outstanding + " outstanding past the Objection Window; the Capacity Planner decides.");
        String text = "Request " + request.id() + " is escalated: " + outstanding
                + " outstanding past the Objection Window.";
        for (MemberId planner : members.withRole(Role.PLANNER)) {
            notifier.notify(planner, NotificationKind.ESCALATED, text, "/escalations");
        }
        members.findManagerOf(new TeamId(request.teamId())).ifPresent(manager ->
                notifier.notify(manager, NotificationKind.ESCALATED, text, "/requests/" + request.id()));
        log.info("event=window_lapsed request={} team={} state={} escalated={} actor=system", request.id(),
                request.teamId(), request.state(), escalated.size());
        for (RequestLineRow row : freed) {
            onCapacityFreed(row.allocationClass(), new ResourceTypeId(row.typeId()), RequestViews.window(row), now);
        }
    }

    /**
     * Cancels the Holds of the Request's Held lines and releases their credits; each line fits and
     * waits for its Request again. Returns the lines whose capacity was freed.
     */
    private List<RequestLineRow> releaseHolds(RequestRow request, List<RequestLineRow> rows, Actor actor, Instant now,
            String note) {
        TeamId team = new TeamId(request.teamId());
        List<RequestLineRow> held = rows.stream().filter(row -> row.state() == RequestLineState.HELD).toList();
        for (RequestLineRow row : held) {
            allocatorOf(row).cancel(snapshot(request, row));
            ledger.releaseCredits(team, new RequestLineId(row.id()));
            changeLine(request, row, RequestLineState.EVALUATED, actor, now, note);
        }
        return held;
    }

    // ---------------------------------------------------------------- allocation with Person lines

    /** The states of an Exclusive or Metered line that allocation may still commit. */
    private static final Set<RequestLineState> OPEN_CAPACITY = EnumSet.of(RequestLineState.HELD,
            RequestLineState.EVALUATED, RequestLineState.WAITING);

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM uuuu", Locale.US);

    /**
     * Allocates a Pending or Waiting Request whose Required Person lines are all Approved (design
     * {@code allocate}, Scenario S2), in the caller's transaction, which has locked the Request and its
     * lines' types; the system is the actor when {@code actor} is null (a waitlist fill). Always in
     * this order:
     * <ol>
     * <li>(a) Each Approved Person line, Required first, is evaluated again: a Candidate no longer
     *     eligible is refused by the system; a Required line then waits for a replacement and the
     *     Request goes to Waiting, its Holds released, before anything commits; an Optional one is
     *     Dropped. A Required Exclusive or Metered line without a Hold that does not fit now leaves
     *     the Request as it is (Pending until the line is filled, S6). The accounts are locked,
     *     ascending; if the Available Balance, with the Request's own held credits, no longer covers
     *     the Required Charges, the Request goes to Waiting with {@code INSUFFICIENT_BALANCE} and its
     *     approvals are kept.
     * <li>(b) Optional Exclusive and Metered lines that no longer fit or are unaffordable are Dropped;
     *     an Optional Person line awaiting selection or approval stays open.
     * <li>(c) The Exclusive and Metered lines commit, a line without a Hold held first so that the
     *     Request's own lines see each other; (d) their Charges post at the locked Quotes.
     * <li>(e) Each Approved Person line forms its Loans; (f) each Loan posts its Earning.
     * <li>(g) The Request is Allocated, and the Manager and each Person are told.
     * </ol>
     * Returns whether the Request is Allocated.
     */
    private boolean allocateApproved(RequestRow request, List<RequestLineRow> rows, Actor actor, Instant now) {
        TeamId team = new TeamId(request.teamId());
        RequestState from = request.state();

        // (a) The Person lines.
        List<RequestLineRow> approvedPersonLines = new ArrayList<>();
        for (RequestLineRow row : requiredRowsFirst(rows)) {
            if (row.allocationClass() != AllocationClass.MATCHED || row.state() != RequestLineState.APPROVED) {
                continue;
            }
            LineSnapshot snapshot = snapshot(request, row);
            Evaluation fit = allocatorOf(row).evaluate(snapshot);
            if (fit.fits()) {
                approvedPersonLines.add(row);
                continue;
            }
            approvalDriven().refuseIneligible(snapshot, fit.message());
            if (row.required()) {
                String why = fit.reason() + ": " + fit.message() + " Select a replacement.";
                changeLine(request, row, RequestLineState.WAITING, actor, now, why);
                toWaitingAtAllocation(request, rows, actor, now, why);
                return false;
            }
            drop(request, row, fit.reason(), fit.message(), actor, now);
        }

        // (a) The Exclusive and Metered lines, and the Balance.
        List<RequestLineRow> capacity = rows.stream()
                .filter(row -> row.allocationClass() != AllocationClass.MATCHED && OPEN_CAPACITY.contains(row.state()))
                .toList();
        for (RequestLineRow row : capacity) {
            if (!row.required() || row.state() == RequestLineState.HELD) {
                continue;
            }
            LineSnapshot snapshot = snapshot(request, row);
            Evaluation fit = allocatorOf(row).evaluate(snapshot);
            if (!fit.fits()) {
                if (row.state() == RequestLineState.EVALUATED) {
                    // Released at a lapse or refusal, and taken meanwhile: it waits for capacity now.
                    waitlistOf(row).join(snapshot);
                    changeLine(request, row, RequestLineState.WAITING, actor, now, fit.reason() + ": " + fit.message());
                }
                log.info("event=allocation_waits_for_capacity request={} line={}", request.id(), row.id());
                return false;
            }
        }
        BigDecimal available = lockAccounts(team, lendingTeams(approvedPersonLines));
        BigDecimal held = sumOfQuotes(capacity.stream().filter(row -> row.state() == RequestLineState.HELD));
        BigDecimal required = sumOfQuotes(capacity.stream().filter(RequestLineRow::required));
        BigDecimal budget = available.add(held).subtract(required);
        // No Required Charge (Person lines only) is never short, even with the Balance below zero.
        if (required.signum() > 0 && budget.signum() < 0) {
            toWaitingAtAllocation(request, rows, actor, now, "INSUFFICIENT_BALANCE: The Required Charges of "
                    + new Credits(required) + " credits no longer fit the Available Balance; the approvals are kept.");
            return false;
        }

        // (b) and (c): hold what has no Hold, Required first, dropping unfit or unaffordable Optional lines.
        List<Evaluated> toCommit = new ArrayList<>();
        List<Evaluated> newlyHeld = new ArrayList<>();
        for (RequestLineRow row : requiredRowsFirst(capacity)) {
            LineSnapshot snapshot = snapshot(request, row);
            boolean heldAlready = row.state() == RequestLineState.HELD;
            if (!heldAlready) {
                Evaluation fit = allocatorOf(row).evaluate(snapshot);
                if (!fit.fits() && row.required()) {
                    // Only this Request's own new Holds can be in the way: undo them, and nothing changes.
                    for (Evaluated hold : newlyHeld) {
                        allocatorOf(hold.row()).cancel(hold.snapshot());
                        if (hold.row().state() == RequestLineState.WAITING) {
                            waitlistOf(hold.row()).join(hold.snapshot());
                        }
                    }
                    return false;
                }
                if (!fit.fits()) {
                    drop(request, row, fit.reason(), fit.message(), actor, now);
                    continue;
                }
            }
            BigDecimal quote = row.lockedQuote() == null ? BigDecimal.ZERO : row.lockedQuote();
            if (!row.required()) {
                if (quote.compareTo(budget) > 0) {
                    if (heldAlready) {
                        allocatorOf(row).cancel(snapshot);
                        ledger.releaseCredits(team, snapshot.lineId());
                    }
                    drop(request, row, "INSUFFICIENT_BALANCE", "The Optional line's Quote of " + new Credits(quote)
                            + " credits no longer fits the Available Balance.", actor, now);
                    continue;
                }
                budget = budget.subtract(quote);
            }
            Evaluated line = new Evaluated(row, snapshot, Evaluation.satisfiable());
            if (!heldAlready) {
                allocatorOf(row).hold(snapshot);
                newlyHeld.add(line);
            }
            toCommit.add(line);
        }

        // (c) and (d): commit and charge.
        List<ChargeSpec> charges = new ArrayList<>();
        for (Evaluated line : toCommit) {
            allocatorOf(line.row()).commit(line.snapshot());
            if (line.row().state() == RequestLineState.WAITING) {
                waitlistOf(line.row()).leave(line.snapshot());
            }
            if (line.row().lockedQuote() != null) {
                charges.add(new ChargeSpec(team, line.snapshot().lineId(), new Credits(line.row().lockedQuote())));
            }
        }
        if (actor == null) {
            ledger.commitChargesBySystem(new RequestId(request.id()), charges);
        } else {
            ledger.commitCharges(new RequestId(request.id()), charges);
        }

        // (e) and (f): the Loans and their Earnings.
        List<String> loans = new ArrayList<>();
        for (RequestLineRow row : approvedPersonLines) {
            loans.addAll(formLoans(request, row, actor, now));
        }

        // (g)
        for (Evaluated line : toCommit) {
            BigDecimal quote = line.row().lockedQuote();
            changeLine(request, line.row(), RequestLineState.ALLOCATED, actor, now,
                    quote == null ? "No Charge: the type has no pricing settings." : "Charged " + new Credits(quote)
                            + " credits.");
        }
        request.moveTo(RequestState.ALLOCATED);
        Credits charged = charges.stream().map(ChargeSpec::amount).reduce(Credits.ZERO, Credits::plus);
        String summary = "its Charges total " + charged + " credits"
                + (loans.isEmpty() ? "." : "; Loans formed: " + String.join("; ", loans) + ".");
        record(request, null, from.name(), RequestState.ALLOCATED.name(), actor, now,
                "Every Required line is approved and fits: " + summary);
        if (actor == null) {
            members.findManagerOf(team).ifPresent(manager -> notifier.notify(manager, NotificationKind.WAITLIST_FILLED,
                    "Request " + request.id() + " is Allocated from the waitlist: " + summary, "/requests/" + request.id()));
        } else {
            notifyManager(request, "Request " + request.id() + " is Allocated: " + summary);
        }
        log.info("event=request_allocated request={} team={} from={} lines={} loans={} actor={}", request.id(),
                team.value(), from, toCommit.size(), loans.size(), actor == null ? "system" : actor.memberId().value());
        return true;
    }

    /**
     * The last approval of an open Optional Person line of an Allocated Request (SRS
     * Matched.Loan.Optional; design {@code allocate}, steps e and f for that line alone): the line is
     * evaluated again, then its Loans form and post their Earnings, in this transaction. A Candidate
     * no longer eligible is refused by the system instead, and the line awaits a replacement.
     */
    private void allocateOpenLine(RequestRow request, List<RequestLineRow> rows, RequestLineRow line, Actor actor,
            Instant now) {
        LineSnapshot snapshot = snapshot(request, line);
        Evaluation fit = allocatorOf(line).evaluate(snapshot);
        if (!fit.fits()) {
            approvalDriven().refuseIneligible(snapshot, fit.message());
            changeLine(request, line, RequestLineState.AWAITING_APPROVAL, actor, now, fit.reason() + ": "
                    + fit.message() + " Select a replacement.");
            notifyManager(request, "Line " + LineNumbers.of(rows, line) + " of Request " + request.id()
                    + " needs a replacement: "
                    + fit.message());
            return;
        }
        lockAccounts(null, lendingTeams(List.of(line)));
        List<String> loans = formLoans(request, line, actor, now);
        notifyManager(request, "Line " + LineNumbers.of(rows, line) + " of Request " + request.id() + " has its Loans: "
                + String.join("; ", loans) + ".");
    }

    /**
     * Steps (e) and (f) for one Approved Person line: {@link Allocator#commit} forms its Loans, each
     * posts its Earning of the Day Rate times its person-days, each Person is told
     * ({@code LOAN_FORMED}), and the line is Loaned. Returns each Loan in words.
     */
    private List<String> formLoans(RequestRow request, RequestLineRow row, Actor actor, Instant now) {
        LineSnapshot snapshot = snapshot(request, row);
        allocatorOf(row).commit(snapshot);
        BigDecimal dayRate = settings.current().dayRate().amount();
        String borrowing = members.team(new TeamId(request.teamId())).name();
        List<String> described = new ArrayList<>();
        for (Loan loan : allocation.loansFor(snapshot.lineId())) {
            Credits earning = new Credits(dayRate.multiply(BigDecimal.valueOf(loan.daysLent())));
            String days = describe(loan.days()) + ", " + loan.daysLent()
                    + (loan.daysLent() == 1 ? " person-day" : " person-days");
            ledger.postEarning(new EarningSpec(loan.lendingTeam().id(), loan.id(), snapshot.lineId(), earning,
                    loan.memberName() + " to " + borrowing + ", " + days), actor);
            notifier.notify(loan.member(), NotificationKind.LOAN_FORMED, "You are lent to " + borrowing + " on "
                    + days + " (Request " + request.id() + ").", "/profile");
            described.add(loan.memberName() + " (" + loan.lendingTeam().name() + ") on " + days + ", earning "
                    + loan.lendingTeam().name() + " " + earning + " credits");
        }
        changeLine(request, row, RequestLineState.LOANED, actor, now, "Loans formed: " + String.join("; ", described)
                + ".");
        return described;
    }

    /**
     * Pending or Waiting to Waiting when allocation finds a Required line unsatisfied or the Balance
     * short (design {@code toWaiting}): every Hold is released with its credits, the approvals stay,
     * the Manager is told why, and the freed capacity is offered to the waitlist.
     */
    private void toWaitingAtAllocation(RequestRow request, List<RequestLineRow> rows, Actor actor, Instant now,
            String why) {
        List<RequestLineRow> freed = releaseHolds(request, rows, actor, now, "Hold released: " + why);
        RequestState from = request.state();
        if (from != RequestState.WAITING) {
            request.moveTo(RequestState.WAITING);
        }
        record(request, null, from.name(), RequestState.WAITING.name(), actor, now, why);
        notifyManager(request, "Request " + request.id() + " is Waiting: " + why);
        log.info("event=allocation_refused request={} team={} from={} why=\"{}\"", request.id(), request.teamId(),
                from, why);
        for (RequestLineRow row : freed) {
            onCapacityFreed(row.allocationClass(), new ResourceTypeId(row.typeId()), RequestViews.window(row), now);
        }
    }

    /** Whether every Required Person line of the Request, Canceled ones aside, is Approved. */
    private static boolean requiredPersonLinesApproved(List<RequestLineRow> rows) {
        return rows.stream()
                .filter(row -> row.required() && row.allocationClass() == AllocationClass.MATCHED)
                .filter(row -> row.state() != RequestLineState.CANCELED)
                .allMatch(row -> row.state() == RequestLineState.APPROVED);
    }

    /** The Teams lending the Approved Candidates of these Person lines. */
    private Set<TeamId> lendingTeams(List<RequestLineRow> personLines) {
        Set<TeamId> teams = new HashSet<>();
        for (RequestLineRow row : personLines) {
            allocation.approvalsOf(new RequestLineId(row.id())).stream()
                    .filter(approval -> approval.state() == ApprovalState.APPROVED)
                    .forEach(approval -> teams.add(members.summary(approval.candidate()).team().id()));
        }
        return teams;
    }

    /**
     * Locks the accounts of the requesting Team (when given) and the lending Teams in ascending Team
     * id, before any Charge or Earning posts, so two allocations never take them in opposite orders.
     * Returns the requesting Team's Available Balance, or zero without one.
     */
    private BigDecimal lockAccounts(TeamId requesting, Set<TeamId> lending) {
        TreeSet<Long> ids = new TreeSet<>();
        lending.forEach(team -> ids.add(team.value()));
        if (requesting != null) {
            ids.add(requesting.value());
        }
        BigDecimal available = BigDecimal.ZERO;
        for (Long id : ids) {
            Credits locked = ledger.lockedAvailable(new TeamId(id));
            if (requesting != null && id.equals(requesting.value())) {
                available = locked.amount();
            }
        }
        return available;
    }

    private static BigDecimal sumOfQuotes(java.util.stream.Stream<RequestLineRow> rows) {
        return rows.map(RequestLineRow::lockedQuote).filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static List<RequestLineRow> requiredRowsFirst(List<RequestLineRow> rows) {
        return rows.stream().sorted(Comparator.comparing(row -> !row.required())).toList();
    }

    /** Days for a message, such as "Wed 25 Nov 2026 to Thu 26 Nov 2026". */
    private static String describe(DateRange days) {
        return DAY.format(days.from()) + (days.from().equals(days.to()) ? "" : " to " + DAY.format(days.to()));
    }

    // ---------------------------------------------------------------- an early Loan end (issue #8)

    /**
     * POST /api/loans/{id}/end (SRS Release.Loan.Prorate; design {@code endLoanEarly}): the borrowing
     * Manager ends a Loan early, so its last day is {@code newEnd} and the Person is free from the day
     * after. In one transaction, in the lock order of every transition: the borrowing Request, then
     * the Person type, then, inside {@link LedgerService#correctEarning}, only the lending Team's
     * account. The Loan is shortened ({@link LoanService#endEarly}); the lending Team gets an Earning
     * correction for the person-days no longer lent at the Loan's own daily rate, its net Earning
     * divided by its person-days before this end (the original Earning's amount divided by its
     * person-days, untouched by a later Day Rate change), so its net Earning is that rate times the
     * days actually lent. The borrowing Team gets no Refund and no Charge, and no Refund Schedule
     * applies. The line's history records the end; the Person and the lending Manager are told
     * ({@code LOAN_ENDED}); the Request stays Allocated, and the freed days are offered as any freed
     * capacity is ({@link #onCapacityFreed}), which for a Person type is nothing: Matched lines never
     * wait on a waitlist. A Loan already ended early can be ended earlier still. Returns the Loan as it
     * is now.
     *
     * @throws NotFoundException for an unknown Loan
     * @throws ForbiddenException unless the caller is the borrowing Team's Manager (the lending
     *     Manager included)
     * @throws RuleViolation {@code LOAN_END_INVALID} unless {@code newEnd} is on or after the Loan's
     *     first day, before its current last day, and not before today; {@code NOT_ALLOCATED} unless
     *     the Loan's Request is Allocated
     */
    @PreAuthorize("hasAuthority('MANAGER')")
    @Transactional
    public Loan endLoanEarly(Actor actor, LoanId loanId, LocalDate newEnd) {
        Loan seen = loans.loan(loanId)
                .orElseThrow(() -> new NotFoundException("Loan " + loanId.value() + " does not exist."));
        if (!actor.has(Role.MANAGER) || !seen.borrowingTeam().id().equals(actor.teamId())) {
            throw new ForbiddenException("Only the Manager of " + seen.borrowingTeam().name()
                    + ", the borrowing Team, may end Loan " + loanId.value() + " early.");
        }
        Long requestId = lines.findRequestIdById(seen.line().value()).orElseThrow();
        // Forget every entity read without a lock: what follows reads them again after the locks.
        entityManager.clear();

        RequestRow request = access.lockForChange(actor, new RequestId(requestId));
        RequestLineRow line = lines.findById(seen.line().value()).orElseThrow();
        typeLock.lockTypes(new TreeSet<>(List.of(new ResourceTypeId(line.typeId()))));
        Loan before = loans.loan(loanId).orElseThrow();
        if (request.state() != RequestState.ALLOCATED) {
            throw new RuleViolation("NOT_ALLOCATED", "Request " + request.id() + " is "
                    + request.state().name().toLowerCase() + "; only a Loan of an Allocated Request can end early.");
        }
        LocalDate today = LocalDate.now(clock);
        if (newEnd.isBefore(before.days().from()) || !newEnd.isBefore(before.days().to()) || newEnd.isBefore(today)) {
            throw new RuleViolation("LOAN_END_INVALID", "Loan " + loanId.value() + " runs from "
                    + DAY.format(before.days().from()) + " to " + DAY.format(before.days().to())
                    + "; its new last day must be on or after its first day, before its last day, and not before today.",
                    Map.of("startsOn", before.days().from().toString(), "endsOn", before.days().to().toString(),
                            "today", today.toString()));
        }

        Instant now = clock.instant();
        Loan after = loans.endEarly(loanId, newEnd);
        int lost = before.daysLent() - after.daysLent();
        Credits correction = lost <= 0 ? Credits.ZERO : new Credits(ledger.netEarning(loanId).amount()
                .divide(BigDecimal.valueOf(before.daysLent()), 10, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(lost)).negate());
        String borrowing = after.borrowingTeam().name();
        String lostDays = lost + (lost == 1 ? " person-day" : " person-days") + " no longer lent";
        if (correction.isNegative()) {
            ledger.correctEarning(after.lendingTeam().id(), loanId, correction, "Correction: " + after.memberName()
                    + " to " + borrowing + " ended early on " + DAY.format(newEnd) + ", " + lostDays);
        }
        Credits net = ledger.netEarning(loanId);
        String outcome = "Loan of " + after.memberName() + " (" + after.lendingTeam().name() + ") ended early: now "
                + describe(after.days()) + ", " + lostDays + "; Earning correction " + correction + " credits, net "
                + net + " credits.";
        record(request, line.id(), line.state().name(), line.state().name(), actor, now, outcome);
        notifier.notify(after.member(), NotificationKind.LOAN_ENDED, "Your Loan to " + borrowing
                + " now ends on " + DAY.format(newEnd) + "; you are free from " + DAY.format(newEnd.plusDays(1))
                + " (Request " + request.id() + ").", "/profile");
        members.findManagerOf(after.lendingTeam().id()).ifPresent(manager -> notifier.notify(manager,
                NotificationKind.LOAN_ENDED, borrowing + " ended the Loan of " + after.memberName() + " early: it now"
                        + " covers " + describe(after.days()) + ". An Earning correction of " + correction
                        + " credits leaves " + after.lendingTeam().name() + " " + net + " credits for it.", "/statement"));
        log.info("event=loan_ended_early loan={} request={} line={} new_end={} days_lent={} correction={} actor={}",
                loanId.value(), request.id(), line.id(), newEnd, after.daysLent(), correction,
                actor.memberId().value());

        onCapacityFreed(line.allocationClass(), new ResourceTypeId(line.typeId()), new TimeWindow(
                newEnd.plusDays(1).atStartOfDay(clock.getZone()).toInstant(),
                before.days().to().plusDays(1).atStartOfDay(clock.getZone()).toInstant()), now);
        return after;
    }

    // ---------------------------------------------------------------- Bumps

    /**
     * The step {@code evaluateAll} of the design for one submitted line: {@link Allocator#evaluate}
     * under the type locks, and for a line that does not fit, {@link Bumpable#planBump} if its class
     * Bumps; a plan counts as a fit (SRS Exclusive.Priority.Bump, Metered.Tier.Bump). Only a Priority
     * line or a tiered Metered line gets a plan. The plan is made again just before it is applied
     * ({@link #planBumpAgain}), so that the Request's own earlier Holds count.
     */
    private Evaluated evaluateOrPlanBump(RequestRow request, RequestLineRow row) {
        LineSnapshot snapshot = snapshot(request, row);
        Evaluation evaluation = allocatorOf(row).evaluate(snapshot);
        if (evaluation.fits()) {
            return new Evaluated(row, snapshot, evaluation);
        }
        Optional<BumpPlan> plan = bumpableOf(row).flatMap(bumpable -> bumpable.planBump(snapshot));
        return plan.isPresent()
                ? new Evaluated(row, snapshot, Evaluation.satisfiable(), plan)
                : new Evaluated(row, snapshot, evaluation);
    }

    /** A fresh plan for a line that had one at submission and does not fit now; empty for any other line. */
    private Optional<BumpPlan> planBumpAgain(Evaluated line) {
        return line.plan().isEmpty() ? Optional.empty()
                : bumpableOf(line.row()).flatMap(bumpable -> bumpable.planBump(line.snapshot()));
    }

    private Optional<Bumpable> bumpableOf(RequestLineRow row) {
        return allocators.capability(row.allocationClass(), Bumpable.class);
    }

    /**
     * Before any account lock: the Requests the submission's Bump plans would Bump, in ascending id,
     * then the accounts of the submitting Team and of the Bumped Teams in ascending Team id, so that
     * a Refund to a Bumped Team never takes its account after the submitting Team's in the opposite
     * order of another transition. A plan made again later may name another Team, a case the one
     * retry covers.
     */
    private void lockForBumps(RequestRow request, List<Evaluated> evaluated) {
        List<BumpPlan.BumpedLine> bumped = evaluated.stream()
                .flatMap(line -> line.plan().stream())
                .flatMap(plan -> plan.bumped().stream())
                .toList();
        if (bumped.isEmpty()) {
            return;
        }
        new TreeSet<>(bumped.stream().map(line -> line.request().value()).toList())
                .forEach(id -> access.lockForSystem(new RequestId(id)));
        lockAccounts(new TeamId(request.teamId()),
                bumped.stream().map(BumpPlan.BumpedLine::team).collect(Collectors.toSet()));
    }

    /** What a Bump did: the note for the Priority line's history, and the lines whose Holds a Bumped Pending Request released. */
    private record BumpOutcome(String note, List<RequestLineRow> freed) {}

    /**
     * Applies a Bump plan for a Priority line of this Request (design scenario S5): the Bumped rows
     * become BUMPED and the Priority line's rows are written as HELD ({@link Bumpable#applyBump}),
     * then each Bumped line is settled ({@link #settleBumpedLine}). The caller then holds the
     * Priority line's credits, and commits it if the Request allocates.
     */
    private BumpOutcome bump(RequestRow request, RequestLineRow priorityLine, BumpPlan plan, Actor actor, Instant now) {
        // Each Bumped line's number in its own Request, from that Request's lines, read once per Request.
        Map<Long, List<RequestLineRow>> requestLines = new HashMap<>();
        Map<Long, Integer> numbers = new HashMap<>();
        Map<Long, String> described = new HashMap<>();
        Map<Long, Credits> fullRefunds = new HashMap<>();
        for (BumpPlan.BumpedLine bumped : plan.bumped()) {
            List<RequestLineRow> siblings = requestLines.computeIfAbsent(bumped.request().value(),
                    lines::findByRequestIdOrderById);
            RequestLineRow row = siblings.stream().filter(each -> each.id().equals(bumped.line().value()))
                    .findFirst().orElseThrow();
            numbers.put(row.id(), LineNumbers.of(siblings, row));
            described.put(row.id(), describeBumped(row, numbers.get(row.id())));
            if (!bumped.held()) {
                fullRefunds.put(row.id(), fullRefund(row));
            }
        }
        String kind = bumperKind(priorityLine);
        String by = Character.toUpperCase(kind.charAt(0)) + kind.substring(1) + " " + numberOf(priorityLine)
                + " of Request " + request.id();
        bumpableOf(priorityLine).orElseThrow().applyBump(plan);
        List<RequestLineRow> freed = new ArrayList<>();
        List<String> named = new ArrayList<>();
        for (BumpPlan.BumpedLine bumped : plan.bumped()) {
            int number = numbers.get(bumped.line().value());
            freed.addAll(settleBumpedLine(request, priorityLine, by, bumped, number,
                    described.get(bumped.line().value()), fullRefunds.get(bumped.line().value()), actor, now));
            named.add("line " + number + " of Request " + bumped.request().value());
        }
        return new BumpOutcome(" Bumped " + String.join(", ", named) + ".", freed);
    }

    /**
     * One Bumped line (SRS Exclusive.Bump.Effect; design Table "Request transitions"), in the
     * submitting transaction: its Request is locked; an Allocated line gets a full Refund of its
     * Charge, with no Refund Schedule, and a Held one its held credits back. The line is Bumped; a
     * Required line then waits at the head of its waitlist and its Request is Waiting (an Allocated
     * Request's other lines stay allocated; a Pending Request's other Holds are released), while an
     * Optional line is Dropped and its Request keeps its state. The line's history names the Priority
     * line ({@code by}, such as "Priority line 2 of Request 3"), and its Manager is told why
     * ({@code BUMPED}). Every text names the Bumped line by its {@code number} in its Request. Returns
     * the lines whose Holds were released.
     */
    private List<RequestLineRow> settleBumpedLine(RequestRow priorityRequest, RequestLineRow priorityLine, String by,
            BumpPlan.BumpedLine bumped, int number, String described, Credits fullRefund, Actor actor, Instant now) {
        RequestRow request = access.lockForSystem(bumped.request());
        RequestLineRow row = lines.findById(bumped.line().value()).orElseThrow();
        String settled;
        if (bumped.held()) {
            ledger.releaseCredits(bumped.team(), bumped.line());
            settled = row.lockedQuote() == null ? "nothing was held"
                    : "its " + new Credits(row.lockedQuote()) + " held credits were released";
        } else {
            ledger.refund(bumped.team(), bumped.line(), fullRefund);
            settled = "full Refund of " + fullRefund + " credits";
        }
        String kind = bumperKind(priorityLine);
        changeLine(request, row, RequestLineState.BUMPED, actor, now, "Bumped by " + by + "; " + settled + ".");

        List<RequestLineRow> freed = List.of();
        String outcome;
        if (row.required()) {
            row.markBumped();
            waitlistOf(row).join(snapshot(request, row));
            int position = allocation.waitlistPosition(bumped.line()).orElseThrow();
            outcome = "position " + position + " on the waitlist";
            changeLine(request, row, RequestLineState.WAITING, actor, now, "BUMPED: Bumped by a " + kind + " (" + by
                    + "); " + outcome + ".");
            RequestState from = request.state();
            if (from == RequestState.PENDING) {
                freed = releaseHolds(request, lines.findByRequestIdOrderById(request.id()), actor, now,
                        "Hold released: line " + number + " was Bumped by a " + kind + ".");
            }
            if (from == RequestState.PENDING || from == RequestState.ALLOCATED) {
                request.moveTo(RequestState.WAITING);
                record(request, null, from.name(), RequestState.WAITING.name(), actor, now, "Line " + number
                        + " was Bumped by a " + kind + " and waits at the head of its waitlist; "
                        + (from == RequestState.PENDING ? "every other Hold was released."
                                : "the other lines stay allocated."));
            }
        } else {
            outcome = "it was Optional, so it was Dropped";
            changeLine(request, row, RequestLineState.DROPPED, actor, now, "BUMPED: Bumped by a " + kind + " (" + by
                    + "); an Optional line does not wait, so it was Dropped.");
        }
        members.findManagerOf(new TeamId(request.teamId())).ifPresent(manager -> notifier.notify(manager,
                NotificationKind.BUMPED, described + " of Request " + request.id() + " was Bumped by a " + kind + ". "
                        + Character.toUpperCase(settled.charAt(0)) + settled.substring(1) + "; " + outcome + ".",
                "/requests/" + request.id()));
        log.info("event=line_bumped request={} line={} team={} by_request={} by_line={} held={} refund={}",
                request.id(), row.id(), request.teamId(), priorityRequest.id(), priorityLine.id(), bumped.held(),
                fullRefund);
        return freed;
    }

    /** What Bumps: "Priority line" for an Exclusive line, "higher-tier line" for a tiered Metered one. */
    private static String bumperKind(RequestLineRow line) {
        return line.priority() ? "Priority line" : "higher-tier line";
    }

    /**
     * The full Refund of a Bumped Allocated line: its Charge, the locked Quote; for a partly Released
     * line, the share of the locked Quote attributable to what is still allocated.
     */
    private Credits fullRefund(RequestLineRow row) {
        if (row.lockedQuote() == null) {
            return Credits.ZERO;
        }
        if (row.state() != RequestLineState.PARTLY_RELEASED) {
            return new Credits(row.lockedQuote());
        }
        return refunds.shareOf(row, allocation.allocatedParts(new RequestLineId(row.id())));
    }

    /**
     * A Bumped line for its Manager, by its number in its Request, such as "Line 1 (Room B, Wed 25
     * Nov 2026, 10:00 to 12:00)".
     */
    private String describeBumped(RequestLineRow row, int number) {
        String resources = allocation.resourcesOf(new RequestLineId(row.id())).stream()
                .map(resource -> inventory.resource(resource).name())
                .collect(Collectors.joining(", "));
        String weekly = row.recurrence() == null ? "" : ", weekly, " + row.recurrence().occurrences() + " occurrences";
        return "Line " + number + " (" + (resources.isEmpty() ? "" : resources + ", ")
                + refunds.describe(RequestViews.window(row)) + weekly + ")";
    }

    /** Offers the capacity of these lines' released Holds to their waitlists, after the transition's own writes. */
    private void offerFreedCapacity(List<RequestLineRow> freed, Instant now) {
        for (RequestLineRow row : freed) {
            onCapacityFreed(row.allocationClass(), new ResourceTypeId(row.typeId()), RequestViews.window(row), now);
        }
    }

    /**
     * Returns a Waiting Request to Draft (Draft.Create), abandoning its waitlist place and open
     * approvals. The original Objection Window survives, so resubmission cannot extend it.
     * Charged allocations must be released first; cancel has no settlement rule for them.
     */
    @PreAuthorize("hasAuthority('MANAGER')")
    @Transactional
    public Request reopenForEdit(Actor actor, RequestId id) {
        RequestRow request = access.lockForOwnTeamChange(actor, id);
        if (request.state() != RequestState.WAITING) {
            throw new RuleViolation("WRONG_STATE", "Only a Waiting Request can be reopened for editing.");
        }
        List<RequestLineRow> rows = lines.findByRequestIdOrderById(request.id());
        typeLock.lockTypes(new TreeSet<>(rows.stream().map(row -> new ResourceTypeId(row.typeId())).toList()));
        if (rows.stream().anyMatch(row -> row.state() == RequestLineState.ALLOCATED
                || row.state() == RequestLineState.PARTLY_RELEASED || row.state() == RequestLineState.LOANED)) {
            throw new RuleViolation("WRONG_STATE", "Release its allocated lines first");
        }
        Instant now = clock.instant();
        TeamId team = new TeamId(request.teamId());
        List<RequestLineRow> freed = rows.stream().filter(row -> row.state() == RequestLineState.HELD).toList();
        for (RequestLineRow row : rows) {
            allocatorOf(row).cancel(snapshot(request, row));
            ledger.releaseCredits(team, new RequestLineId(row.id()));
            row.unlockQuote();
            changeLine(request, row, RequestLineState.DRAFT, actor, now, "Reopened for editing; Quote unlocked.");
        }
        request.reopen();
        record(request, null, RequestState.WAITING.name(), RequestState.DRAFT.name(), actor, now,
                "Reopened for editing; waitlist places and open approvals canceled, Quotes unlocked.");
        notifyManager(request, "Request " + request.id() + " was reopened for editing and is Draft again.");
        offerFreedCapacity(freed, now);
        return views.session().request(request);
    }
}
