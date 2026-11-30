// The JSON the REST API sends and receives (design Section 7, "Representation").
// Hand-written; add the types of a new API group under its own heading below.

// ---------------------------------------------------------------- Shared values

/** Ids are JSON numbers. */
export type Id = number;

/** Credits are JSON numbers with two decimals, computed by the server. Never price in the client. */
export type Credits = number;

/** An ISO-8601 date-time with an offset, such as "2026-10-27T14:00:00-04:00". */
export type Instant = string;

/** An ISO-8601 date, such as "2026-10-27". */
export type LocalDate = string;

/** A half-open time window: `end` is excluded. */
export interface TimeWindow {
  start: Instant;
  end: Instant;
}

/** An inclusive range of days. */
export interface DayRange {
  from: LocalDate;
  to: LocalDate;
}

/** One page of a paged list (query parameters `page`, from 0, and `size`). */
export interface Page<T> {
  content: T[];
  page: number;
  size: number;
  totalElements: number;
}

/**
 * An RFC 9457 problem detail, the body of every error response (`application/problem+json`).
 * `detail` is one sentence to show the user as is; `code` is stable and safe to branch on.
 */
export interface Problem {
  type: string;
  title: string;
  status: number;
  detail: string;
  instance: string;
  code: string;
  /** Per-field messages, on 400 only. Read them through `ApiError.errors`. */
  errors?: unknown;
  /** Other properties of a particular refusal, such as `earliestHour`. */
  [property: string]: unknown;
}

// ---------------------------------------------------------------- Session and Members

/** Every signed-in Member holds MEMBER; the other roles add to it. */
export type Role = 'MEMBER' | 'MANAGER' | 'RESOURCE_OWNER' | 'PLANNER' | 'ADMIN';

export interface TeamRef {
  id: Id;
  name: string;
}

/** GET /api/me: the signed-in Member. */
export interface Me {
  id: Id;
  name: string;
  username: string;
  team: TeamRef;
  roles: Role[];
}

// ---------------------------------------------------------------- Inventory

/** The policy a Resource Type declares, deciding how Request Lines for it are allocated. */
export type AllocationClass = 'MATCHED' | 'EXCLUSIVE' | 'METERED';

/** What values an attribute takes; a LIST attribute takes one of its `allowedValues`. */
export type AttributeKind = 'TEXT' | 'NUMBER' | 'DATE' | 'LIST';

/** An attribute of a Resource Type. `allowedValues` is set for LIST and null for every other kind. */
export interface Attribute {
  id: Id;
  name: string;
  kind: AttributeKind;
  allowedValues: string[] | null;
}

/** GET /api/inventory/types and /types/{id}. `poolCapacity` is set for Metered types only. */
export interface ResourceType {
  id: Id;
  name: string;
  allocationClass: AllocationClass;
  attributes: Attribute[];
  retired: boolean;
  poolCapacity: number | null;
}

/**
 * The body of POST /api/inventory/types and PUT /types/{id}: the whole definition. An attribute
 * without `id` is new; an existing attribute left out is removed.
 */
export interface ResourceTypeDefinition {
  name: string;
  allocationClass: AllocationClass;
  attributes: (Omit<Attribute, 'id'> & { id?: Id })[];
}

/** GET /api/inventory/resources (paged) and /resources/{id}. `attributes` maps names to values. */
export interface Resource {
  id: Id;
  typeId: Id;
  typeName: string;
  name: string;
  ownerId: Id;
  ownerName: string;
  units: number;
  attributes: Record<string, string>;
  retired: boolean;
}

/** The body of POST /api/inventory/resources. `units` is required for a Metered type only. */
export interface NewResource {
  typeId: Id;
  name: string;
  units?: number;
  attributes: Record<string, string>;
}

/** The body of PUT /api/inventory/resources/{id}: an attribute left out or blank loses its value. */
export interface ResourceEdit {
  name: string;
  attributes: Record<string, string>;
  ownerId?: Id;
}

// ---------------------------------------------------------------- Settings and Ledger

/** GET /api/settings/periods: a Period, inclusive at both ends; `previous` is the one before it. */
export interface Period {
  id: Id;
  startsOn: LocalDate;
  endsOn: LocalDate;
  previous: Id | null;
}

/** GET /api/ledger/account: a Team's Account. Balance is granted plus earned; available subtracts held. */
export interface Account {
  team: Id;
  granted: Credits;
  earned: Credits;
  held: Credits;
  balance: Credits;
  available: Credits;
}

export type TransactionKind = 'GRANT' | 'CHARGE' | 'EARNING' | 'REFUND';

/** One Transaction on a Statement. A null `actor` is the system; `line` and `reason` may be null. */
export interface LedgerTransaction {
  id: Id;
  kind: TransactionKind;
  amount: Credits;
  grantedPart: Credits;
  earnedPart: Credits;
  postedAt: Instant;
  line: Id | null;
  actor: Id | null;
  actorName: string | null;
  reason: string | null;
}

/** Granted and earned credits at an edge of a Period. */
export interface CreditFigures {
  granted: Credits;
  earned: Credits;
}

/** GET /api/ledger/statements/{teamId}/{periodId}: a Team's Statement for a Period. */
export interface Statement {
  team: TeamRef;
  period: Period;
  opening: CreditFigures;
  totals: {
    grants: Credits;
    charges: Credits;
    earnings: Credits;
    refunds: Credits;
    /** Granted credits that expired when the Period closed; zero while it is open. */
    expired: Credits;
  };
  closing: CreditFigures;
  /** The Account as it stands now, whatever the Period. */
  account: Account;
  transactions: LedgerTransaction[];
}

// ---------------------------------------------------------------- Requests

export type RequestState = 'DRAFT' | 'SUBMITTED' | 'PENDING' | 'WAITING' | 'ALLOCATED' | 'WITHDRAWN' | 'REFUSED';

export type RequestLineState =
  | 'DRAFT'
  | 'EVALUATED'
  | 'HELD'
  | 'ALLOCATED'
  | 'WAITING'
  | 'RELEASED'
  | 'PARTLY_RELEASED'
  | 'BUMPED'
  | 'AWAITING_APPROVAL'
  | 'APPROVED'
  | 'LOANED'
  | 'REFUSED'
  | 'DROPPED'
  | 'CANCELED';

/** POST /api/requests, and the `request` of a Draft view: a Request without its lines. */
export interface RequestRecord {
  id: Id;
  team: TeamRef;
  state: RequestState;
  createdAt: Instant;
  submittedAt: Instant | null;
}

/**
 * A Request Line. `quantity` counts instances of an Exclusive type and units of a Metered type.
 * `quote` is null when the type has no prices; a Draft's Quotes are current, a submitted line's locked.
 */
export interface RequestLine {
  id: Id;
  requestId: Id;
  typeId: Id;
  typeName: string;
  allocationClass: AllocationClass;
  quantity: number;
  window: TimeWindow;
  namedResource: Id | null;
  namedResourceName: string | null;
  required: boolean;
  state: RequestLineState;
  quote: Credits | null;
  /** Null unless an Exclusive line recurs weekly; `window` is then the first occurrence and the Quote covers all. */
  recurrence: WeeklyRecurrence | null;
  /** The Priority mark, offered on Exclusive lines only; the Quote then carries the priority premium. */
  priority: boolean;
}

/** The body of POST /api/requests/{id}/lines. `namedResourceId` is for an Exclusive line only. */
export interface NewLine {
  typeId: Id;
  quantity: number;
  start: Instant;
  end: Instant;
  namedResourceId?: Id;
  /** An Exclusive line only; absent for a single occurrence. */
  recurrence?: WeeklyRecurrence;
}

/** The body of PUT /api/requests/{id}/lines/{lineId}: the line's ask, replaced whole; the type stays. */
export interface LineEdit {
  quantity: number;
  start: Instant;
  end: Instant;
  namedResourceId?: Id;
  /** An Exclusive line only; absent for a single occurrence. */
  recurrence?: WeeklyRecurrence;
}

/**
 * GET /api/requests/{id}/draft: the lines with their Quotes and the server's totals. `shortfall` is
 * the Required sum above the Available Balance, 0 when it fits.
 */
export interface DraftView {
  request: RequestRecord;
  lines: RequestLine[];
  requiredSum: Credits;
  optionalSum: Credits;
  availableBalance: Credits;
  shortfall: Credits;
}

/** One row of GET /api/requests (paged). */
export interface RequestSummary {
  id: Id;
  team: TeamRef;
  state: RequestState;
  createdAt: Instant;
  submittedAt: Instant | null;
  lineCount: number;
  requiredSum: Credits;
}

// ---------------------------------------------------------------- Requests: submission and detail

/** A Resource an allocated Exclusive line is on. */
export interface AssignedResource {
  id: Id;
  name: string;
}

/**
 * One line of a Request detail. `reason` is a code such as `NO_FREE_INSTANCE`, `POOL_FULL`, or
 * `QUOTA_EXCEEDED`, with `reasonMessage` the server's sentence, for a line that waits or was
 * Dropped; `waitlistPosition` counts from 1 while the line is on its waitlist.
 */
export interface LineDetail {
  line: RequestLine;
  assignedResources: AssignedResource[];
  reason: string | null;
  reasonMessage: string | null;
  waitlistPosition: number | null;
  /** What an Exclusive or Metered line holds now, one part per occurrence; empty when nothing is allocated. */
  allocatedParts: AllocatedPart[];
}

/**
 * One entry of a Request's history: a change of the Request (`line` null) or of one line.
 * `fromState` is null when the Request was created; `actor` is null for the system.
 */
export interface RequestEvent {
  at: Instant;
  line: Id | null;
  fromState: string | null;
  toState: string;
  actor: Id | null;
  actorName: string | null;
  note: string | null;
}

/**
 * GET /api/requests/{id}: the Request, its lines as they stand, and its history, oldest first.
 * POST /api/requests/{id}/submit and /withdraw answer the Request in its new state (`RequestRecord`).
 */
export interface RequestDetail {
  request: RequestRecord;
  lines: LineDetail[];
  history: RequestEvent[];
}

// ---------------------------------------------------------------- Profiles and the skill list

/** GET /api/skills: an entry of the Administrator's skill list. A retired skill is no longer offered. */
export interface Skill {
  id: Id;
  name: string;
  retired: boolean;
}

/**
 * GET /api/members/{id}/profile (`me` for the caller): name, email, Team, skills, and availability,
 * and no other personal data. The Team is read-only; only an Administrator moves a Member.
 */
export interface MemberProfile {
  id: Id;
  name: string;
  email: string;
  team: TeamRef;
  skills: Skill[];
  availability: DayRange[];
}

/** One row of GET /api/teams/{id}/members (paged): a Member of the Team. */
export interface MemberSummary {
  id: Id;
  name: string;
  username: string;
  team: TeamRef;
  active: boolean;
  roles: Role[];
}

// ---------------------------------------------------------------- Notifications

/** What a notification is about. */
export type NotificationKind =
  | 'APPROVAL_REQUESTED'
  | 'CANDIDATE_SELECTED'
  | 'LOAN_FORMED'
  | 'REQUEST_UPDATE'
  | 'BUMPED'
  | 'WAITLIST_FILLED'
  | 'ESCALATED'
  | 'SUGGESTION'
  | 'PERIOD_ROLLOVER'
  | 'LOAN_ENDED';

/**
 * GET /api/notifications (paged: the caller's unread notices, newest first) and
 * POST /api/notifications/{id}/read. `link` is a client route such as "/requests/42", or null.
 */
export interface MemberNotification {
  id: Id;
  recipient: Id;
  kind: NotificationKind;
  text: string;
  link: string | null;
  createdAt: Instant;
  readAt: Instant | null;
}

// ---------------------------------------------------------------- Requests: Release and Refund

/** One occurrence of a line as allocated now: its window, shortened by an earlier end, and its instances or units. */
export interface AllocatedPart {
  window: TimeWindow;
  amount: number;
}

/** What a Release gives back: the whole line, an earlier end, some occurrences, or (Metered) fewer units. */
export type ReleaseKind = 'WHOLE' | 'EARLIER_END' | 'OCCURRENCES' | 'FEWER_UNITS';

/**
 * The body of POST /api/requests/{id}/lines/{lineId}/release, and the query of GET
 * .../release-preview. `newEnd` is for EARLIER_END, `occurrences` (their starts) for OCCURRENCES,
 * and `newUnits`, the units kept, for FEWER_UNITS.
 */
export interface ReleaseBody {
  kind: ReleaseKind;
  newEnd?: Instant;
  occurrences?: Instant[];
  newUnits?: number;
}

/**
 * One released piece of a Refund: the hours `released` of the occurrence `occurrence`, for `amount`
 * instances or units; `fraction` (such as 0.75) of its `attributable` share of the locked Quote,
 * by the lead time to the occurrence's start (`leadHours`, negative once it started).
 */
export interface RefundPiece {
  occurrence: TimeWindow;
  released: TimeWindow;
  amount: number;
  leadHours: number;
  fraction: number;
  attributable: Credits;
  refund: Credits;
}

/** GET .../release-preview: the Refund a Release would post now, and the pieces it sums. */
export interface RefundQuote {
  attributable: Credits;
  refund: Credits;
  pieces: RefundPiece[];
}

/** POST .../release: the line in its new state (RELEASED or PARTLY_RELEASED) and the Refund posted. */
export interface ReleaseOutcome {
  line: RequestLine;
  refund: RefundQuote;
}

// ---------------------------------------------------------------- Requests: weekly recurrence

/** An Exclusive line's window repeated on the same hours every week, `occurrences` weeks in all (2 to 52). */
export interface WeeklyRecurrence {
  occurrences: number;
}

// ---------------------------------------------------------------- Matched: Person lines, Shortlists, approvals
//
// The fields below extend interfaces declared above (TypeScript merges the declarations). They are
// optional so that Exclusive and Metered lines, and fixtures written before Person lines, need not
// name them; the server always sends them.

export interface RequestRecord {
  /** The end of the Objection Window, set at submission when a line needs approval and never changed. */
  windowEndsAt?: Instant | null;
}

export interface RequestLine {
  /** The one Person a Person line names (quantity 1), or null. */
  namedMember?: Id | null;
  namedMemberName?: string | null;
  /** The skills a skill-based Person line asks for; empty on any other line. */
  skills?: Skill[];
  /** A Person line's whole days, inclusive; null on other lines. */
  days?: DayRange | null;
}

/**
 * A Person line in POST /api/requests/{id}/lines and PUT .../lines/{lineId}: `start` is midnight of
 * the first day and `end` midnight after the last, company time; it names one Person in
 * `namedMemberId` (quantity 1) or asks for `skills`, a list of skill ids.
 */
export interface NewLine {
  namedMemberId?: Id;
  skills?: Id[];
}

export interface LineEdit {
  namedMemberId?: Id;
  skills?: Id[];
}

export type ApprovalState = 'OUTSTANDING' | 'APPROVED' | 'REFUSED' | 'CANCELED';

export type Decision = 'APPROVE' | 'REFUSE';

/** A Candidate selected for a Person line, with the state of their approval. */
export interface CandidateApproval {
  approval: Id;
  member: Id;
  name: string;
  team: TeamRef;
  state: ApprovalState;
  escalated: boolean;
  decidedByName: string | null;
  decidedAt: Instant | null;
  reason: string | null;
}

export interface LineDetail {
  /** A Person line's selected Candidates, in the order selected; empty on other lines. */
  candidates?: CandidateApproval[];
}

/** One row of a Shortlist: only what a Manager needs to choose. `position` counts from 1. */
export interface ShortlistEntry {
  position: number;
  member: Id;
  name: string;
  team: TeamRef;
  skills: string[];
  personDaysLent: number;
}

/** GET /api/requests/{id}/lines/{lineId}/shortlist: by person-days lent this Period, then name. */
export interface Shortlist {
  lineId: Id;
  candidates: ShortlistEntry[];
}

/**
 * GET /api/approvals and POST /api/approvals/{id}/decision: an approval as its lending Manager sees
 * it, with the Earning the lending Team would get and the end of the Objection Window.
 */
export interface ApprovalView {
  id: Id;
  requestId: Id;
  lineId: Id;
  candidate: Id;
  candidateName: string;
  requestingTeam: TeamRef;
  days: DayRange;
  earning: Credits;
  windowEndsAt: Instant | null;
  state: ApprovalState;
  escalated: boolean;
  decidedByName: string | null;
  decidedAt: Instant | null;
  reason: string | null;
}

// ---------------------------------------------------------------- Settings: the Capacity Planner's settings

export type DayOfWeek = 'MONDAY' | 'TUESDAY' | 'WEDNESDAY' | 'THURSDAY' | 'FRIDAY' | 'SATURDAY' | 'SUNDAY';

/** A Price Band: on its weekdays, from `start` to `end` ("HH:MM:SS"; an end of 00:00 is midnight), `multiplier` times the Unit Price. */
export interface PriceBand {
  weekdays: DayOfWeek[];
  start: string;
  end: string;
  multiplier: number;
}

/** A step of a Refund Schedule: a Release at least `minLead` (ISO-8601, such as "PT168H") ahead returns `fraction`. */
export interface RefundStep {
  minLead: string;
  fraction: number;
}

/** The prices of an Exclusive or Metered type. `bumpCutoff` is an ISO-8601 duration, null for a Metered type. */
export interface TypePricing {
  unitPrice: Credits;
  bands: PriceBand[];
  refundSchedule: { steps: RefundStep[] };
  bumpCutoff: string | null;
}

/**
 * GET /api/settings: every setting. `pricing` is keyed by type id, `quotas` by "teamId:typeId", and
 * `grants` (each Team's planned Grant for the current Period) by Team id.
 */
export interface PlannerSettings {
  currentPeriod: Period;
  objectionWindowWorkingDays: number;
  dayRate: Credits;
  priorityPremium: number;
  pricing: Record<string, TypePricing>;
  quotas: Record<string, number>;
  grants: Record<string, Credits>;
  periodMonths: number;
}

/** GET /api/settings/changes (paged, newest first): one logged change; a null value was not set. */
export interface SettingChangeEntry {
  id: Id;
  key: string;
  oldValue: string | null;
  newValue: string | null;
  actor: Id | null;
  actorName: string | null;
  at: Instant;
}

// ---------------------------------------------------------------- Administration: Members, Teams, and roles

/** GET /api/admin/teams: every Team, retired ones included, with its Manager (null while none) and active Members. */
export interface TeamOverview {
  id: Id;
  name: string;
  retired: boolean;
  manager: Id | null;
  managerName: string | null;
  activeMembers: number;
}

/** POST /api/admin/members: a new Member, their Team, and their initial password (8 to 72 characters). */
export interface NewMember {
  name: string;
  email: string;
  username: string;
  password: string;
  teamId: Id;
}

/** The roles an Administrator grants and revokes; MEMBER is held by every active Member. */
export type StoredRole = Exclude<Role, 'MEMBER'>;

export type AdminChangeKind =
  | 'MEMBER_CREATED'
  | 'MEMBER_DEACTIVATED'
  | 'MEMBER_MOVED'
  | 'ROLE_GRANTED'
  | 'ROLE_REVOKED'
  | 'TEAM_CREATED'
  | 'TEAM_RENAMED'
  | 'TEAM_RETIRED';

/**
 * GET /api/admin/changes (paged, newest first): one change an Administrator made. `member` is null for a
 * Team change; the values are readable text, such as "MEMBER, MANAGER" or a Team's name, null where none.
 */
export interface AdminChange {
  id: Id;
  kind: AdminChangeKind;
  member: Id | null;
  memberName: string | null;
  team: Id | null;
  teamName: string | null;
  oldValue: string | null;
  newValue: string | null;
  actor: Id | null;
  actorName: string | null;
  at: Instant;
}

// ---------------------------------------------------------------- Matched: Loans and Earnings

/**
 * GET /api/members/{id}/loans, and a Person line's `loans` once allocated: a Person lent by their
 * Team to another for whole days, inclusive. `daysLent` counts the Monday-to-Friday days, which the
 * lending Team earns the Day Rate for. A Loan is never accepted or declined.
 */
export interface Loan {
  id: Id;
  line: Id;
  member: Id;
  memberName: string;
  lendingTeam: TeamRef;
  borrowingTeam: TeamRef;
  days: DayRange;
  daysLent: number;
  endedEarly: boolean;
}

export interface LineDetail {
  /** The Loans a Person line formed when it was allocated; empty until then, and on other lines. */
  loans?: Loan[];
}

export interface LedgerTransaction {
  /** The Loan an Earning pays for; its `reason` is the Loan in words. Null on other Transactions. */
  loan?: Id | null;
}

// ---------------------------------------------------------------- Inventory: holder timeline and free filter

/** What a part of a Resource's timeline is. */
export type HoldingState = 'FREE' | 'HELD' | 'ALLOCATED';

/**
 * GET /api/inventory/resources/{id}/holders?from=&to=: one part of an Exclusive Resource's timeline.
 * The parts cover the window in order. A free part has no holder; a held or allocated part comes with
 * its Team, Request, and Priority mark only when the caller may see them (a Capacity Planner, the
 * Resource's owner, or the holding Team's Manager); otherwise `team` and `request` are null.
 */
export interface Holding {
  window: TimeWindow;
  state: HoldingState;
  team: TeamRef | null;
  request: Id | null;
  priority: boolean;
}

// ---------------------------------------------------------------- Matched: refusals and escalation

/**
 * One escalated approval of an EscalatedRequest: the Person line and whether it is Required, the
 * Candidate and the Team lending them, the silent Manager it was addressed to, the days, and the
 * Earning the lending Team would get.
 */
export interface EscalatedApproval {
  id: Id;
  lineId: Id;
  required: boolean;
  candidate: Id;
  candidateName: string;
  lendingTeam: TeamRef;
  silentManager: Id;
  silentManagerName: string;
  days: DayRange;
  earning: Credits;
}

/**
 * GET /api/escalations (Capacity Planner): a Request whose Objection Window lapsed at `lapsedAt`
 * with these approvals outstanding, the longest lapsed first. Each is decided with
 * POST /api/approvals/{id}/decision.
 */
export interface EscalatedRequest {
  id: Id;
  team: TeamRef;
  state: RequestState;
  lapsedAt: Instant | null;
  approvals: EscalatedApproval[];
}

// ---------------------------------------------------------------- Requests: an early Loan end

/** POST /api/loans/{id}/end: the Loan's new last day. The answer is the Loan as shortened. */
export interface EndLoanBody {
  newEnd: LocalDate;
}

export interface LedgerTransaction {
  /** The original Earning that an Earning correction (after an early Loan end) corrects; null otherwise. */
  corrects?: Id | null;
}

// ---------------------------------------------------------------- Dashboard

/**
 * GET /api/dashboard/utilization?periodId=: one Exclusive or Metered type over a Period (the
 * current one by default). Available hours are capacity x 24 x the Period's days. Hours are
 * rounded to 2 decimals and the percentage to 2 decimals of a percent. The Period to date runs from
 * its start to `toDate` (now, held within the Period); `idleHoursToDate` is idle capacity over it.
 */
export interface TypeUtilization {
  type: Id;
  name: string;
  allocationClass: AllocationClass;
  period: Id;
  capacity: number;
  availableHours: number;
  allocatedHours: number;
  idleHours: number;
  utilizationPercent: number;
  toDate: Instant;
  idleHoursToDate: number;
}

/** GET /api/dashboard/idle?days=7: one type's idle hours from now over the coming days. */
export interface TypeIdle {
  type: Id;
  name: string;
  allocationClass: AllocationClass;
  days: number;
  from: Instant;
  to: Instant;
  capacity: number;
  availableHours: number;
  allocatedHours: number;
  idleHours: number;
}

/** GET /api/dashboard/waiting: the lines waiting on one type now. */
export interface TypeWaiting {
  type: Id;
  name: string;
  allocationClass: AllocationClass;
  waiting: number;
}

/**
 * GET /api/dashboard/credits?periodId=: one Team's credits for a Period. Balance and Available are
 * the Account now, or the Period's closing figures once it has `ended`.
 */
export interface TeamCredits {
  team: Id;
  teamName: string;
  period: Id;
  grants: Credits;
  charges: Credits;
  earnings: Credits;
  refunds: Credits;
  expired: Credits;
  balance: Credits;
  available: Credits;
  ended: boolean;
}

/** GET /api/dashboard/person-days?periodId=: one Team's person-days lent and borrowed in a Period. */
export interface PersonDays {
  team: Id;
  teamName: string;
  period: Id;
  lent: number;
  borrowed: number;
}

// ---------------------------------------------------------------- Suggestions

/** An immutable original ask and the Manager's decision. */
export interface Suggestion {
  id: Id;
  memberId: Id;
  memberName: string;
  managerId: Id | null;
  managerName: string | null;
  typeName: string;
  proposal: NewLine;
  note: string | null;
  state: 'OPEN' | 'ACCEPTED' | 'DECLINED';
  acceptedLineId: Id | null;
  decidedBy: Id | null;
  decidedByName: string | null;
  decidedAt: Instant | null;
  reason: string | null;
  createdAt: Instant;
}

// ---------------------------------------------------------------- Metered usage

/**
 * GET /api/usage?periodId=: one Allocated Metered allocation of a type the Resource Owner owns,
 * overlapping the Period. Requested unit-hours are units x the window's hours. `usedUnits`,
 * `recordedAt`, and `recordedBy` (a name) are null until usage is recorded; `recordable` says
 * whether the Period containing it has ended. PUT /api/usage/{id} with `{ usedUnits }` records it.
 */
export interface MeteredUsage {
  id: Id;
  team: TeamRef;
  request: Id;
  type: Id;
  typeName: string;
  units: number;
  window: TimeWindow;
  requestedUnitHours: number;
  usedUnits: number | null;
  recordedAt: Instant | null;
  recordedBy: string | null;
  recordable: boolean;
}

/**
 * GET /api/dashboard/usage?periodId=: requested against used unit-hours of one Team on one Metered
 * type, over the allocations whose usage is recorded, clipped to the Period; `unrecorded` counts the
 * others.
 */
export interface TeamTypeUsage {
  team: Id;
  teamName: string;
  type: Id;
  typeName: string;
  period: Id;
  requestedUnitHours: number;
  usedUnitHours: number;
  recorded: number;
  unrecorded: number;
}

// ---------------------------------------------------------------- Service tiers

/**
 * A service tier of a Metered type (GET /api/settings/tiers/{typeId}): its premium, at least 1.0,
 * multiplies the Unit Price of a line marked with it, and ranks it: a line Bumps only lower tiers.
 */
export interface ServiceTier {
  id: Id;
  name: string;
  premium: number;
}

export interface TypePricing {
  /** A Metered type's tiers, lowest premium first; empty for an Exclusive type. */
  tiers?: ServiceTier[];
}

export interface RequestLine {
  /** A Metered line's service tier, or null for none; the Quote then carries its premium. */
  tier?: Id | null;
  tierName?: string | null;
}

export interface NewLine {
  /** A Metered line only; absent or null for no tier. */
  tierId?: Id | null;
}

export interface LineEdit {
  /** A Metered line only; absent or null for no tier. */
  tierId?: Id | null;
}

// ---------------------------------------------------------------- Demand surcharge

export interface TypePricing {
  /** The demand surcharge rate, 0 when off: a Quote is multiplied by 1 + rate × the type's peak fill. */
  surchargeRate?: number;
}

export interface RequestLine {
  /** The demand surcharge multiplier in a Draft line's current Quote, such as 1.5; null when none applies or once locked. */
  surcharge?: number | null;
}

// ---------------------------------------------------------------- Quick sign-in (server profile demo only)

/** One demo Member; `roles` are those besides MEMBER. */
export interface DemoAccount {
  username: string;
  name: string;
  team: TeamRef;
  roles: Role[];
}

/** GET /api/demo/accounts: answers only under the server's demo profile, 401 or 404 otherwise. */
export interface DemoAccounts {
  password: string;
  accounts: DemoAccount[];
}
