package com.aoo.bcg.club;

import com.aoo.bcg.billing.JdbcBillingService;
import com.aoo.bcg.common.id.DistributedIdGenerator;
import com.aoo.bcg.gamespi.ChengduMahjongBaseScore;
import com.aoo.bcg.gamespi.GameIdentityPolicy;
import com.aoo.bcg.gamespi.PublishedPdkDisplayBaseScore;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.sql.*;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Consumer;

/** Bridges historical club actions onto the authoritative JDBC club aggregate. */
public final class ClubDispatchService {
    private static final long NEW_UNION_TOTAL_SCORE = 20_000_000L;
    static final String UNION_ACTIVITY_SHARE_OVERRIDE_PREFIX = "unionActivityShare.pct.";
    private static final List<Integer> DEFAULT_PROMOTION_COLUMNS = List.of(0, 3, 4, 6, 7, 8, 9, 10);
    private static final Set<Integer> ALLOWED_PROMOTION_COLUMNS = Set.copyOf(DEFAULT_PROMOTION_COLUMNS);
    private static final List<Integer> DEFAULT_PROMOTION_SECOND_COLUMNS = List.of(0, 1, 2);
    private static final Set<Integer> ALLOWED_PROMOTION_SECOND_COLUMNS = Set.copyOf(DEFAULT_PROMOTION_SECOND_COLUMNS);
    private static final String PROMOTION_COLUMNS_SETTING = "promotion.showList";
    private static final String PROMOTION_SECOND_COLUMNS_SETTING = "promotion.showListSecond";
    /** Public Club actions are canonically owned by the Lobby/Club boundary. */
    public static final String CANONICAL_OWNER = "Lobby/Club";

    private static final System.Logger LOG = System.getLogger(ClubDispatchService.class.getName());
    private static final int PAGE_SIZE = 20;
    private final DataSource source;
    private final JdbcClubService clubs;
    private final JdbcBillingService billing;
    private final ObjectMapper json;
    private final Clock clock;
    private final ClubCreatePolicy createPolicy;
    private final ClubStatisticsReport statisticsReport;
    private final ClubDailyReport dailyReport;
    private static final java.util.concurrent.atomic.AtomicBoolean DAILY_REPORT_STARTED =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final int JOIN_PREVIEW_PER_MINUTE = 24;
    private static final int JOIN_PREVIEW_MAX_ACTIVE_ACTORS = 4096;
    private final Map<Long, Integer> joinPreviewReads = new HashMap<>();
    private long joinPreviewMinute = Long.MIN_VALUE;

    public ClubDispatchService(DataSource source, ObjectMapper json, Clock clock) {
        this(source, json, clock, new DistributedIdGenerator(37, clock), null);
    }

    public ClubDispatchService(DataSource source, ObjectMapper json, Clock clock, ClubCreatePolicy policy) {
        this(source, json, clock, new DistributedIdGenerator(37, clock), Objects.requireNonNull(policy));
    }

    ClubDispatchService(DataSource source, ObjectMapper json, Clock clock, java.util.function.LongSupplier ledgerIds) {
        this(source, json, clock, ledgerIds, null);
    }

    ClubDispatchService(DataSource source, ObjectMapper json, Clock clock,
            java.util.function.LongSupplier ledgerIds, ClubCreatePolicy policy) {
        this(source,json,clock,ledgerIds,policy,TerminalFeeAuthorizedRollout.editingBaseShare());
    }

    ClubDispatchService(DataSource source, ObjectMapper json, Clock clock,
            java.util.function.LongSupplier ledgerIds, ClubCreatePolicy policy,
            TerminalFeeAuthorizedRollout baseShareRollout) {
        this.source = Objects.requireNonNull(source);
        this.baseShareRollout=baseShareRollout;
        this.json = Objects.requireNonNull(json);
        this.clock = Objects.requireNonNull(clock);
        this.clubs = new JdbcClubService(source, json, clock);
        this.billing = new JdbcBillingService(source, Objects.requireNonNull(ledgerIds), clock);
        this.createPolicy = policy;
        this.statisticsReport = new ClubStatisticsReport(source);
        this.dailyReport = new ClubDailyReport(source, json, clock);
        // Enable on the Club-serving process after the snapshot migration.
        if (Boolean.parseBoolean(System.getenv("AOO_CLUB_DAILY_REPORT_ENABLED"))
                && DAILY_REPORT_STARTED.compareAndSet(false, true)) dailyReport.start();
    }

    private final TerminalFeeAuthorizedRollout baseShareRollout;

    public enum ClubRoleKind { ADMINISTRATOR, CAPTAIN }
    public record ClubRoleChange(long clubId, long accountId, ClubRoleKind kind) {}

    public Object dispatch(long actor, String requestId, String action, Map<String, Object> packet) {
        return dispatch(actor, requestId, action, packet, ignored -> {});
    }

    public Object dispatch(long actor, String requestId, String action, Map<String, Object> packet,
            Consumer<ClubRoleChange> roleChanges) {
        Objects.requireNonNull(roleChanges);
        String canonical = action == null ? "" : action.replaceFirst("^Club\\.", "club.");
        Map<String, Object> payload = packet == null ? Map.of() : packet;
        return switch (canonical) {
            case "club.CGetClubListMin", "club.CGetClubListMin2" -> clubList(actor);
            case "club.CClubTop" -> pinClub(actor, requestId, payload);
            case "club.CClubCreate" -> createClub(actor, requestId, payload);
            case "club.CGetClubListById" -> clubDetail(requireMember(clubId(payload), actor), actor);
            case "club.CClubJoinPreview" -> joinClubPreview(actor, payload);
            case "club.CClubJoin" -> joinClub(actor, requestId, payload);
            case "club.CClubFindPIDInfo" -> findPlayer(actor, payload);
            case "club.CClubFindPIDAdd" -> invitePlayer(actor, requestId, payload);
            case "club.CClubGetMemberManage" -> members(actor, payload);
            case "club.CClubOnlinePlayerCount" -> onlineCount(payload);
            case "club.CClubGetShowOnlinePlayerNum" -> Map.of("showOnlinePlayerNum", setting(requireMember(clubId(payload), actor), "showOnlinePlayerNum", 1));
            case "club.CClubChangeShowOnlinePlayerNum" -> changeSetting(actor, requestId, payload, "showOnlinePlayerNum", number(payload, "showOnlinePlayerNum", 1));
            case "club.CClubChangePlayerStatus" -> changePlayerStatus(actor, requestId, payload);
            case "club.CClubKickOutNeedConfirm" -> kickGate(actor, payload);
            case "club.CClubSetMinister" -> setMinister(actor, requestId, payload, roleChanges);
            case "club.CClubSubordinateLevelAppoint" -> persistPromotionWrite(actor, requestId, canonical, payload, roleChanges);
            case "club.CClubSetPromotionMinister" -> setPromotionManager(actor, requestId, payload);
            case "club.CClubChangePlayerRemarkName" -> changeRemark(actor, requestId, payload);
            case "club.CClubGetUplevelPromotion" -> getPromotionParent(actor, payload);
            case "club.CClubChangePromotionBelong", "club.CClubPartnerChange" -> changePromotionParent(actor, requestId, payload);
            case "club.CClubSubordinateList" -> subordinateList(actor, payload);
            // This read ends with InfoSelf; it must not fall through to the legacy write dispatcher.
            case "club.CClubMyCommission", "club.CClubPromotionShareInfoSelf" -> promotionInfo(actor, canonical, payload);
            case "club.CClubPromotionBaseShareChange" -> saveBaseShare(actor, requestId, payload);
            case "club.CClubPromotionSectionChangeList" -> promotionFeeSectionList(actor, payload);
            case "club.CClubPromotionShareSectionChangeBatch" -> savePromotionFeeSections(actor, requestId, payload);
            case "club.CClubGetAllRoomMin" -> roomList(actor, payload);
            case "club.CClubFindRoom" -> findRoom(actor, payload);
            case "club.CClubRoomInfoDetails" -> roomDetail(actor, payload);
            case "club.CClubRoomConfigItemList" -> quickRoomConfigs(actor, payload);
            case "club.CClubGetCreateGameSet" -> managedRoomConfigs(actor, payload);
            case "club.CClubCreateGameSet", "club.CClubRoomCfgSave" -> saveRoomConfig(actor, requestId, payload);
            case "club.CClubCreateGameSetChangge" -> changeRoomConfig(actor, requestId, payload);
            case "club.CClubGroupingList" -> groupingList(actor, payload);
            case "club.CClubGroupingAdd" -> addGrouping(actor, requestId, payload);
            case "club.CClubGroupingRemove" -> removeGrouping(actor, requestId, payload);
            case "club.CClubGroupingMemberList" -> groupingMembers(actor, payload);
            case "club.CClubGroupingPidFind" -> groupingFind(actor, payload);
            case "club.CClubGroupingPidAdd" -> groupingPid(actor, requestId, payload, true);
            case "club.CClubGroupingPidRemove" -> groupingPid(actor, requestId, payload, false);
            case "union.CUnionGroupingList" -> groupingList(actor, payload);
            case "union.CUnionGroupingAdd" -> addGrouping(actor, requestId, payload);
            case "union.CUnionGroupingRemove" -> removeGrouping(actor, requestId, payload);
            case "union.CUnionGroupingMemberList" -> groupingMembers(actor, payload);
            case "union.CUnionGroupingPidFind" -> groupingFind(actor, payload);
            case "union.CUnionGroupingPidAdd" -> groupingPid(actor, requestId, payload, true);
            case "union.CUnionGroupingPidRemove" -> groupingPid(actor, requestId, payload, false);
            case "club.CClubBanRoomConigList" -> banRoomList(actor, payload);
            case "club.CClubBanRoomConigOp" -> banRoomSave(actor, requestId, payload);
            case "club.CClubMemberClubCentInfo" -> clubCentInfo(actor, payload);
            case "club.CClubSubordinateLevelSportsPoint" -> subordinateSportsPointInfo(actor, payload);
            case "club.CClubCentUpdate", "club.CClubSubordinateLevelClubCentUpdate",
                    "club.CClubSubordinateLevelSportsPointUpdate", "union.CUnionClubCentUpdate" -> clubCentUpdate(actor, requestId, payload);
            case "club.CClubGetCaseSprotsChange" -> caseClubCentChange(actor, requestId, payload);
            case "club.CClubDynamic" -> dynamicRows(actor, payload);
            case "club.CClubMemberLifecycleMessages" -> memberLifecycleMessages(actor, payload);
            case "club.CClubSportsPointDynamicByPid", "club.CClubSportsPointMemberDynamicByPid",
                    "union.CUnionSportsPointMemberDynamicByPid" -> clubCentDynamic(actor, payload);
            case "club.CClubCentDynamicByPid", "club.CClubCentMemberDynamicByPid",
                    "club.CClubCentChangeRecordByPid" -> clubCentDynamic(actor, payload);
            case "union.CUnionCreate" -> createUnion(actor, requestId, payload);
            case "union.CUnionGetConfig" -> unionConfig(actor, payload);
            case "union.CUnionSetConfig" -> setUnionConfig(actor, requestId, payload);
            case "union.CUnionChangeDimondsAttention" -> changeUnionDiamondsAttention(actor, requestId, payload);
            case "union.CUnionMemberList" -> unionMembers(actor, payload);
            case "union.CUnionPromotionShareInfo" -> updateUnionActivityShare(actor, requestId, payload);
            case "union.CUnionMemberExamineList" -> unionMemberExamineList(actor, payload);
            case "union.CUnionMemberExamineOperate" -> unionMemberExamineOperate(actor, requestId, payload);
            case "union.CUnionChangeSkin" -> changeUnionSkin(actor, requestId, payload);
            case "union.CUnionJoin" -> joinUnion(actor, requestId, payload);
            case "union.CUnionDissolve" -> dissolveUnion(actor, requestId, payload);
            case "union.CUnionRoomCfgList" -> unionRoomConfigs(actor, payload);
            case "union.CUnionRoomCfgCount" -> unionRoomConfigCount(actor, payload);
            case "union.CUnionRoomCfgUpdate" -> updateUnionRoomConfig(actor, requestId, payload);
            case "union.CUnionRoomCfgSave" -> saveUnionRoomPreference(actor, requestId, payload);
            case "union.CUnionRoomConfigItemList" -> unionQuickRoomConfigs(actor, payload);
            case "union.CUnionCreateRoom" -> saveUnionRoomConfig(actor, requestId, payload);
            case "union.CUnionGetAllRoomMin" -> roomList(actor, payload);
            case "union.CUnionRoomInfoDetails" -> roomDetail(actor, payload);
            case "club.CClubRoomIdOperation" -> markRoomViewed(actor, requestId, payload);
            case "club.CClubPlayerRecord", "club.CClubMemberRoomRecordList" -> playerRecordRows(actor, payload);
            case "club.CClubPlayerRecordCount" -> playerRecordCount(actor, payload);
            case "club.CGetClubRankCent" -> clubBoxBalance(actor, payload);
            case "club.CGetClubRankRecords" -> clubBoxRecords(actor, payload);
            case "club.CModifyClubRankCent" -> clubBoxTransfer(actor, requestId, payload);
            case "club.CClubPersonalClubCentWarningChange", "club.CClubCentWarningChange",
                    "union.CUnionClubCentWarningChange" -> changeWarning(actor, requestId, canonical, payload);
            case "club.CClubSChoolReport" -> schoolReport(actor, payload);
            case "club.CClubPromotionLevelReportForm" -> dailyReport.read(requireMember(clubId(payload), actor),
                    actor, number(payload, "pid", actor));
            case "club.CClubStatisticsReport" -> statisticsReport.query(actor, payload,
                    (club, union) -> requireUnionActivityOwner(requireMember(club, actor), union, actor));
            case "club.CClubClose" -> clubDetail(clubs.dissolve(key(requestId, canonical), clubId(payload), actor), actor);
            case "club.CClubGetCompetitionTime" -> competitionTimes();
            default -> promotionOrUnsupported(actor, requestId, canonical, payload);
        };
    }

    public List<Map<String, Object>> invitations(long actor) {
        return clubs.list().stream()
                .filter(state -> "ACTIVE".equals(state.status()))
                .flatMap(state -> state.invites().stream()
                        .filter(invite -> invite.playerId() == actor && !invite.accepted()
                                && invite.expiresAt().isAfter(clock.instant()))
                        .map(invite -> {
                            Map<String, Object> row = new LinkedHashMap<>();
                            row.put("clubId", state.id());
                            row.put("clubName", state.name());
                            row.put("token", invite.token());
                            row.put("expiresAt", invite.expiresAt().toString());
                            return row;
                        }))
                .toList();
    }

    private Object promotionOrUnsupported(long actor, String requestId, String action, Map<String, Object> payload) {
        if (action.startsWith("union.")) return unionReadShape(action);
        if (!action.startsWith("club.")) throw new IllegalArgumentException("unsupported club action");
        if (action.contains("PromotionLevelIncludeAll")) return promotionList(actor, payload);
        if (action.contains("PidInfo") || action.endsWith("Info")) return promotionInfo(actor, action, payload);
        if (action.contains("LevelList") || action.contains("TeamList")) return promotionList(actor, payload);
        if (action.contains("Ranked")) return Map.of("clubRankInfoList", List.of(), "clubCompetitionRankedItems", List.of(), "pageNumTotal", 1);
        if (action.contains("Dynamic")) return List.of();
        if (action.contains("Record") || action.contains("Report")) return Map.of("items", List.of(), "list", List.of(), "pageNumTotal", 1);
        if (isPersistentPromotionWrite(action)) return persistPromotionWrite(actor, requestId, action, payload);
        throw new IllegalArgumentException("unsupported club action: " + action);
    }

    private boolean isPersistentPromotionWrite(String action) {
        return action.contains("Promotion") || action.contains("Share") || action.contains("Warning")
                || action.contains("AlivePoint") || action.contains("EliminatePoint")
                || action.contains("SubordinateLevel") || action.contains("Caption")
                || action.contains("ChangeTotalPointShowStatus") || action.contains("SavePromotionShowLits")
                || action.contains("FixedShare");
    }

    private Object unionReadShape(String action) {
        if (action.contains("Notify")) return Map.of("items", List.of());
        if (action.contains("List") || action.contains("Dynamic") || action.contains("Record")
                || action.contains("Report") || action.contains("GetAllRoom")) return List.of();
        if (action.contains("Config") || action.contains("Info") || action.contains("Sum")) return Map.of();
        throw new IllegalArgumentException("unsupported union action: " + action);
    }

    private Object persistPromotionWrite(long actor, String requestId, String action, Map<String, Object> payload) {
        return persistPromotionWrite(actor, requestId, action, payload, ignored -> {});
    }

    private Object persistPromotionWrite(long actor, String requestId, String action, Map<String, Object> payload,
            Consumer<ClubRoleChange> roleChanges) {
        long clubId = clubId(payload);
        ClubRoleChange[] committedChange = {null};
        JdbcClubService.State state = clubs.update(key(requestId, action), clubId, current -> {
            boolean directPromotionInvite = action.endsWith("CClubPromotionPidAdd");
            boolean directLevelPromotion = action.endsWith("CClubPromotionLevelPidAdd");
            if (directPromotionInvite) requirePromotionInvitePermission(current, actor);
            else if (action.contains("SubordinateLevelAppoint")) requireSubordinateAppointmentPermission(current, actor);
            else requireManager(current, actor);
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.put("legacyWrite." + action + "." + number(payload, "pid", number(payload, "opPid", actor)), new LinkedHashMap<>(payload));
            if (action.endsWith("CClubSavePromotionShowLits")) {
                settings.put(PROMOTION_COLUMNS_SETTING, promotionColumnsForWrite(
                        payload.get("showList"), ALLOWED_PROMOTION_COLUMNS, "showList"));
                settings.put(PROMOTION_SECOND_COLUMNS_SETTING, promotionColumnsForWrite(
                        payload.get("showListSecond"), ALLOWED_PROMOTION_SECOND_COLUMNS, "showListSecond"));
            }
            Map<Long, String> members = new LinkedHashMap<>(current.members());
            Map<Long, JdbcClubService.MemberExtraState> extras = new LinkedHashMap<>(current.memberExtras());
            long pid = number(payload, "pid", number(payload, "opPid", 0));
            boolean subordinateAppointment = action.contains("SubordinateLevelAppoint");
            int subordinateType = (int) number(payload, "type", 0);
            if (subordinateAppointment) {
                if (pid <= 0 || pid == actor || (subordinateType != 0 && subordinateType != 1)) {
                    throw new IllegalArgumentException("invalid subordinate appointment");
                }
                if (!directMembers(current, actor).contains(pid)) {
                    throw new SecurityException("direct subordinate required");
                }
                if (subordinateType == 1 && current.memberExtras().values().stream()
                        .anyMatch(member -> member.upPlayerId() == pid)) {
                    throw new IllegalArgumentException("captain has direct subordinates");
                }
            }
            if (directLevelPromotion && (pid <= 0 || pid == actor)) throw new IllegalArgumentException("invalid promotion candidate");
            JdbcClubService.MemberExtraState candidate = extras.get(pid);
            if (directLevelPromotion && candidate != null
                    && (candidate.promotionManager() || candidate.upPlayerId() > 0)) {
                throw new IllegalArgumentException("promotion candidate already bound");
            }
            if (action.endsWith("CClubPromotionShareChange") && pid > 0) {
                settings.put("promotionShareType." + pid, number(payload, "type", 0));
                settings.put("promotionShareValue." + pid, decimal(payload.get("value")));
            }
            if ((directPromotionInvite || directLevelPromotion) && pid > 0 && !members.containsKey(pid)) members.put(pid, "MEMBER");
            if (pid > 0 && members.containsKey(pid)) {
                JdbcClubService.MemberExtraState old = extras.getOrDefault(pid,
                        new JdbcClubService.MemberExtraState("", false, 0, BigDecimal.ZERO,
                                BigDecimal.ZERO, BigDecimal.ZERO, 0));
                boolean promotion = old.promotionManager();
                long up = old.upPlayerId();
                if (directPromotionInvite || directLevelPromotion) up = actor;
                if (subordinateAppointment) {
                    promotion = subordinateType == 0;
                    if (subordinateType == 0) up = actor;
                }
                else if (action.contains("PromotionLevelPidAdd")) promotion = true;
                if (action.contains("SubordinateLevelDelete") || action.contains("CancleCaption")) promotion = false;
                long newParent = number(payload, "upLevelId", number(payload, "partnerPid", up));
                if (newParent > 0) up = newParent;
                if (subordinateAppointment && subordinateType == 1
                        && "OWNER".equals(current.members().get(actor))) up = 0;
                int eliminatePoint = old.eliminatePoint();
                if (action.contains("EliminatePoint")) eliminatePoint = (int) number(payload, "value", eliminatePoint);
                extras.put(pid, new JdbcClubService.MemberExtraState(old.remarkName(), promotion, up,
                        decimal(old.clubCent()), decimal(old.caseClubCent()), decimal(old.warningPoint()),
                        eliminatePoint));
                if ("club.CClubSubordinateLevelAppoint".equals(action) && old.promotionManager() != promotion) {
                    committedChange[0] = new ClubRoleChange(current.id(), pid, ClubRoleKind.CAPTAIN);
                }
            }
            JdbcClubService.State next = JdbcClubService.copy(current, current.name(), current.status(), Map.copyOf(members),
                    current.templates(), current.tables(), current.invites(), current.records(),
                    current.ledger(), settings, current.applications(), extras, current.groupings(),
                    current.roomBans(), current.viewedRooms());
            return (directPromotionInvite || directLevelPromotion) && pid > 0
                    ? ClubMemberLifecycle.record(current, next, ClubMemberLifecycle.Kind.JOIN_INVITED, pid, actor, clock.instant())
                    : next;
        });
        if (committedChange[0] != null) notifyClubRoleChange(roleChanges, committedChange[0]);
        return Map.of("saved", true, "clubId", state.id());
    }

    private static void notifyClubRoleChange(Consumer<ClubRoleChange> listener, ClubRoleChange change) {
        try {
            listener.accept(change);
        } catch (RuntimeException failure) {
            // A best-effort UI wake-up cannot invalidate an already committed write.
            LOG.log(System.Logger.Level.WARNING, "club role invalidation delivery failed", failure);
        }
    }

    private static List<Integer> promotionColumnsForWrite(Object value, Set<Integer> allowed, String field) {
        if (!(value instanceof Collection<?> values)) throw new IllegalArgumentException(field + " is required");
        List<Integer> result = new ArrayList<>();
        for (Object item : values) {
            if (!(item instanceof Number number)) throw new IllegalArgumentException(field + " contains a non-number");
            double raw = number.doubleValue();
            int column = number.intValue();
            if (!Double.isFinite(raw) || raw != column || !allowed.contains(column)) {
                throw new IllegalArgumentException(field + " contains an unsupported column");
            }
            if (result.contains(column)) throw new IllegalArgumentException(field + " contains a duplicate column");
            result.add(column);
        }
        return List.copyOf(result);
    }

    private static List<Integer> promotionColumns(Object value, List<Integer> defaults, Set<Integer> allowed) {
        try {
            return promotionColumnsForWrite(value, allowed, "stored promotion columns");
        } catch (IllegalArgumentException ignored) {
            return defaults;
        }
    }

    private void requirePromotionInvitePermission(JdbcClubService.State state, long actor) {
        requireMember(state, actor);
        String role = state.members().get(actor);
        JdbcClubService.MemberExtraState actorExtra = extra(state, actor);
        if (!"OWNER".equals(role) && !"ADMIN".equals(role) && !"MANAGER".equals(role)
                && !actorExtra.promotionManager()) {
            throw new SecurityException("promotion invite permission required");
        }
    }

    private void requireSubordinateAppointmentPermission(JdbcClubService.State state, long actor) {
        requireMember(state, actor);
        String role = state.members().get(actor);
        if (!"OWNER".equals(role) && !"ADMIN".equals(role) && !"MANAGER".equals(role)
                && !extra(state, actor).promotionManager()) {
            throw new SecurityException("subordinate appointment permission required");
        }
    }

    private Object promotionFeeSectionList(long actor, Map<String, Object> payload) {
        long clubId = PromotionFeeSectionConfig.clubId(payload);
        long target = PromotionFeeSectionConfig.target(payload);
        JdbcClubService.State state = requireMember(clubId, actor);
        if (Boolean.TRUE.equals(payload.get("isShowSelf"))) {
            if (target != actor) throw new SecurityException("self promotion sections required");
        } else requirePromotionFeeSectionUpper(state, actor, target);
        return PromotionFeeSectionConfig.read(state, target);
    }

    private Object savePromotionFeeSections(long actor, String requestId, Map<String, Object> payload) {
        long clubId = PromotionFeeSectionConfig.clubId(payload);
        long target = PromotionFeeSectionConfig.target(payload);
        // Idempotent requests can return an earlier receipt; recheck current authority first.
        requirePromotionFeeSectionUpper(requireMember(clubId, actor), actor, target);
        Map<Integer, BigDecimal> submitted = PromotionFeeSectionConfig.submitted(payload.get("promotionSectionCalcActiveItems"));
        clubs.update(key(requestId, "club.CClubPromotionShareSectionChangeBatch")
                + ":" + clubId + ":" + actor + ":" + target, clubId, current -> {
            requirePromotionFeeSectionUpper(current, actor, target);
            return PromotionFeeSectionConfig.write(current, target, submitted);
        });
        JdbcClubService.State readback = requireMember(clubId, actor);
        requirePromotionFeeSectionUpper(readback, actor, target);
        return PromotionFeeSectionConfig.receipt(readback, target, submitted);
    }

    private void requirePromotionFeeSectionUpper(JdbcClubService.State state, long actor, long target) {
        requireManager(state, actor);
        if (target == actor || !directMembers(state, actor).contains(target)
                || !extra(state, target).promotionManager())
            throw new SecurityException("direct promotion subordinate required");
    }

    private boolean baseShareAccess(JdbcClubService.State state, long actor) {
        if(baseShareRollout==null || !baseShareRollout.matchesClub(state)
                || !Set.of("OWNER","ADMIN","MANAGER").contains(state.members().getOrDefault(actor,""))) return false;
        try(var tx=source.getConnection()){
            baseShareRollout.verify(tx);
            return true;
        }catch(Exception blocked){
            LOG.log(System.Logger.Level.WARNING,"Base share scope did not verify: {0}",blocked.getClass().getSimpleName());
            return false;
        }
    }

    private boolean isBaseShareTarget(JdbcClubService.State state,long actor,long pid) {
        return pid>0 && pid!=actor && state.members().containsKey(pid)
                && extra(state,pid).promotionManager()
                && effectiveParent(state,pid,ownerId(state))==actor;
    }

    private void requireBaseShareTarget(JdbcClubService.State state,long actor,long pid) {
        requireManager(state,actor);
        if(baseShareRollout==null || !baseShareRollout.matchesClub(state) || !isBaseShareTarget(state,actor,pid))
            throw new SecurityException("approved direct captain required");
    }

    private Object saveBaseShare(long actor,String requestId,Map<String,Object> packet) {
        long club=PromotionFeeSectionConfig.clubId(packet);
        long target=PromotionFeeSectionConfig.target(packet);
        if(club!=number(packet,"clubId",0) || club!=number(packet,"opClubId",0))
            throw new IllegalArgumentException("both club identifiers are required");
        requireBaseShareTarget(requireMember(club,actor),actor,target);
        BigDecimal submitted=PromotionBaseShare.percent(packet.get("value"));
        clubs.updateVerified(key(requestId,"club.CClubPromotionBaseShareChange")
                +":"+club+":"+actor+":"+target,club,baseShareRollout::verify,current->{
            requireBaseShareTarget(current,actor,target);
            Map<String,Object> settings=new LinkedHashMap<>(current.settings());
            settings.put(PromotionBaseShare.key(target),submitted);
            return JdbcClubService.copy(current,current.name(),current.status(),current.members(),current.templates(),
                    current.tables(),current.invites(),current.records(),current.ledger(),Map.copyOf(settings),
                    current.applications(),current.memberExtras(),current.groupings(),current.roomBans(),current.viewedRooms());
        });
        var readback=requireMember(club,actor);
        requireBaseShareTarget(readback,actor,target);
        var saved=PromotionBaseShare.configured(readback,target);
        if(saved.compareTo(submitted)!=0) throw new IllegalStateException("base share readback differs");
        return Map.of("saved",true,"clubId",club,"pid",target,"baseSharePercent",saved);
    }

    private Object promotionInfo(long actor, String action, Map<String, Object> payload) {
        boolean selfShare = "club.CClubMyCommission".equals(action) || "club.CClubPromotionShareInfoSelf".equals(action);
        long pid = selfShare ? actor : number(payload, "pid", number(payload, "opPid", actor));
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        Map<String, Object> player = profile(pid);
        if (action.endsWith("CClubPromotionLevelPidInfo")) {
            requireManager(state, actor);
            int type = state.members().containsKey(pid) && extra(state, pid).upPlayerId() > 0 ? 2 : 0;
            return Map.of("player", player, "type", type);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("player", player);
        out.put("sign", true);
        out.put("reservedValue", 0);
        out.put("minShareValue", 0);
        out.put("minShareFixedValue", 0);
        out.put("doShareValue", 100);
        out.put("doShareFixedValue", 100);
        out.put("minAllowShareToValue", 0);
        out.put("shareType", setting(state, "promotionShareType." + pid, 0));
        out.put("shareValue", decimal(state.settings().get("promotionShareValue." + pid)));
        out.put("shareFixedValue", decimal(state.settings().get("promotionShareValue." + pid)));
        if (selfShare || action.endsWith("CClubPromotionShareInfo")) {
            if (selfShare || (pid != actor && directMembers(state, actor).contains(pid)
                    && extra(state, pid).promotionManager()
                    && Set.of("OWNER", "ADMIN", "MANAGER").contains(state.members().get(actor)))) {
                out.putAll(PromotionFeeSectionConfig.read(state, pid));
                if(!selfShare && isBaseShareTarget(state,actor,pid) && baseShareAccess(state,actor))
                    out.put("baseSharePercent",PromotionBaseShare.configured(state,pid));
            }
        } else {
            out.put("promotionShareSectionItems", List.of(section(1, 0, 100, 0)));
        }
        return out;
    }

    private Map<String, Object> promotionList(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        String query = text(payload, "query", "").trim();
        Collection<Long> candidates = directMembers(state, actor);
        Map<Long,List<Long>> teamChildren = teamChildren(state);
        LOG.log(System.Logger.Level.INFO, "[ClubPromotion] list clubId={0} actor={1} query={2} members={3} candidates={4}",
                state.id(), actor, query, state.members().keySet(), candidates);
        Map<Long, Long> activity = gameScoreChangeTimes(state);
        boolean baseShareSupported=baseShareAccess(state,actor);
        List<Map<String, Object>> rows = selfFirst(candidates, actor).stream()
                .filter(pid -> query.isEmpty() || promotionMatches(pid, query))
                .sorted(Comparator.<Long>comparingLong(pid -> activity.getOrDefault(pid, 0L)).reversed())
                .map(pid -> {
                    var row=withGameScoreChangeTime(promotionRow(state,pid,teamChildren),activity.getOrDefault(pid,0L));
                    if(baseShareSupported && isBaseShareTarget(state,actor,pid))row.put("baseShareSupported",true);
                    return row;
                })
                .toList();
        return Map.of("clubPromotionLevelItemList", rows, "clubTeamListInfoList", rows,
                "showList", promotionColumns(state.settings().get(PROMOTION_COLUMNS_SETTING),
                        DEFAULT_PROMOTION_COLUMNS, ALLOWED_PROMOTION_COLUMNS),
                "showListSecond", promotionColumns(state.settings().get(PROMOTION_SECOND_COLUMNS_SETTING),
                        DEFAULT_PROMOTION_SECOND_COLUMNS, ALLOWED_PROMOTION_SECOND_COLUMNS),
                "dateType", List.of(0, 1, 2, 3));
    }

    private boolean promotionMatches(long pid, String query) {
        if (Long.toString(pid).equals(query)) return true;
        Map<String, Object> player = profile(pid);
        return query.equals(String.valueOf(player.getOrDefault("pid", "")))
                || String.valueOf(player.getOrDefault("name", "")).contains(query);
    }

    private Map<String, Object> promotionRow(JdbcClubService.State state, long pid, Map<Long,List<Long>> teamChildren) {
        JdbcClubService.MemberExtraState extra = extra(state, pid);
        Map<String, Object> profile = profile(pid);
        Map<String, Object> row = new LinkedHashMap<>(profile);
        row.put("playerName", profile.getOrDefault("name", ""));
        row.put("remarkName", Objects.requireNonNullElse(extra.remarkName(), ""));
        // Keep the historical list-display contract while exposing the two
        // independent values to new clients.
        if (extra.remarkName() != null && !extra.remarkName().isBlank()) row.put("name", extra.remarkName());
        row.put("promotion", extra.promotionManager() || extra.upPlayerId() > 0);
        row.put("number", state.members().keySet().stream().filter(member -> extra(state, member).upPlayerId() == pid).count());
        row.put("setCount", state.records().stream().filter(record -> record.scores().containsKey(pid)).count());
        row.put("winner", state.records().stream().filter(record -> {
            long score = record.scores().getOrDefault(pid, 0L);
            long roomMax = record.scores().values().stream().mapToLong(Long::longValue).max().orElse(0L);
            // A room may have several positive players; only the room-high score is a big winner.
            // Equal positive maxima are co-winners, matching the settled score record's only
            // authoritative information instead of inventing a tie-break rule.
            return score > 0 && score == roomMax;
        }).count());
        long shareType = setting(state, "promotionShareType." + pid, 0);
        BigDecimal shareValue = decimal(state.settings().get("promotionShareValue." + pid));
        row.put("shareType", shareType);
        row.put("shareValue", shareValue);
        row.put("shareFixedValue", shareValue);
        BigDecimal balance = memberClubCent(state, pid);
        row.put("clubCent", balance);
        teamClubCent(state,pid,teamChildren).ifPresent(total->row.put("sumClubCent",total));
        row.put("level", extra.promotionManager() ? 1 : 0);
        row.put("myisminister", ministerCode(state.members().get(pid)));
        row.put("personalClubCentWarning", decimal(extra.warningPoint()));
        if (state.settings().containsKey("promotionWarning." + pid)) {
            row.put("clubCentWarning", decimal(state.settings().get("promotionWarning." + pid)));
        }
        for(String warningKey:List.of("personalWarningStatus","teamWarningStatus","teamWarning")) {
            Object saved=state.settings().get(warningKey+"."+pid);
            if(saved!=null)row.put(warningKey,saved);
        }
        row.put("warnStatus", decimal(extra.warningPoint()).signum() == 0 ? 0 : 1);
        row.put("alivePoint", extra.eliminatePoint());
        row.put("alivePointStatus", extra.eliminatePoint() == 0 ? 0 : 1);
        row.put("eliminatePoint", extra.eliminatePoint());
        row.put("clubSign", state.id());
        row.put("createId", ownerId(state));
        return row;
    }

    /** 2.22 队长页面：返回目标队长本人及其直属下级，响应必须保持为数组。 */
    private List<Map<String, Object>> subordinateList(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        long requestedPid = number(payload, "pid", actor);
        long parentPid = state.members().containsKey(requestedPid) ? requestedPid : state.members().keySet().stream()
                .filter(memberPid -> Objects.equals(String.valueOf(profile(memberPid).get("pid")), Long.toString(requestedPid)))
                .findFirst().orElse(0L);
        if (parentPid <= 0) throw new IllegalArgumentException("subordinate parent not found");
        if (parentPid != actor) requireManager(state, actor);

        String query = text(payload, "query", "").trim();
        List<Map<String, Object>> rows = selfFirst(state.members().keySet(), actor).stream()
                .filter(pid -> pid == parentPid || extra(state, pid).upPlayerId() == parentPid)
                .map(pid -> {
                    Map<String, Object> row = new LinkedHashMap<>(profile(pid));
                    row.put("accountId", pid);
                    row.put("curActiveValue", extra(state, pid).eliminatePoint());
                    return row;
                })
                .filter(row -> query.isBlank()
                        || String.valueOf(row.get("pid")).contains(query)
                        || String.valueOf(row.get("name")).contains(query))
                .toList();
        return page(rows, (int) number(payload, "pageNum", 1));
    }

    private Map<String, Object> createClub(long actor, String requestId, Map<String, Object> payload) {
        if (actor <= 0 || requestId == null || requestId.isBlank())
            throw new IllegalArgumentException("club creation actor and request id are required");
        if (payload.keySet().stream().anyMatch(field -> !Set.of("clubName", "name").contains(field)))
            throw new IllegalArgumentException("unsupported club creation fields");
        String name = text(payload, "clubName", text(payload, "name", "")).strip();
        if (name.isBlank()) throw new IllegalArgumentException("club name is required");
        if (payload.containsKey("clubName") && payload.containsKey("name")
                && !name.equals(text(payload, "name", "").strip()))
            throw new IllegalArgumentException("conflicting club names");
        String businessKey = key(requestId, "club.CClubCreate." + actor);
        if (businessKey.length() > 120) throw new IllegalArgumentException("club creation request id is too long");
        String fingerprint;
        try {
            byte[] command = ("action=CLUB_CREATE\nactor=" + actor + "\nclubName=" + name)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            fingerprint = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(command));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
        int[] allocation = {0};
        var created = clubs.createOnce(businessKey, fingerprint, actor, name,
                () -> 100000 + Math.floorMod(clock.millis() + actor * 31 + allocation[0]++ * 7919L, 900000),
                connection -> {
                    // Invoked only after a new idempotency claim; successful replay never reaches policy or balance.
                    ClubCreatePolicy policy = createPolicy;
                    if (policy == null) throw new IllegalStateException("club creation policy is not published");
                    long balance = billing.requireRoomCardBalance(connection, actor,
                            policy.eligibilityEnabled() ? policy.minimumRoomCardBalance() : 0);
                    if (policy.chargeEnabled() && policy.chargeRoomCardAmount() > 0) {
                        balance = billing.debit(connection, businessKey + ".billing", actor, policy.currency(),
                                policy.chargeRoomCardAmount(), "CLUB_CREATE").balanceAfter();
                    }
                    return new JdbcClubService.CreationPayment(balance, policy.policyVersion(), policy.contentHash());
                });
        Map<String, Object> result = clubDetail(created.state(), actor);
        result.put("roomCard", created.payment().roomCard());
        return result;
    }

    private Map<String, Object> createUnion(long actor, String requestId, Map<String, Object> payload) {
        long clubId = clubId(payload);
        String name = text(payload, "unionName", text(payload, "name", "")).strip();
        if (name.isBlank()) throw new IllegalArgumentException("union name is required");
        long unionSign = allocateUnionSign(actor, clubId);
        JdbcClubService.State state = clubs.update(key(requestId, "union.CUnionCreate"), clubId, current -> {
            requireMember(current, actor);
            if (ownerId(current) != actor) throw new SecurityException("club owner required");
            if (setting(current, "unionId", 0) > 0) throw new IllegalStateException("club already joined union");
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.put("unionId", unionSign);
            settings.put("unionSign", unionSign);
            settings.put("unionName", name);
            settings.put("unionOwnerId", actor);
            settings.put("unionOwnerClubId", clubId);
            settings.put("unionJoin", number(payload, "join", 0));
            settings.put("unionQuit", number(payload, "quit", 0));
            long unionTotalScore = payload.containsKey("unionTotalScore")
                    ? UnionTotalScore.require(payload.get("unionTotalScore")) : NEW_UNION_TOTAL_SCORE;
            long outSports = number(payload, "outSports", 0);
            if (outSports > unionTotalScore) throw new IllegalArgumentException("联盟淘汰值不能大于联盟总分");
            settings.put("unionTotalScore", unionTotalScore);
            settings.put("unionMatchRate", number(payload, "matchRate", 0));
            settings.put("unionOutSports", outSports);
            settings.put("unionPrizeType", number(payload, "prizeType", 2));
            settings.put("unionRanking", number(payload, "ranking", 0));
            settings.put("unionValue", number(payload, "value", 0));
            settings.put("unionState", 0);
            // 升级联盟只切换展示域，原亲友圈模板必须留在服务端。
            // 记录升级瞬间的最大序号，联盟只读取之后创建的独立模板。
            int boundary = current.templates().stream()
                    .mapToInt(JdbcClubService.TemplateState::index).max().orElse(0);
            settings.put("unionTemplateStartIndex", boundary);
            current.templates().forEach(template -> settings.putIfAbsent(
                    templateScopeKey(template.index()), "CLUB"));
            settings.put("unionMembers", List.of(unionMemberRow(current, actor, 3)));
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(),
                    current.ledger(), settings, current.applications(), current.memberExtras(),
                    current.groupings(), current.roomBans(), current.viewedRooms());
        });
        return unionInfo(state);
    }

    private Map<String, Object> unionConfig(long actor, Map<String, Object> payload) {
        return unionInfo(requireMember(clubId(payload), actor));
    }

    private Map<String, Object> setUnionConfig(long actor, String requestId, Map<String, Object> payload) {
        long unionTotalScore = UnionTotalScore.require(payload.get("unionTotalScore"));
        long outSports = number(payload, "outSports", 0);
        if (outSports > unionTotalScore) throw new IllegalArgumentException("联盟淘汰值不能大于联盟总分");
        JdbcClubService.State state = clubs.update(key(requestId, "union.CUnionSetConfig"), clubId(payload), current -> {
            requireManager(current, actor);
            BigDecimal allocated = reservedClubCent(current,ownerId(current));
            if (allocated.compareTo(BigDecimal.valueOf(unionTotalScore)) > 0) {
                throw new IllegalArgumentException("联盟总分不能低于已分配积分");
            }
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.put("unionName", text(payload, "name", text(settings, "unionName", "")));
            settings.put("unionJoin", number(payload, "join", setting(current, "unionJoin", 0)));
            settings.put("unionQuit", number(payload, "quit", setting(current, "unionQuit", 0)));
            settings.put("unionTotalScore", unionTotalScore);
            settings.put("unionMatchRate", number(payload, "matchRate", setting(current, "unionMatchRate", 0)));
            settings.put("unionOutSports", outSports);
            settings.put("unionPrizeType", number(payload, "prizeType", setting(current, "unionPrizeType", 2)));
            settings.put("unionRanking", number(payload, "ranking", setting(current, "unionRanking", 0)));
            settings.put("unionValue", number(payload, "value", setting(current, "unionValue", 0)));
            settings.put("unionState", number(payload, "state", setting(current, "unionState", 0)));
            settings.put("unionJoinClubSameUnion", number(payload, "joinClubSameUnion", setting(current, "unionJoinClubSameUnion", 0)));
            settings.put("unionTableNum", number(payload, "tableNum", setting(current, "unionTableNum", 0)));
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(), current.templates(),
                    current.tables(), current.invites(), current.records(), current.ledger(), settings,
                    current.applications(), current.memberExtras(), current.groupings(), current.roomBans(), current.viewedRooms());
        });
        return unionInfo(state);
    }

    private Map<String, Object> changeUnionDiamondsAttention(long actor, String requestId, Map<String, Object> payload) {
        long minister = nonNegativeLong(payload, "unionDiamondsAttentionMinister", 500);
        long all = nonNegativeLong(payload, "unionDiamondsAttentionAll", 200);
        JdbcClubService.State state = clubs.update(key(requestId, "union.CUnionChangeDimondsAttention"), clubId(payload), current -> {
            requireManager(current, actor);
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.put("unionDiamondsAttentionMinister", minister);
            settings.put("unionDiamondsAttentionAll", all);
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(), current.templates(),
                    current.tables(), current.invites(), current.records(), current.ledger(), settings,
                    current.applications(), current.memberExtras(), current.groupings(), current.roomBans(), current.viewedRooms());
        });
        return unionInfo(state);
    }

    private List<Map<String, Object>> unionMemberExamineList(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        requireManager(state, actor);
        int type = (int) number(payload, "type", 0);
        String applicationType = switch (type) { case 0 -> "JOIN"; case 1 -> "EXIT"; case 2 -> "QUIT"; case 3 -> "REMATCH"; default -> throw new IllegalArgumentException("unsupported examine type"); };
        return state.applications().stream().filter(app -> applicationType.equals(app.type()) && "PENDING".equals(app.status()))
                .map(app -> {
                    Map<String, Object> row = new LinkedHashMap<>(profile(app.playerId()));
                    row.put("createId", app.playerId()); row.put("clubId", state.id()); row.put("clubSign", state.id());
                    row.put("clubName", state.name()); row.put("number", state.members().size());
                    row.put("clubCent", decimal(extra(state, app.playerId()).clubCent())); return row;
                }).toList();
    }

    private Map<String, Object> unionMemberExamineOperate(long actor, String requestId, Map<String, Object> payload) {
        int type = (int) number(payload, "type", 0);
        String applicationType = switch (type) { case 0 -> "JOIN"; case 1 -> "EXIT"; case 2 -> "QUIT"; case 3 -> "REMATCH"; default -> throw new IllegalArgumentException("unsupported examine type"); };
        long pid = number(payload, "opPid", 0); boolean approved = number(payload, "operate", 1) == 0;
        JdbcClubService.StateEditor edit = current -> {
            requireManager(current, actor);
            boolean found = current.applications().stream().anyMatch(app -> app.playerId() == pid && applicationType.equals(app.type()) && "PENDING".equals(app.status()));
            if (!found) throw new IllegalArgumentException("pending union application missing");
            List<JdbcClubService.ApplicationState> applications = current.applications().stream().map(app ->
                    app.playerId() == pid && applicationType.equals(app.type()) && "PENDING".equals(app.status())
                            ? new JdbcClubService.ApplicationState(app.playerId(), app.type(), approved ? "APPROVED" : "REJECTED", app.createdAt()) : app).toList();
            Map<Long, String> members = new LinkedHashMap<>(current.members());
            Map<Long, JdbcClubService.MemberExtraState> extras = new LinkedHashMap<>(current.memberExtras());
            if (approved && "JOIN".equals(applicationType)) {
                members.putIfAbsent(pid, "MEMBER");
                extras.putIfAbsent(pid, new JdbcClubService.MemberExtraState("", false, 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0));
            } else if (approved && ("EXIT".equals(applicationType) || "QUIT".equals(applicationType))) {
                if (pid == ownerId(current)) throw new IllegalArgumentException("owner cannot leave through member examine");
                JdbcClubService.MemberExtraState balance = extra(current, pid);
                if (decimal(balance.clubCent()).signum() != 0 || decimal(balance.caseClubCent()).signum() != 0) {
                    throw new IllegalArgumentException("member club cent and club box cent must both be zero before exit approval");
                }
                members.remove(pid); extras.remove(pid);
            }
            return JdbcClubService.copy(current, current.name(), current.status(), Map.copyOf(members), current.templates(), current.tables(),
                    current.invites(), current.records(), current.ledger(), current.settings(), applications,
                    Map.copyOf(extras), current.groupings(), current.roomBans(), current.viewedRooms());
        };
        ClubMemberLifecycle.Kind kind = !approved ? null : switch (applicationType) {
            case "JOIN" -> ClubMemberLifecycle.Kind.JOIN_APPROVED;
            case "EXIT", "QUIT" -> ClubMemberLifecycle.Kind.EXIT_APPROVED;
            default -> null;
        };
        String actionKey = key(requestId, "union.CUnionMemberExamineOperate");
        long clubId = clubId(payload);
        JdbcClubService.State state = kind == null ? clubs.update(actionKey, clubId, edit)
                : clubs.updateMembership(actionKey, clubId, kind, pid, actor, edit);
        return Map.of("saved", true, "clubId", state.id(), "pid", pid, "approved", approved);
    }

    private Map<String, Object> changeUnionSkin(long actor, String requestId, Map<String, Object> payload) {
        long clubId = clubId(payload);
        long requestedUnionId = number(payload, "unionId", 0);
        int skinTable = Math.toIntExact(number(payload, "skinTable", -1));
        int skinBackColor = Math.toIntExact(number(payload, "skinBackColor", -1));
        if (requestedUnionId <= 0) throw new IllegalArgumentException("unionId is required");
        if (skinTable < 0 || skinTable > 3 || skinBackColor < 0 || skinBackColor > 3) {
            throw new IllegalArgumentException("union skin preset must be between 0 and 3");
        }
        JdbcClubService.State state = clubs.update(key(requestId, "union.CUnionChangeSkin"), clubId, current -> {
            requireMember(current, actor);
            long unionId = setting(current, "unionId", 0);
            long ownerClubId = setting(current, "unionOwnerClubId", current.id());
            long unionOwnerId = setting(current, "unionOwnerId", ownerId(current));
            if (unionId != requestedUnionId || ownerClubId != current.id() || unionOwnerId != actor) {
                throw new SecurityException("union owner required");
            }
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.put("skinTable", skinTable);
            settings.put("skinBackColor", skinBackColor);
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(), current.templates(),
                    current.tables(), current.invites(), current.records(), current.ledger(), settings,
                    current.applications(), current.memberExtras(), current.groupings(), current.roomBans(), current.viewedRooms());
        });
        return Map.of("unionId", requestedUnionId, "clubId", clubId,
                "skinTable", setting(state, "skinTable", skinTable),
                "skinBackColor", setting(state, "skinBackColor", skinBackColor));
    }

    private Map<String, Object> updateUnionActivityShare(long actor, String requestId, Map<String, Object> payload) {
        long unionId = unionActivityInteger(payload, "unionId");
        long clubId = unionActivityInteger(payload, "clubId");
        long targetClubId = unionActivityInteger(payload, "opClubId");
        long targetOwner = unionActivityInteger(payload, "opPid");
        if (unionActivityInteger(payload, "shareType") != 0) {
            throw new IllegalArgumentException("仅支持保存百分比活跃计算值");
        }
        BigDecimal entered = unionActivityNumber(payload, "value");
        if (entered.signum() < 0 || entered.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new IllegalArgumentException("活跃计算值比例必须在 0 到 100 之间");
        }
        BigDecimal share = entered.compareTo(new BigDecimal("0.01")) < 0
                ? BigDecimal.ZERO : entered.setScale(2, RoundingMode.DOWN);
        if (targetClubId <= 0 || targetOwner <= 0) throw new IllegalArgumentException("缺少联盟成员圈主");
        JdbcClubService.State source = requireUnionActivityOwner(requireMember(clubId, actor), unionId, actor);
        requireUnionActivityMember(source, targetClubId, targetOwner);
        String scope = "union.CUnionPromotionShareInfo." + actor + "." + targetClubId;
        JdbcClubService.State saved = clubs.update(key(requestId, scope), clubId, current -> {
            requireUnionActivityOwner(current, unionId, actor);
            Map<String, Object> member = requireUnionActivityMember(current, targetClubId, targetOwner);
            if (number(member, "shareType", 0) != 0) {
                throw new IllegalArgumentException("暂不支持切换活跃计算方式");
            }
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.put(unionActivityShareKey(unionId, targetClubId, targetOwner), share);
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                    settings, current.applications(), current.memberExtras(), current.groupings(),
                    current.roomBans(), current.viewedRooms());
        });
        requireUnionActivityOwner(saved, unionId, actor);
        Map<String, Object> member = requireUnionActivityMember(saved, targetClubId, targetOwner);
        BigDecimal actualShare = unionActivityShare(saved, member, unionId, targetClubId, targetOwner);
        return Map.of("saved", true, "unionId", unionId, "clubId", clubId, "opClubId", targetClubId,
                "opPid", targetOwner, "shareType", number(member, "shareType", 0), "value", actualShare,
                "shareValue", actualShare, "shareFixedValue", decimal(member.get("shareFixedValue")));
    }

    private static String unionActivityShareKey(long unionId, long targetClubId, long targetOwner) {
        return UNION_ACTIVITY_SHARE_OVERRIDE_PREFIX + unionId + "." + targetClubId + "." + targetOwner;
    }

    private static BigDecimal unionActivityShare(JdbcClubService.State source, Map<String, Object> member,
                                                 long unionId, long targetClubId, long targetOwner) {
        Object share = source.settings().getOrDefault(unionActivityShareKey(unionId, targetClubId, targetOwner),
                member.get("shareValue"));
        return decimal(share);
    }

    private List<Map<String, Object>> unionMembers(long actor, Map<String, Object> payload) {
        long unionId = unionActivityInteger(payload, "unionId");
        JdbcClubService.State source = requireUnionActivityOwner(requireMember(clubId(payload), actor), unionId, actor);
        String query = text(payload, "query", "").strip().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> saved : copyObjectRows(source.settings().get("unionMembers"), 0)) {
            long targetClubId = number(saved, "clubId", 0);
            long targetOwner = number(saved, "createId", 0);
            if (targetClubId <= 0 || targetOwner <= 0 || number(saved, "status", 0) != 4) continue;
            JdbcClubService.State target = unionActivityTarget(source, targetClubId);
            if (!isCurrentUnionActivityMember(source, target, saved, targetOwner)) continue;
            long sign = number(saved, "clubSign", targetClubId);
            if (!query.isEmpty() && !query.equals(Long.toString(sign))
                    && !target.name().toLowerCase(Locale.ROOT).contains(query)) continue;
            Map<String, Object> row = unionMemberRow(target, targetOwner, (int) number(saved, "unionPostType", 1));
            row.put("clubSign", sign);
            if (saved.containsKey("createTime")) row.put("createTime", saved.get("createTime"));
            row.put("shareType", number(saved, "shareType", 0));
            row.put("shareValue", unionActivityShare(source, saved, unionId, targetClubId, targetOwner));
            row.put("shareFixedValue", decimal(saved.get("shareFixedValue")));
            row.put("number", target.members().size());
            for (String field : List.of("scorePoint", "sumClubCent", "zhongZhiTotalPoint", "zhongZhiEliminatePointSum")) {
                if (saved.containsKey(field)) row.put(field, saved.get(field));
            }
            result.add(row);
        }
        long page = Math.max(1, Math.min(Integer.MAX_VALUE, number(payload, "pageNum", 1)));
        return result.stream().skip((page - 1) * PAGE_SIZE).limit(PAGE_SIZE).toList();
    }

    private JdbcClubService.State requireUnionActivityOwner(JdbcClubService.State state, long unionId, long actor) {
        requireMember(state, actor);
        if (unionId <= 0 || setting(state, "unionId", 0) != unionId || unionPostType(state, actor) != 3) {
            throw new SecurityException("union owner required");
        }
        return state;
    }

    private Map<String, Object> requireUnionActivityMember(JdbcClubService.State source, long clubId, long owner) {
        Map<String, Object> row = copyObjectRows(source.settings().get("unionMembers"), 0).stream()
                .filter(item -> number(item, "clubId", 0) == clubId)
                .findFirst().orElseThrow(() -> new SecurityException("active union membership required"));
        JdbcClubService.State target = unionActivityTarget(source, clubId);
        if (!isCurrentUnionActivityMember(source, target, row, owner)) {
            throw new SecurityException("active union club owner required");
        }
        return row;
    }

    private JdbcClubService.State unionActivityTarget(JdbcClubService.State source, long clubId) {
        if (source.id() == clubId) return source;
        try { return clubs.get(clubId); }
        catch (IllegalStateException unavailable) {
            if (!"club unavailable".equals(unavailable.getMessage())) throw unavailable;
            return null;
        }
    }

    private boolean isCurrentUnionActivityMember(JdbcClubService.State source, JdbcClubService.State target,
                                                 Map<String, Object> row, long owner) {
        return target != null && owner > 0 && "ACTIVE".equals(target.status())
                && number(row, "status", 0) == 4 && number(row, "createId", 0) == owner
                && "OWNER".equals(target.members().get(owner))
                && setting(target, "unionId", 0) == setting(source, "unionId", 0)
                && setting(target, "unionOwnerClubId", 0) == source.id();
    }

    private static BigDecimal unionActivityNumber(Map<String, Object> payload, String field) {
        if (payload.get(field) instanceof Number number && Double.isFinite(number.doubleValue())) {
            try { return new BigDecimal(number.toString()); }
            catch (NumberFormatException invalid) { throw new IllegalArgumentException(field + " must be a number"); }
        }
        throw new IllegalArgumentException(field + " must be a number");
    }

    private static long unionActivityInteger(Map<String, Object> payload, String field) {
        try { return unionActivityNumber(payload, field).longValueExact(); }
        catch (ArithmeticException invalid) { throw new IllegalArgumentException(field + " must be an integer"); }
    }

    private Number joinUnion(long actor, String requestId, Map<String, Object> payload) {
        long clubId = clubId(payload);
        long unionSign = number(payload, "unionSign", number(payload, "unionId", 0));
        if (unionSign <= 0) throw new IllegalArgumentException("unionSign is required");
        JdbcClubService.State ownerClub = unionByIdentifier(unionSign)
                .orElseThrow(() -> new IllegalArgumentException("union not found"));
        long unionId = setting(ownerClub, "unionId", unionSign);
        long ownerClubId = setting(ownerClub, "unionOwnerClubId", ownerClub.id());
        if (ownerClubId == clubId) return 0;
        JdbcClubService.State applicant = requireMember(clubId, actor);
        if (ownerId(applicant) != actor) throw new SecurityException("club owner required");
        if (setting(applicant, "unionId", 0) == unionId) return 0;
        if (setting(applicant, "unionId", 0) > 0) throw new IllegalStateException("club already joined union");
        if (setting(ownerClub, "unionJoin", 0) == 0) {
            clubs.update(key(requestId, "union.CUnionJoin.audit"), ownerClubId, current -> {
                Map<String, Object> settings = new LinkedHashMap<>(current.settings());
                settings.put("unionApplications", withUnionApplication(settings.get("unionApplications"), applicant, actor));
                return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                        current.templates(), current.tables(), current.invites(), current.records(),
                        current.ledger(), settings, current.applications(), current.memberExtras(),
                        current.groupings(), current.roomBans(), current.viewedRooms());
            });
            return 1;
        }
        clubs.update(key(requestId, "union.CUnionJoin.member"), clubId, current -> {
            requireMember(current, actor);
            if (ownerId(current) != actor) throw new SecurityException("club owner required");
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            copyUnionSettings(ownerClub, settings);
            settings.put("unionMemberType", 1);
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(),
                    current.ledger(), settings, current.applications(), current.memberExtras(),
                    current.groupings(), current.roomBans(), current.viewedRooms());
        });
        clubs.update(key(requestId, "union.CUnionJoin.owner"), ownerClubId, current -> {
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.put("unionMembers", withUnionMember(settings.get("unionMembers"), applicant, actor, 1));
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(),
                    current.ledger(), settings, current.applications(), current.memberExtras(),
                    current.groupings(), current.roomBans(), current.viewedRooms());
        });
        return 0;
    }

    private Number dissolveUnion(long actor, String requestId, Map<String, Object> payload) {
        long clubId = clubId(payload);
        JdbcClubService.State ownerClub = requireMember(clubId, actor);
        long unionId = setting(ownerClub, "unionId", 0);
        long requestedUnionId = number(payload, "unionId", unionId);
        long ownerClubId = setting(ownerClub, "unionOwnerClubId", ownerClub.id());
        long unionOwnerId = setting(ownerClub, "unionOwnerId", ownerId(ownerClub));
        if (unionId <= 0 || requestedUnionId != unionId || ownerClubId != ownerClub.id() || unionOwnerId != actor) {
            throw new SecurityException("union owner required");
        }
        List<JdbcClubService.State> members = clubs.list().stream()
                .filter(state -> "ACTIVE".equals(state.status()))
                .filter(state -> setting(state, "unionId", 0) == unionId)
                .filter(state -> setting(state, "unionOwnerClubId", state.id()) == ownerClubId)
                // Clear member clubs first and the owner last. If the process is interrupted,
                // the still-present owner identity keeps a retry authoritative and recoverable.
                .sorted(Comparator.comparing(state -> state.id() == ownerClubId))
                .toList();
        for (JdbcClubService.State member : members) {
            clubs.update(key(requestId, "union.CUnionDissolve." + member.id()), member.id(), current -> {
                Map<String, Object> settings = new LinkedHashMap<>(current.settings());
                int boundary = (int) setting(current, "unionTemplateStartIndex",
                        current.templates().stream().mapToInt(JdbcClubService.TemplateState::index).max().orElse(0));
                current.templates().forEach(template -> settings.putIfAbsent(
                        templateScopeKey(template.index()), template.index() <= boundary
                                ? "CLUB" : unionTemplateScope(unionId)));
                settings.keySet().removeIf(name -> name.startsWith("union"));
                return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                        current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                        settings, current.applications(), current.memberExtras(), current.groupings(),
                        current.roomBans(), current.viewedRooms());
            });
        }
        return 0;
    }

    private List<Map<String, Object>> clubList(long actor) {
        return clubs.list().stream()
                .filter(state -> "ACTIVE".equals(state.status()) && state.members().containsKey(actor))
                .sorted((left, right) -> Long.compare(setting(right, "top." + actor, 0), setting(left, "top." + actor, 0)))
                .map(state -> clubSummary(state, actor))
                .toList();
    }

    private List<Map<String, Object>> pinClub(long actor, String requestId, Map<String, Object> payload) {
        long clubId = clubId(payload);
        clubs.update(key(requestId, "club.CClubTop"), clubId, current -> {
            requireMember(current, actor);
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.put("top." + actor, clock.millis());
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(),
                    current.ledger(), settings, current.applications(), current.memberExtras(),
                    current.groupings(), current.roomBans(), current.viewedRooms());
        });
        return clubList(actor);
    }

    private Map<String, Object> joinClubPreview(long actor, Map<String, Object> payload) {
        if (actor <= 0) throw new SecurityException("login required");
        if (!(payload.get("clubSign") instanceof String sign) || !sign.matches("[1-9][0-9]{5}")) return Map.of();
        if (!allowJoinPreview(actor)) return Map.of();

        long clubId = Long.parseLong(sign);
        // As in CClubJoin, only current active club identifiers are eligible.
        // Read one primary key; never apply, join, or grant media access here.
        JdbcClubService.State state = clubs.findById(clubId)
                .filter(found -> found.id() == clubId && "ACTIVE".equals(found.status()))
                .orElse(null);
        if (state == null || state.name() == null || state.name().isBlank()) return Map.of();

        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("clubSign", clubId);
        preview.put("clubName", state.name());
        Long owner = state.members().entrySet().stream().filter(entry -> "OWNER".equals(entry.getValue()))
                .map(Map.Entry::getKey).findFirst().orElse(null);
        if (owner != null) {
            long avatar = readableJoinPreviewAvatar(owner, actor);
            if (avatar > 0) preview.put("ownerAvatarAssetId", avatar);
        }
        return preview;
    }

    private synchronized boolean allowJoinPreview(long actor) {
        long minute = Math.floorDiv(clock.millis(), 60_000L);
        if (minute != joinPreviewMinute) {
            joinPreviewReads.clear();
            joinPreviewMinute = minute;
        }
        Integer count = joinPreviewReads.get(actor);
        if (count == null && joinPreviewReads.size() >= JOIN_PREVIEW_MAX_ACTIVE_ACTORS) return false;
        if (count != null && count >= JOIN_PREVIEW_PER_MINUTE) return false;
        joinPreviewReads.put(actor, count == null ? 1 : count + 1);
        return true;
    }

    private long readableJoinPreviewAvatar(long owner, long actor) {
        String sql = "SELECT a.id FROM player_profile p JOIN media_asset a ON a.id=p.avatar_asset_id "
                + "JOIN media_asset_access x ON x.asset_id=a.id AND x.owner_id=? "
                + "WHERE p.player_id=? AND a.kind='AVATAR' AND a.state='READY'";
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement(sql)) {
            query.setLong(1, actor);
            query.setLong(2, owner);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        } catch (SQLException failure) {
            if (missingTable(failure) || missingColumn(failure)) return 0;
            throw new IllegalStateException("club preview avatar read failed", failure);
        }
    }

    private Map<String, Object> joinClub(long actor, String requestId, Map<String, Object> payload) {
        long clubSign = number(payload, "clubSign", 0);
        JdbcClubService.State target = clubs.list().stream().filter(state -> state.id() == clubSign && "ACTIVE".equals(state.status())).findFirst().orElse(null);
        if (target == null) return Map.of("joinStatus", 1);
        if (target.members().containsKey(actor)) return Map.of("joinStatus", 32, "club", clubSummary(target, actor));
        JdbcClubService.State changed = clubs.updateMembership(key(requestId, "club.CClubJoin"), target.id(),
                ClubMemberLifecycle.Kind.JOIN_SELF, actor, actor, current -> {
            if (current.members().containsKey(actor)) return current;
            Map<Long, String> members = new LinkedHashMap<>(current.members());
            members.put(actor, "MEMBER");
            return JdbcClubService.copy(current, current.name(), current.status(), members, current.templates(),
                    current.tables(), current.invites(), current.records(), current.ledger(), current.settings(),
                    current.applications(), current.memberExtras(), current.groupings(), current.roomBans(), current.viewedRooms());
        });
        return Map.of("joinStatus", 0, "club", clubSummary(changed, actor));
    }

    private Map<String, Object> findPlayer(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        String displayId = text(payload, "pid", "").trim();
        long accountId = accountIdByDisplayId(displayId);
        return Map.of("player", profile(accountId), "state", state.members().containsKey(accountId) ? 1 : 0);
    }

    private Map<String, Object> invitePlayer(long actor, String requestId, Map<String, Object> payload) {
        long clubId = clubId(payload);
        String displayId = text(payload, "pid", "").trim();
        long pid = accountIdByDisplayId(displayId);
        JdbcClubService.State state = clubs.addPromotionInvitedMember(
                key(requestId, "club.CClubFindPIDAdd"), clubId, actor, pid);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("playerId", displayId);
        result.put("accountId", pid);
        result.put("joined", 1);
        result.put("upPlayerId", actor);
        result.put("member", memberRow(state, pid));
        return result;
    }

    /** UI 使用公开玩家 ID；俱乐部成员关系必须保存不可变的内部账号 ID。 */
    private long accountIdByDisplayId(String displayId) {
        if (displayId == null || !displayId.matches("[1-9]\\d*")) {
            throw new IllegalArgumentException("player display ID is required");
        }
        String sql = "SELECT account_id FROM aoo_account_identity "
                + "WHERE identity_type='DISPLAY_ID' AND normalized_value=? AND status='ACTIVE'";
        try (Connection connection = source.getConnection()) {
            try (PreparedStatement query = connection.prepareStatement(sql)) {
                query.setString(1, displayId);
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next()) {
                        long accountId = rows.getLong(1);
                        if (rows.next()) throw new IllegalStateException("duplicate active player display ID");
                        return accountId;
                    }
                }
            }
            // 迁移前的账号可能没有 DISPLAY_ID 身份行；只允许回退到真实存在的账号，禁止创建虚构成员。
            try (PreparedStatement query = connection.prepareStatement("SELECT account_id FROM aoo_account WHERE account_id=?")) {
                query.setLong(1, Long.parseLong(displayId));
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next()) return rows.getLong(1);
                }
            }
            throw new IllegalArgumentException("player display ID not found");
        } catch (SQLException failure) {
            throw new IllegalStateException("player display ID lookup failed", failure);
        }
    }

    private List<Map<String, Object>> members(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        int page = Math.max(1, (int) number(payload, "pageNum", 1));
        String query = text(payload, "query", "").trim();
        boolean losePoint = number(payload, "losePoint", 0) != 0;
        boolean onlineOnly = number(payload, "type", 0) == 1;
        Set<Long> onlineMembers = onlineMemberIds(state.id());
        Collection<Long> visibleMembers = visibleMembers(state, actor);
        Map<Long, Long> activity = gameScoreChangeTimes(state);
        List<Map<String, Object>> rows = selfFirst(visibleMembers, actor).stream()
                .map(pid -> withGameScoreChangeTime(memberRow(state, pid), activity.getOrDefault(pid, 0L)))
                .filter(row -> !onlineOnly || onlineMembers.contains(((Number) row.get("pid")).longValue()))
                .filter(row -> !losePoint || decimal(extra(state, ((Number) row.get("pid")).longValue()).clubCent()).signum() < 0)
                .sorted(Comparator.<Map<String, Object>>comparingLong(row -> ((Number) row.get("lastGameScoreChangeAt")).longValue()).reversed()
                        .thenComparingInt(row -> ((Number) row.get("pid")).longValue() == actor ? 0 : 1)
                        .thenComparingInt(this::memberRoleRank))
                .toList();
        if (!query.isBlank()) {
            rows = rows.stream().filter(row -> {
                long pid = ((Number) row.get("pid")).longValue();
                Map<?, ?> player = (Map<?, ?>) row.get("shortPlayer");
                String name = String.valueOf(player.get("name"));
                String displayId = String.valueOf(player.containsKey("displayId") ? player.get("displayId") : "");
                return Long.toString(pid).contains(query) || displayId.contains(query)
                        || name.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT));
            }).toList();
        }
        int from = Math.min(rows.size(), (page - 1) * PAGE_SIZE);
        int to = Math.min(rows.size(), from + PAGE_SIZE);
        LOG.log(System.Logger.Level.INFO, "[ClubMembers] list clubId={0} actor={1} page={2} onlineOnly={3} queryPresent={4} total={5} returned={6}",
                state.id(), actor, page, onlineOnly, !query.isBlank(), rows.size(), to - from);
        return rows.subList(from, to);
    }

    // State ledger is persisted by the same transaction as the balance. No client
    // timestamp, sign-in, transfer, management adjustment or fee advances this order.
    private static Map<Long, Long> gameScoreChangeTimes(JdbcClubService.State state) {
        Map<Long, Long> timestamps = new LinkedHashMap<>();
        String keyPrefix = "club-match:" + state.id() + ":";
        String roundPrefix = "club-round:" + state.id() + ":";
        for (JdbcClubService.LedgerState entry : state.ledger()) {
            if (!"MATCH_SCORE".equals(entry.reason()) || entry.amount() == null || entry.amount().signum() == 0
                    || entry.createdAt() == null || entry.businessKey() == null
                    || !(entry.businessKey().startsWith(keyPrefix) || entry.businessKey().startsWith(roundPrefix))
                    || !entry.businessKey().endsWith(":score:" + entry.playerId())) continue;
            timestamps.merge(entry.playerId(), entry.createdAt().toEpochMilli(), Math::max);
        }
        return timestamps;
    }

    private static Map<String, Object> withGameScoreChangeTime(Map<String, Object> row, long millis) {
        row.put("lastGameScoreChangeAt", millis);
        return row;
    }

    private int memberRoleRank(Map<String, Object> row) {
        int minister = ((Number) row.getOrDefault("minister", 0)).intValue();
        if (minister == 2) return 0;
        if (minister > 0) return 1;
        return Boolean.TRUE.equals(row.get("isPromotionManage")) ? 2 : 3;
    }

    private Set<Long> onlineMemberIds(long clubId) {
        Set<Long> result = new LinkedHashSet<>();
        String sql = "SELECT DISTINCT m.player_id FROM aoo_club_member m "
                + "JOIN aoo_account_session s ON s.account_id=m.player_id "
                + "JOIN aoo_account a ON a.account_id=s.account_id "
                + "WHERE m.club_id=? AND m.member_status='ACTIVE' AND s.revoked_at IS NULL "
                + "AND s.access_expires_at>CURRENT_TIMESTAMP AND s.auth_generation=a.auth_generation";
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement(sql)) {
            query.setLong(1, clubId);
            try (ResultSet rows = query.executeQuery()) { while (rows.next()) result.add(rows.getLong(1)); }
            LOG.log(System.Logger.Level.INFO, "[ClubMembers] online-count clubId={0} count={1}", clubId, result.size());
            return result;
        } catch (SQLException failure) {
            if (missingTable(failure) || missingColumn(failure)) return Set.of();
            throw new IllegalStateException("club online member query failed", failure);
        }
    }

    private Object onlineCount(Map<String, Object> payload) {
        return onlineMemberIds(clubId(payload)).size();
    }

    private Map<String, Object> changeSetting(long actor, String requestId, Map<String, Object> payload, String name, long value) {
        JdbcClubService.State state = clubs.update(key(requestId, "club.setting." + name), clubId(payload), current -> {
            requireManager(current, actor);
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.put(name, value);
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                    settings, current.applications(), current.memberExtras(), current.groupings(),
                    current.roomBans(), current.viewedRooms());
        });
        return clubDetail(state, actor);
    }


    private Map<String, Object> changePlayerStatus(long actor, String requestId, Map<String, Object> payload) {
        long clubId = clubId(payload);
        int status = (int) number(payload, "status", 0);
        // 0x40 是当前认证成员主动退出；禁止使用展示 ID 或请求中的其他成员 ID 决定权限主体。
        long pid = status == 0x40 ? actor : number(payload, "pid", 0);
        if (pid <= 0) throw new IllegalArgumentException("pid is required");
        if (status == 8) return clubDetail(clubs.kick(key(requestId, "club.CClubChangePlayerStatus.kick"), clubId, actor, pid), actor);
        if (status != 0x40) throw new IllegalArgumentException("unsupported member status action");
        JdbcClubService.State state = clubs.updateMembership(key(requestId, "club.CClubChangePlayerStatus." + status), clubId,
                ClubMemberLifecycle.Kind.EXIT_SELF, pid, actor, current -> {
            requireMember(current, actor);
            if ("OWNER".equals(current.members().get(pid))) throw new SecurityException("owner cannot leave through member status");
            Map<Long, String> members = new LinkedHashMap<>(current.members());
            members.remove(pid);
            return JdbcClubService.copy(current, current.name(), current.status(), members, current.templates(),
                    current.tables(), current.invites(), current.records(), current.ledger(), current.settings(),
                    current.applications(), current.memberExtras(), current.groupings(), current.roomBans(), current.viewedRooms());
        });
        return clubDetail(state, actor);
    }

    private Map<String, Object> kickGate(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        long pid = number(payload, "pid", 0);
        JdbcClubService.MemberExtraState extra = extra(state, pid);
        boolean hasPoint = decimal(extra.clubCent()).signum() != 0 || decimal(extra.caseClubCent()).signum() != 0;
        return Map.of("type", hasPoint ? 1 : 0, "clubCent", decimal(extra.clubCent()), "caseClubCent", decimal(extra.caseClubCent()));
    }

    private Map<String, Object> setMinister(long actor, String requestId, Map<String, Object> payload,
            Consumer<ClubRoleChange> roleChanges) {
        int minister = (int) number(payload, "minister", 0);
        if (minister != 0 && minister != 1) throw new IllegalArgumentException("unsupported club administrator role");
        String role = minister == 1 ? "ADMIN" : "MEMBER";
        long targetAccountId = number(payload, "pid", 0);
        var write = clubs.setRoleWithChange(key(requestId, "club.CClubSetMinister"), clubId(payload), actor, targetAccountId, role);
        if (write.changed()) {
            notifyClubRoleChange(roleChanges, new ClubRoleChange(write.state().id(), targetAccountId, ClubRoleKind.ADMINISTRATOR));
        }
        return clubDetail(write.state(), actor);
    }

    private Map<String, Object> setPromotionManager(long actor, String requestId, Map<String, Object> payload) {
        long pid = number(payload, "pid", 0);
        boolean enabled = number(payload, "minister", 0) != 0;
        JdbcClubService.State state = updateExtra(actor, requestId, "club.CClubSetPromotionMinister", payload, pid,
                old -> new JdbcClubService.MemberExtraState(old.remarkName(), enabled, old.upPlayerId(),
                        decimal(old.clubCent()), decimal(old.caseClubCent()), decimal(old.warningPoint()), old.eliminatePoint()));
        return clubDetail(state, actor);
    }

    private Map<String, Object> changeRemark(long actor, String requestId, Map<String, Object> payload) {
        long pid = number(payload, "remarkID", number(payload, "pid", 0));
        String remark = text(payload, "remarkName", "");
        JdbcClubService.State state = updateExtra(actor, requestId, "club.CClubChangePlayerRemarkName", payload, pid,
                old -> new JdbcClubService.MemberExtraState(remark, old.promotionManager(), old.upPlayerId(),
                        decimal(old.clubCent()), decimal(old.caseClubCent()), decimal(old.warningPoint()), old.eliminatePoint()));
        return memberRow(state, pid);
    }

    private Map<String, Object> getPromotionParent(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        long pid = number(payload, "pid", 0);
        long up = extra(state, pid).upPlayerId();
        return Map.of("player", up > 0 ? profile(up) : Map.of());
    }

    private Map<String, Object> changePromotionParent(long actor, String requestId, Map<String, Object> payload) {
        long pid = number(payload, "pid", 0);
        long up = number(payload, "upLevelId", number(payload, "partnerPid", 0));
        JdbcClubService.State state = updateExtra(actor, requestId, "club.CClubChangePromotionBelong", payload, pid,
                old -> new JdbcClubService.MemberExtraState(old.remarkName(), old.promotionManager(), up,
                        decimal(old.clubCent()), decimal(old.caseClubCent()), decimal(old.warningPoint()), old.eliminatePoint()));
        return memberRow(state, pid);
    }

    private JdbcClubService.State updateExtra(long actor, String requestId, String action, Map<String, Object> payload,
            long pid, java.util.function.Function<JdbcClubService.MemberExtraState, JdbcClubService.MemberExtraState> change) {
        if (pid <= 0) throw new IllegalArgumentException("pid is required");
        return clubs.update(key(requestId, action), clubId(payload), current -> {
            requireManager(current, actor);
            if (!current.members().containsKey(pid)) throw new IllegalArgumentException("club member missing");
            Map<Long, JdbcClubService.MemberExtraState> extras = new LinkedHashMap<>(current.memberExtras());
            extras.put(pid, change.apply(extra(current, pid)));
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                    current.settings(), current.applications(), extras, current.groupings(),
                    current.roomBans(), current.viewedRooms());
        });
    }

    private List<Map<String, Object>> roomList(long actor, Map<String, Object> payload) {
        JdbcClubService.State memberClub = requireMember(clubId(payload), actor);
        long unionId = number(payload, "unionId", 0);
        final JdbcClubService.State state;
        if (unionId > 0) {
            long expectedUnionId = setting(memberClub, "unionId", 0);
            if (expectedUnionId != unionId) throw new SecurityException("active union membership required");
            state = unionByIdentifier(unionId).orElseThrow(() -> new IllegalStateException("union not found"));
        } else state = memberClub;
        List<Map<String, Object>> projected = queryHallClubRooms(state.id());
        if (unionId <= 0) {
            List<JdbcClubService.TemplateState> templates = clubTemplates(state);
            Set<String> templateIds = new HashSet<>(templates.stream()
                    .map(JdbcClubService.TemplateState::id).toList());
            Set<Integer> templateIndexes = new HashSet<>(templates.stream()
                    .map(JdbcClubService.TemplateState::index).toList());
            if (projected.isEmpty()) {
                return state.tables().stream().filter(table -> templateIds.contains(table.templateId()))
                        .filter(table -> visibleProjectedDesk(table.status()))
                        .map(table -> tableRow(state, table)).toList();
            }
            return projected.stream().filter(room -> {
                String templateCode = text(room, "templateCode", text(room, "clubTemplateCode", ""));
                int templateIndex = (int) number(room, "tagId",
                        number(room, "configId", number(room, "gameIndex", 0)));
                return templateIds.contains(templateCode) || templateIndexes.contains(templateIndex);
            }).map(room -> projectHallDeskColor(room, templates)).toList();
        }
        List<JdbcClubService.TemplateState> templates = unionTemplates(state);
        Set<String> templateIds = new HashSet<>(templates.stream().map(JdbcClubService.TemplateState::id).toList());
        Set<Integer> templateIndexes = new HashSet<>(templates.stream().map(JdbcClubService.TemplateState::index).toList());
        if (projected.isEmpty()) {
            return limitUnionRooms(state, state.tables().stream().filter(table -> templateIds.contains(table.templateId()))
                    .filter(table -> visibleProjectedDesk(table.status()))
                    .map(table -> tableRow(state, table)).toList());
        }
        return limitUnionRooms(state, projected.stream().filter(room -> {
            String templateCode = text(room, "templateCode", text(room, "clubTemplateCode", ""));
            int templateIndex = (int) number(room, "tagId", number(room, "configId", number(room, "gameIndex", 0)));
            return templateIds.contains(templateCode) || templateIndexes.contains(templateIndex);
        }).map(room -> projectHallDeskColor(room, templates)).toList());
    }

    private Map<String, Object> projectHallDeskColor(Map<String, Object> room, List<JdbcClubService.TemplateState> templates) {
        String templateCode = text(room, "templateCode", text(room, "clubTemplateCode", ""));
        if (!templateCode.isBlank()) {
            templates.stream().filter(template -> template.id().equals(templateCode)).findFirst()
                    .ifPresent(template -> putTemplateDeskColor(room, template));
        }
        return room;
    }

    private void putTemplateDeskColor(Map<String, Object> row, JdbcClubService.TemplateState template) {
        // Club presentation metadata belongs to the persisted template, not the
        // instantiated room's gameplay configuration or another same-game desk.
        int deskColor = ruleNumber(template.rules(), "deskColor", -1);
        if (deskColor >= 0 && deskColor <= 3) row.put("deskColor", deskColor);
    }

    private List<Map<String, Object>> limitUnionRooms(JdbcClubService.State state, List<Map<String, Object>> rooms) {
        long limit = setting(state, "unionTableNum", 0);
        if (limit <= 0) return rooms;
        return rooms.stream().limit(limit).toList();
    }

    private Map<String, Object> roomDetail(long actor, Map<String, Object> payload) {
        List<Map<String, Object>> rooms = roomList(actor, payload);
        String key = String.valueOf(payload.getOrDefault("roomKey", ""));
        Map<String, Object> room = rooms.stream()
                .filter(item -> key.equals(String.valueOf(item.get("roomKey"))))
                .findFirst().orElse(null);
        if (room == null) {
            // In 2.2.2 an occupied room and its reusable empty template coexist.
            // The active-room projection therefore must not make the template's
            // detail request disappear merely because at least one real room exists.
            List<Map<String, Object>> templates = number(payload, "unionId", 0) > 0
                    ? unionQuickRoomConfigs(actor, payload) : quickRoomConfigs(actor, payload);
            room = templates.stream().filter(item -> key.equals(String.valueOf(item.get("roomKey")))
                            || key.equals(String.valueOf(item.get("configId")))
                            || key.equals(String.valueOf(item.get("gameIndex")))
                            || key.equals(String.valueOf(item.get("tagId"))))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("room not found"));
        }
        JdbcClubService.State memberClub = requireMember(clubId(payload), actor);
        Map<String, Object> detail = new LinkedHashMap<>(room);
        Object rules = room.get("rules");
        if (rules instanceof String encoded) {
            try { rules = json.readValue(encoded, Map.class); }
            catch (Exception ignored) { rules = Map.of(); }
        }
        if (!(rules instanceof Map<?, ?>)) rules = room.getOrDefault("roomCfg", room.getOrDefault("bRoomConfigure", Map.of()));
        detail.put("clubId", memberClub.id());
        detail.put("unionId", number(payload, "unionId", 0));
        detail.put("name", memberClub.name());
        detail.put("roomID", numberValue(room.getOrDefault("roomId", 0)));
        detail.put("roomKey", room.getOrDefault("roomKey", key));
        detail.put("roomCfg", rules);
        detail.putIfAbsent("posList", List.of());
        detail.put("isManage", setting(memberClub, "minister", 0) > 0 || ownerId(memberClub) == actor ? 1 : 0);
        return detail;
    }

    private Map<String, Object> findRoom(long actor, Map<String, Object> payload) {
        String query = text(payload, "query", text(payload, "room", "")).strip();
        if (query.isBlank()) throw new IllegalArgumentException("room id or remark is required");
        String folded = query.toLowerCase(Locale.ROOT);
        return roomList(actor, payload).stream()
                .filter(this::joinableRoom)
                .filter(room -> query.equals(String.valueOf(room.getOrDefault("roomId", "")))
                        || query.equals(String.valueOf(room.getOrDefault("roomKey", "")))
                        || List.of("roomName", "name", "remark", "remarkName").stream()
                                .map(name -> Objects.toString(room.get(name), "").strip().toLowerCase(Locale.ROOT))
                                .anyMatch(value -> !value.isBlank() && value.contains(folded)))
                .findFirst().map(LinkedHashMap::new).orElseGet(LinkedHashMap::new);
    }

    private boolean joinableRoom(Map<String, Object> room) {
        long roomId = number(room, "roomId", number(room, "roomID", 0));
        if (roomId <= 0 || truthy(room.get("hidden")) || truthy(room.get("isHidden"))
                || truthy(room.get("isHide")) || truthy(room.get("isClose"))) return false;
        String state = text(room, "state", text(room, "status", "OPEN")).strip().toUpperCase(Locale.ROOT);
        if (!state.isEmpty() && !"OPEN".equals(state) && !"WAITING".equals(state)) return false;
        int max = (int) number(room, "maxPlayers", number(room, "playerNum", number(room, "size", 0)));
        Object positions = room.get("posList");
        int occupied = positions instanceof Collection<?> values ? values.size()
                : (int) number(room, "playerCount", number(room, "playingCount", 0));
        return max <= 0 || occupied < max;
    }

    private boolean truthy(Object value) {
        if (value instanceof Boolean bool) return bool;
        if (value instanceof Number number) return number.intValue() != 0;
        return "true".equalsIgnoreCase(Objects.toString(value, "")) || "1".equals(Objects.toString(value, ""));
    }

    private List<Map<String, Object>> quickRoomConfigs(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        return quickRoomConfigs(state);
    }

    private List<Map<String, Object>> unionQuickRoomConfigs(long actor, Map<String, Object> payload) {
        JdbcClubService.State memberClub = requireMember(clubId(payload), actor);
        long expectedUnionId = setting(memberClub, "unionId", 0);
        long requestedUnionId = number(payload, "unionId", 0);
        if (expectedUnionId <= 0 || requestedUnionId != expectedUnionId) {
            throw new SecurityException("active union membership required");
        }
        JdbcClubService.State ownerClub = unionByIdentifier(requestedUnionId)
                .orElseThrow(() -> new IllegalStateException("union not found"));
        Set<Integer> selected = preferredUnionTemplates(memberClub, actor, requestedUnionId);
        return quickRoomConfigs(ownerClub, enabledUnionTemplates(ownerClub)).stream().map(source -> {
            Map<String, Object> row = new LinkedHashMap<>(source);
            int gameIndex = (int) number(row, "gameIndex", 0);
            row.put("isSelect", selected == null || selected.contains(gameIndex));
            JdbcClubService.TemplateState template = ownerClub.templates().stream()
                    .filter(item -> item.index() == gameIndex).findFirst().orElse(null);
            row.put("sort", template == null ? 3 : roomSort(ownerClub, template));
            return Map.copyOf(row);
        }).toList();
    }

    private Map<String, Object> saveUnionRoomPreference(long actor, String requestId, Map<String, Object> payload) {
        JdbcClubService.State memberClub = requireMember(clubId(payload), actor);
        long unionId = number(payload, "unionId", 0);
        if (unionId <= 0 || setting(memberClub, "unionId", 0) != unionId) {
            throw new SecurityException("active union membership required");
        }
        JdbcClubService.State ownerClub = unionByIdentifier(unionId)
                .orElseThrow(() -> new IllegalStateException("union not found"));
        Set<Integer> allowed = enabledUnionTemplates(ownerClub).stream()
                .map(JdbcClubService.TemplateState::index).collect(java.util.stream.Collectors.toSet());
        Object raw = payload.get("unionGameList");
        if (!(raw instanceof Collection<?> values)) throw new IllegalArgumentException("unionGameList required");
        LinkedHashSet<Integer> selected = new LinkedHashSet<>();
        for (Object value : values) {
            if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())
                    || number.doubleValue() != Math.rint(number.doubleValue())
                    || number.longValue() > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("invalid union room preference");
            }
            int gameIndex = number.intValue();
            if (gameIndex <= 0 || !allowed.contains(gameIndex) || !selected.add(gameIndex)) {
                throw new IllegalArgumentException("invalid union room preference");
            }
        }
        JdbcClubService.State saved = clubs.update(key(requestId, "union.CUnionRoomCfgSave"), memberClub.id(), current -> {
            requireMember(current, actor);
            if (setting(current, "unionId", 0) != unionId) throw new SecurityException("active union membership required");
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.put(unionPreferenceKey(actor, unionId), List.copyOf(selected));
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                    settings, current.applications(), current.memberExtras(), current.groupings(),
                    current.roomBans(), current.viewedRooms());
        });
        return Map.of("saved", true, "unionGameList", List.copyOf(preferredUnionTemplates(saved, actor, unionId)));
    }

    private Set<Integer> preferredUnionTemplates(JdbcClubService.State memberClub, long actor, long unionId) {
        Object raw = memberClub.settings().get(unionPreferenceKey(actor, unionId));
        if (raw == null) return null;
        if (!(raw instanceof Collection<?> values)) return Set.of();
        LinkedHashSet<Integer> selected = new LinkedHashSet<>();
        for (Object value : values) if (value instanceof Number number && number.intValue() > 0) selected.add(number.intValue());
        return Set.copyOf(selected);
    }

    private static String unionPreferenceKey(long actor, long unionId) {
        return "unionPreferredTemplates." + unionId + "." + actor;
    }

    private int roomSort(JdbcClubService.State state, JdbcClubService.TemplateState template) {
        List<JdbcClubService.TableState> tables = state.tables().stream()
                .filter(table -> table.templateId().equals(template.id()) && !"DISSOLVED".equals(table.status()))
                .toList();
        if (tables.isEmpty()) return 3;
        if (tables.stream().anyMatch(table -> "PLAYING".equals(table.status()))) return 0;
        return 2;
    }

    private List<Map<String, Object>> quickRoomConfigs(JdbcClubService.State state) {
        return quickRoomConfigs(state, enabledTemplates(state));
    }

    private List<Map<String, Object>> quickRoomConfigs(
            JdbcClubService.State state, List<JdbcClubService.TemplateState> templates) {
        return templates.stream().map(template -> {
            Map<String, Object> row = new LinkedHashMap<>();
            String gameCode = ruleText(template.rules(), "gameCode", template.game());
            int playerNum = ruleNumber(template.rules(), "playerNum",
                    ruleNumber(template.rules(), "playerCount", 0));
            row.put("tagId", template.index());
            row.put("templateCode", template.id());
            row.put("configId", template.index());
            row.put("gameIndex", template.index());
            row.put("gameId", gameNumber(gameCode));
            row.put("gameType", gameCode);
            row.put("gameCode", gameCode);
            row.put("name", template.name());
            row.put("roomName", template.name());
            row.put("rules", template.rules());
            putTemplateDeskColor(row, template);
            try {
                Map<?,?> config=json.readValue(template.rules(),Map.class);
                row.put("bRoomConfigure",config);
                long gameId = gameNumber(gameCode);
                boolean sharedPdkScore = PublishedPdkDisplayBaseScore.configured()
                        && PublishedPdkDisplayBaseScore.ordinaryCurrent(gameCode);
                if ((gameId==1000 || gameId==2001 || sharedPdkScore)
                        && config.get("baseScoreDisplay") instanceof Number display)
                    row.put("baseScore",display);
            }
            catch (Exception ignored) { row.put("bRoomConfigure", Map.of()); }
            row.put("setCount", ruleNumber(template.rules(), "setCount",
                    ruleNumber(template.rules(), "roundCount", 0)));
            row.put("playerNum", playerNum);
            row.put("size", playerNum);
            return row;
        }).toList();
    }

    /** Restricted rematch reads reuse the actor's exact currently visible Club/Union template scope. */
    public boolean allowsChengduRematchTemplate(long actor,long clubId,long expectedUnionId,String templateCode) {
        JdbcClubService.State state=requireMember(clubId,actor);
        long unionId=setting(state,"unionId",0);
        if(unionId!=expectedUnionId)return false;
        var templates=unionId>0?unionTemplates(state):clubTemplates(state);
        return templates.stream().filter(template->template.id().equals(templateCode)).anyMatch(template->{
            try {
                Map<?,?> rules=json.readValue(template.rules(),Map.class);
                return "mahjong1000".equals(Objects.toString(rules.get("gameCode"),template.game()).strip());
            } catch (Exception invalid) { return false; }
        });
    }

    /** Authoritative template snapshot used by Hall when a member taps an idle club desk. */
    public Map<String, Object> roomTemplateForEntry(long actor, long clubId, long gameIndex) {
        JdbcClubService.State state = requireMember(clubId, actor);
        List<JdbcClubService.TemplateState> visibleTemplates = setting(state, "unionId", 0) > 0
                ? unionTemplates(state) : clubTemplates(state);
        JdbcClubService.TemplateState template = visibleTemplates.stream()
                .filter(item -> item.index() == gameIndex).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("club room template not found"));
        Object decoded;
        try { decoded = json.readValue(template.rules(), Map.class); }
        catch (Exception failure) { throw new IllegalStateException("club room template rules are invalid", failure); }
        if (!(decoded instanceof Map<?, ?> raw)) throw new IllegalStateException("club room template rules are invalid");
        Map<String, Object> rules = new LinkedHashMap<>();
        raw.forEach((key, value) -> rules.put(String.valueOf(key), value));
        // 历史模板主字段可能保存数字 gameId，但规则快照已经携带
        // 唯一稳定业务编码（例如 liangshan2003）。进房必须使用业务编码查询 Catalog，不能把代理主键
        // 当作 game_code，否则模板能展示却无法创建实体桌。
        String gameCode = Objects.toString(rules.get("gameCode"), "").strip();
        if (gameCode.isBlank()) gameCode = template.game();
        return Map.of("clubId", state.id(), "ownerId", ownerId(state), "templateCode", template.id(),
                "gameCode", gameCode, "gameIndex", template.index(), "rules", Map.copyOf(rules));
    }

    private Map<String, Object> managedRoomConfigs(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        List<Map<String, Object>> rows = clubTemplates(state).stream()
                .map(template -> managedRoom(state, template)).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("clubId", state.id());
        out.put("clubCreateGameSets", rows);
        try {
            List<Map<String, Object>> activeRooms = roomList(actor, Map.of("clubId", state.id()));
            long playing = activeRooms.stream().filter(row -> "PLAYING".equals(row.get("state"))).count();
            out.put("waitRoomCount", Math.max(0, activeRooms.size() - playing));
            out.put("playingRoomCount", playing);
        } catch (IllegalStateException failure) {
            // Status writes have already committed when this projection is used
            // to acknowledge a mutation. A Hall read must not turn that success
            // into an error or blank the independent list of templates.
            if (!"club room projection query failed".equals(failure.getMessage())) throw failure;
        }
        return out;
    }

    private Map<String, Object> saveRoomConfig(long actor, String requestId, Map<String, Object> payload) {
        long clubId = clubId(payload);
        int gameIndex = (int) number(payload, "gameIndex", 0);
        JdbcClubService.State current = requireMember(clubId, actor);
        requireManager(current, actor);
        String templateId = gameIndex > 0
                ? clubTemplateByIndex(current, gameIndex).id()
                : text(payload, "templateCode", UUID.randomUUID().toString());
        String name = text(payload, "roomName", text(payload, "name", "玩法配置" + (gameIndex > 0 ? gameIndex : "")));
        String game = text(payload, "gameCode",
                text(payload, "gameType", text(payload, "gameId", "0")));
        String rules = text(payload, "rules", "");
        if (rules.isBlank()) {
            try { rules = json.writeValueAsString(payload); }
            catch (Exception failure) { rules = "{}"; }
        }
        JdbcClubService.State state = clubs.saveTemplate(key(requestId, "club.CClubCreateGameSet"), clubId, actor, templateId, name, game, rules);
        JdbcClubService.TemplateState saved = state.templates().stream()
                .filter(template -> template.id().equals(templateId)).findFirst().orElseThrow();
        state = markTemplateScope(state, actor, requestId, saved.index(), "CLUB");
        return managedRoom(state, state.templates().stream().filter(template -> template.id().equals(templateId)).findFirst().orElseThrow());
    }

    private List<Map<String, Object>> unionRoomConfigs(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireUnionManager(payload, actor);
        int page = Math.max(1, (int) number(payload, "pageNum", 1));
        int classType = (int) number(payload, "classType", 0);
        return unionTemplates(state).stream()
                .filter(template -> classType == 0 || gameClass(template.game()) == classType)
                .skip((long) (page - 1) * PAGE_SIZE).limit(PAGE_SIZE)
                .map(template -> unionRoomConfig(state, template)).toList();
    }

    private Map<String, Object> unionRoomConfigCount(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireUnionManager(payload, actor);
        int classType = (int) number(payload, "classType", 0);
        List<JdbcClubService.TemplateState> unionTemplates = unionTemplates(state);
        Set<String> unionTemplateIds = new HashSet<>(unionTemplates.stream()
                .map(JdbcClubService.TemplateState::id).toList());
        long roomCount = state.tables().stream().filter(table -> !"DISSOLVED".equals(table.status()))
                .filter(table -> unionTemplateIds.contains(table.templateId()))
                .filter(table -> classType == 0 || unionTemplates.stream()
                        .filter(template -> template.id().equals(table.templateId()))
                        .anyMatch(template -> gameClass(template.game()) == classType)).count();
        return Map.of("roomCount", roomCount, "playerCount", 0,
                "sort", setting(state, "unionRoomSort", 0));
    }

    private Map<String, Object> saveUnionRoomConfig(long actor, String requestId, Map<String, Object> payload) {
        JdbcClubService.State current = requireUnionManager(payload, actor);
        if (!current.settings().containsKey("unionTemplateStartIndex")) {
            current = initializeUnionTemplateBoundary(current, actor, requestId);
        }
        int gameIndex = (int) number(payload, "gameIndex", 0);
        String templateId = unionTemplates(current).stream().filter(template -> template.index() == gameIndex)
                .map(JdbcClubService.TemplateState::id).findFirst().orElseGet(() -> UUID.randomUUID().toString());
        String name = text(payload, "roomName", "玩法配置");
        String game = text(payload, "gameCode", text(payload, "gameId", "0"));
        String rules;
        try { rules = json.writeValueAsString(payload); }
        catch (Exception failure) { throw new IllegalArgumentException("invalid union room configuration", failure); }
        JdbcClubService.State state = clubs.saveTemplate(key(requestId, "union.CUnionCreateRoom"),
                current.id(), actor, templateId, name, game, rules);
        JdbcClubService.TemplateState saved = state.templates().stream()
                .filter(template -> template.id().equals(templateId)).findFirst().orElseThrow();
        state = markTemplateScope(state, actor, requestId, saved.index(),
                unionTemplateScope(number(payload, "unionId", setting(state, "unionId", 0))));
        saved = state.templates().stream().filter(template -> template.id().equals(templateId)).findFirst().orElseThrow();
        return unionRoomConfig(state, saved);
    }

    private Map<String, Object> unionRoomConfig(JdbcClubService.State state, JdbcClubService.TemplateState template) {
        Map<String, Object> row = new LinkedHashMap<>();
        String gameCode = gameCode(template);
        row.put("id", template.index());
        row.put("roomName", template.name());
        row.put("gameId", gameNumber(gameCode));
        row.put("gameCode", gameCode);
        row.put("playingCount", state.tables().stream().filter(table -> table.templateId().equals(template.id())
                && "PLAYING".equals(table.status())).count());
        row.put("isSelect", setting(state, "templateStatus." + template.index(), 0) == 0);
        row.put("status", setting(state, "templateStatus." + template.index(), 0));
        try { row.put("bRoomConfigure", json.readValue(template.rules(), Map.class)); }
        catch (Exception ignored) { row.put("bRoomConfigure", Map.of()); }
        return row;
    }

    private List<Map<String, Object>> updateUnionRoomConfig(long actor, String requestId, Map<String, Object> payload) {
        JdbcClubService.State ownerClub = requireUnionManager(payload, actor);
        int gameIndex = (int) number(payload, "unionRoomCfgId", 0);
        int status = (int) number(payload, "status", -1);
        if (gameIndex <= 0 || status < 0 || status > 2) throw new IllegalArgumentException("invalid union room configuration update");
        JdbcClubService.State state = clubs.update(key(requestId, "union.CUnionRoomCfgUpdate"), ownerClub.id(), current -> {
            requireManager(current, actor);
            JdbcClubService.TemplateState target = unionTemplates(current).stream()
                    .filter(template -> template.index() == gameIndex).findFirst()
                    .orElseThrow(() -> new IllegalStateException("union room configuration not found"));
            if (status == 2 && current.tables().stream().anyMatch(table -> table.templateId().equals(target.id())
                    && "PLAYING".equals(table.status()))) {
                throw new IllegalStateException("房间正在游戏中，不能删除该房间配置");
            }
            List<JdbcClubService.TemplateState> templates = status == 2
                    ? current.templates().stream().filter(template -> template.index() != gameIndex).toList()
                    : current.templates();
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.remove("templateStatus." + gameIndex);
            if (status != 2) settings.put("templateStatus." + gameIndex, status);
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    templates, current.tables(), current.invites(), current.records(), current.ledger(),
                    settings, current.applications(), current.memberExtras(), current.groupings(),
                    current.roomBans(), current.viewedRooms());
        });
        return unionTemplates(state).stream().map(template -> unionRoomConfig(state, template)).toList();
    }

    private JdbcClubService.State requireUnionManager(Map<String, Object> payload, long actor) {
        long requested = number(payload, "unionId", 0);
        if (requested <= 0) throw new SecurityException("active union membership required");
        JdbcClubService.State ownerClub = unionByIdentifier(requested)
                .orElseThrow(() -> new SecurityException("active union membership required"));
        requireManager(ownerClub, actor);
        return ownerClub;
    }

    private int gameClass(String game) {
        String normalized = Objects.toString(game, "").toUpperCase(Locale.ROOT);
        var current = GameIdentityPolicy.currentByCode(normalized);
        if (current.isPresent()) {
            String family = current.get().family().toLowerCase(Locale.ROOT);
            if (family.startsWith("mahjong:")) return 1;
            if (family.startsWith("poker:")) return 2;
        }
        if (normalized.matches("^[A-Z]+1\\d{2}$")) return 1;
        if (normalized.matches("^[A-Z]+2\\d{2}$")) return 2;
        long gameId = gameNumber(normalized);
        return gameId >= 200 && gameId < 300 ? 2 : gameId >= 100 && gameId < 200 ? 1 : 0;
    }

    private Map<String, Object> changeRoomConfig(long actor, String requestId, Map<String, Object> payload) {
        int gameIndex = (int) number(payload, "gameIndex", 0);
        int status = (int) number(payload, "status", -1);
        if (gameIndex <= 0 || status < 0 || status > 2) throw new IllegalArgumentException("invalid club room configuration update");
        JdbcClubService.State state = clubs.update(key(requestId, "club.CClubCreateGameSetChangge"), clubId(payload), current -> {
            requireManager(current, actor);
            JdbcClubService.TemplateState target = clubTemplateByIndex(current, gameIndex);
            if (status == 2 && current.tables().stream().anyMatch(table -> table.templateId().equals(target.id())
                    && "PLAYING".equals(table.status()))) {
                throw new IllegalStateException("房间正在游戏中，不能删除该房间配置");
            }
            List<JdbcClubService.TemplateState> templates = status == 2
                    ? current.templates().stream().filter(template -> !template.id().equals(target.id())).toList()
                    : current.templates();
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            if (status != 2) settings.put("templateStatus." + gameIndex, status);
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    templates, current.tables(), current.invites(), current.records(), current.ledger(),
                    settings, current.applications(), current.memberExtras(), current.groupings(),
                    current.roomBans(), current.viewedRooms());
        });
        return managedRoomConfigs(actor, Map.of("clubId", state.id()));
    }

    private JdbcClubService.TemplateState clubTemplateByIndex(JdbcClubService.State state, int gameIndex) {
        // Older allocators could assign the same index twice. A blind toggle or
        // edit would share status/scope with the other row; do not guess.
        List<JdbcClubService.TemplateState> matches = state.templates().stream()
                .filter(template -> template.index() == gameIndex).toList();
        if (matches.size() > 1) throw new IllegalStateException("存在重复的玩法配置编号，请联系管理员核对");
        return clubTemplates(state).stream()
                .filter(template -> template.index() == gameIndex).findFirst()
                .orElseThrow(() -> new IllegalStateException("club room configuration not found"));
    }

    private List<Map<String, Object>> groupingList(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        long one = number(payload, "pidOne", 0);
        long two = number(payload, "pidTwo", 0);
        return state.groupings().stream()
                .filter(group -> (one <= 0 || group.playerIds().contains(one)) && (two <= 0 || group.playerIds().contains(two)))
                .map(group -> groupingRow(state, group))
                .toList();
    }

    private List<Map<String, Object>> addGrouping(long actor, String requestId, Map<String, Object> payload) {
        JdbcClubService.State state = clubs.update(key(requestId, "club.CClubGroupingAdd"), clubId(payload), current -> {
            requireManager(current, actor);
            long id = current.groupings().stream().mapToLong(JdbcClubService.GroupingState::id).max().orElse(0) + 1;
            List<JdbcClubService.GroupingState> groups = new ArrayList<>(current.groupings());
            groups.add(new JdbcClubService.GroupingState(id, List.of()));
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                    current.settings(), current.applications(), current.memberExtras(), List.copyOf(groups),
                    current.roomBans(), current.viewedRooms());
        });
        return groupingList(actor, Map.of("clubId", state.id()));
    }

    private List<Map<String, Object>> removeGrouping(long actor, String requestId, Map<String, Object> payload) {
        long groupId = number(payload, "groupingId", 0);
        JdbcClubService.State state = clubs.update(key(requestId, "club.CClubGroupingRemove"), clubId(payload), current -> {
            requireManager(current, actor);
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                    current.settings(), current.applications(), current.memberExtras(),
                    current.groupings().stream().filter(group -> group.id() != groupId).toList(),
                    current.roomBans(), current.viewedRooms());
        });
        return groupingList(actor, Map.of("clubId", state.id()));
    }

    private List<Map<String, Object>> groupingMembers(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        long groupId = number(payload, "groupingId", 0);
        Set<Long> selected = state.groupings().stream().filter(group -> group.id() == groupId).findFirst()
                .map(group -> new LinkedHashSet<>(group.playerIds())).orElseGet(LinkedHashSet::new);
        return selfFirst(state.members().keySet(), actor).stream().limit(200)
                .map(pid -> Map.of("player", profile(pid), "isBan", selected.contains(pid))).toList();
    }

    private Map<String, Object> groupingFind(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        long pid = number(payload, "pid", 0);
        if (!state.members().containsKey(pid)) throw new IllegalArgumentException("club member missing");
        return profile(pid);
    }

    private List<Map<String, Object>> groupingPid(long actor, String requestId, Map<String, Object> payload, boolean add) {
        long groupId = number(payload, "groupingId", 0);
        long pid = number(payload, "pid", 0);
        JdbcClubService.State state = clubs.update(key(requestId, "club.CClubGroupingPid" + (add ? "Add" : "Remove")), clubId(payload), current -> {
            requireManager(current, actor);
            if (!current.members().containsKey(pid)) throw new IllegalArgumentException("club member missing");
            List<JdbcClubService.GroupingState> groups = new ArrayList<>();
            boolean found = false;
            for (JdbcClubService.GroupingState group : current.groupings()) {
                if (group.id() != groupId) { groups.add(group); continue; }
                found = true;
                LinkedHashSet<Long> players = new LinkedHashSet<>(group.playerIds());
                if (add && players.size() >= 15 && !players.contains(pid)) throw new IllegalArgumentException("grouping full");
                if (add) players.add(pid); else players.remove(pid);
                groups.add(new JdbcClubService.GroupingState(group.id(), List.copyOf(players)));
            }
            if (!found) throw new IllegalArgumentException("grouping missing");
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                    current.settings(), current.applications(), current.memberExtras(), groups,
                    current.roomBans(), current.viewedRooms());
        });
        return groupingList(actor, Map.of("clubId", state.id()));
    }

    private Map<String, Object> banRoomList(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        long pid = number(payload, "opPid", number(payload, "pid", 0));
        JdbcClubService.BanRoomState ban = state.roomBans().getOrDefault(pid, new JdbcClubService.BanRoomState(false, Set.of()));
        List<Map<String, Object>> rows = state.templates().stream().map(template -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("configId", template.index());
            row.put("gameId", gameNumber(template.game()));
            row.put("roomName", template.name());
            row.put("dataJsonCfg", template.rules());
            row.put("isBan", ban.all() || ban.configIds().contains((long) template.index()) ? 1 : 0);
            return row;
        }).toList();
        return Map.of("isAll", ban.all() ? 1 : 0, "unionBanRoomConfigBOList", rows);
    }

    private Map<String, Object> banRoomSave(long actor, String requestId, Map<String, Object> payload) {
        long pid = number(payload, "opPid", number(payload, "pid", 0));
        boolean all = number(payload, "isAll", 0) != 0;
        Set<Long> ids = numbers(payload.get("configIdList"));
        JdbcClubService.State state = clubs.update(key(requestId, "club.CClubBanRoomConigOp"), clubId(payload), current -> {
            requireManager(current, actor);
            if (!current.members().containsKey(pid)) throw new IllegalArgumentException("club member missing");
            Map<Long, JdbcClubService.BanRoomState> bans = new LinkedHashMap<>(current.roomBans());
            bans.put(pid, new JdbcClubService.BanRoomState(all, ids));
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                    current.settings(), current.applications(), current.memberExtras(), current.groupings(),
                    bans, current.viewedRooms());
        });
        return banRoomList(actor, Map.of("clubId", state.id(), "opPid", pid));
    }

    private Map<String, Object> clubCentInfo(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        long pid = number(payload, "opPid", number(payload, "pid", actor));
        JdbcClubService.MemberExtraState target = extra(state, pid);
        BigDecimal allow = allowClubCent(state, actor);
        return Map.of("clubCent", decimal(target.clubCent()), "caseClubCent", decimal(target.caseClubCent()), "allowClubCent", allow);
    }

    private Map<String, Object> subordinateSportsPointInfo(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        long pid = number(payload, "opPid", number(payload, "pid", 0));
        if (!directMembers(state, actor).contains(pid)) throw new SecurityException("direct subordinate required");
        return Map.of("sportsPoint", decimal(extra(state, pid).clubCent()),
                "allowSportsPoint", allowClubCent(state, actor));
    }

    private BigDecimal allowClubCent(JdbcClubService.State state, long actor) {
        return memberClubCent(state, actor).max(BigDecimal.ZERO);
    }

    /**
     * 联盟总分是守恒池。盟主余额由总分扣除所有其他成员余额得到，既避免重复
     * 保存权威值，也能自动修复旧数据中盟主 memberExtras 被写成 0 的情况。
     */
    private BigDecimal memberClubCent(JdbcClubService.State state, long pid) {
        if (!"OWNER".equals(state.members().get(pid))) return decimal(extra(state, pid).clubCent());
        return BigDecimal.valueOf(setting(state, "unionTotalScore", 0)).subtract(reservedClubCent(state,pid));
    }

    private BigDecimal reservedClubCent(JdbcClubService.State state,long owner) {
        return state.members().keySet().stream().map(pid -> {
            var member = extra(state,pid);
            BigDecimal carried = pid == owner ? BigDecimal.ZERO : decimal(member.clubCent());
            return carried.add(decimal(member.caseClubCent()));
        }).reduce(BigDecimal.ZERO,BigDecimal::add);
    }

    private Map<String, Object> clubCentUpdate(long actor, String requestId, Map<String, Object> payload) {
        long pid = number(payload, "opPid", number(payload, "pid", 0));
        int type = (int) number(payload, "type", 0);
        BigDecimal value = decimal(payload.get("value"));
        if (value.signum() <= 0) throw new IllegalArgumentException("club cent value is required");
        JdbcClubService.State state = clubs.update(key(requestId, "club.CClubCentUpdate"), clubId(payload), current -> {
            requireManager(current, actor);
            if (!current.members().containsKey(pid)) throw new IllegalArgumentException("club member missing");
            if (type != 0 && type != 1) throw new IllegalArgumentException("unsupported club cent action");
            boolean unionTransfer = setting(current, "unionId", 0) > 0;
            if (unionTransfer && pid == actor) throw new IllegalArgumentException("cannot transfer club cent to self");
            BigDecimal targetBalance = memberClubCent(current, pid);
            if (type == 1 && targetBalance.compareTo(value) < 0) throw new IllegalArgumentException("成员俱乐部积分不足");
            BigDecimal actorBalance = memberClubCent(current, actor);
            if (unionTransfer && type == 0 && actorBalance.compareTo(value) < 0) throw new IllegalArgumentException("可操作俱乐部积分不足");
            BigDecimal changed = targetBalance.add(type == 0 ? value : value.negate());
            BigDecimal actorChanged = actorBalance.add(type == 0 ? value.negate() : value);
            JdbcClubService.MemberExtraState old = extra(current, pid);
            JdbcClubService.MemberExtraState actorOld = extra(current, actor);
            Map<Long, JdbcClubService.MemberExtraState> extras = new LinkedHashMap<>(current.memberExtras());
            extras.put(pid, new JdbcClubService.MemberExtraState(old.remarkName(), old.promotionManager(), old.upPlayerId(),
                    changed, decimal(old.caseClubCent()), decimal(old.warningPoint()), old.eliminatePoint()));
            if (unionTransfer) extras.put(actor, new JdbcClubService.MemberExtraState(actorOld.remarkName(), actorOld.promotionManager(), actorOld.upPlayerId(),
                    actorChanged, decimal(actorOld.caseClubCent()), decimal(actorOld.warningPoint()), actorOld.eliminatePoint()));
            List<JdbcClubService.LedgerState> ledger = new ArrayList<>(current.ledger());
            ledger.add(new JdbcClubService.LedgerState(key(requestId, "ledger"), pid, type == 0 ? value : value.negate(), "CLUB_CENT", clock.instant()));
            if (unionTransfer) ledger.add(new JdbcClubService.LedgerState(key(requestId, "ledger.actor"), actor, type == 0 ? value.negate() : value, "CLUB_CENT", clock.instant()));
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), List.copyOf(ledger),
                    current.settings(), current.applications(), extras, current.groupings(),
                    current.roomBans(), current.viewedRooms());
        });
        return Map.of("type", type, "value", value, "changedValue", memberClubCent(state, pid),
                "operatorChangedValue", memberClubCent(state, actor));
    }

    private Map<String, Object> caseClubCentChange(long actor, String requestId, Map<String, Object> payload) {
        BigDecimal value = decimal(payload.get("value"));
        int type = (int) number(payload, "type", 0);
        if (value.signum() <= 0) throw new IllegalArgumentException("case sports value is required");
        JdbcClubService.State state = clubs.update(key(requestId, "club.CClubGetCaseSprotsChange"), clubId(payload), current -> {
            requireMember(current, actor);
            JdbcClubService.MemberExtraState old = extra(current, actor);
            BigDecimal sports = decimal(old.clubCent());
            BigDecimal box = decimal(old.caseClubCent());
            if (type == 0 && sports.compareTo(value) < 0) throw new IllegalArgumentException("club cent insufficient");
            if (type == 1 && box.compareTo(value) < 0) throw new IllegalArgumentException("case club cent insufficient");
            Map<Long, JdbcClubService.MemberExtraState> extras = new LinkedHashMap<>(current.memberExtras());
            extras.put(actor, new JdbcClubService.MemberExtraState(old.remarkName(), old.promotionManager(), old.upPlayerId(),
                    type == 0 ? sports.subtract(value) : sports.add(value),
                    type == 0 ? box.add(value) : box.subtract(value), decimal(old.warningPoint()), old.eliminatePoint()));
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                    current.settings(), current.applications(), extras, current.groupings(),
                    current.roomBans(), current.viewedRooms());
        });
        JdbcClubService.MemberExtraState changed = extra(state, actor);
        return Map.of("clubCent", decimal(changed.clubCent()), "caseClubCent", decimal(changed.caseClubCent()));
    }

    private Map<String, Object> clubBoxBalance(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        JdbcClubService.MemberExtraState value = extra(state, actor);
        return Map.of("result", 0, "carryCent", decimal(value.clubCent()), "bankCent", decimal(value.caseClubCent()));
    }

    private Map<String, Object> clubBoxRecords(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        List<Map<String, Object>> records = state.ledger().stream().filter(row -> row.playerId() == actor && "CLUB_BOX".equals(row.reason()))
                .sorted(Comparator.comparing(JdbcClubService.LedgerState::createdAt).reversed())
                .map(row -> Map.<String, Object>of("operateCent", row.amount(), "time", row.createdAt().toEpochMilli())).toList();
        return Map.of("result", 0, "records", records);
    }

    private Map<String, Object> clubBoxTransfer(long actor, String requestId, Map<String, Object> payload) {
        BigDecimal signed = decimal(payload.get("cent"));
        if (signed.signum() == 0 || signed.stripTrailingZeros().scale() > 0
                || signed.abs().compareTo(BigDecimal.valueOf(9_007_199_254_740_991L)) > 0) {
            throw new IllegalArgumentException("club box amount must be a non-zero safe integer");
        }
        long resolved = clubId(payload);
        JdbcClubService.State state = clubs.update(key(requestId, "club.CModifyClubRankCent"), resolved, current -> {
            requireMember(current, actor);
            JdbcClubService.MemberExtraState old = extra(current, actor);
            BigDecimal carry = decimal(old.clubCent()), bank = decimal(old.caseClubCent());
            if (signed.signum() > 0 && carry.compareTo(signed) < 0) throw new IllegalArgumentException("club cent insufficient");
            if (signed.signum() < 0 && bank.compareTo(signed.abs()) < 0) throw new IllegalArgumentException("club box cent insufficient");
            Map<Long, JdbcClubService.MemberExtraState> extras = new LinkedHashMap<>(current.memberExtras());
            extras.put(actor, new JdbcClubService.MemberExtraState(old.remarkName(), old.promotionManager(), old.upPlayerId(),
                    carry.subtract(signed), bank.add(signed), decimal(old.warningPoint()), old.eliminatePoint()));
            List<JdbcClubService.LedgerState> ledger = new ArrayList<>(current.ledger());
            ledger.add(new JdbcClubService.LedgerState(key(requestId, "club-box"), actor, signed, "CLUB_BOX", clock.instant()));
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(), current.templates(), current.tables(),
                    current.invites(), current.records(), List.copyOf(ledger), current.settings(), current.applications(), extras,
                    current.groupings(), current.roomBans(), current.viewedRooms());
        });
        JdbcClubService.MemberExtraState value = extra(state, actor);
        return Map.of("result", 0, "carryCent", decimal(value.clubCent()), "bankCent", decimal(value.caseClubCent()));
    }

    private Map<String, Object> changeWarning(long actor, String requestId, String action, Map<String, Object> payload) {
        long targetClubId = clubId(payload), pid = number(payload, "pid", number(payload, "opPid", 0));
        BigDecimal value = decimal(payload.get("value"));
        boolean personal = "club.CClubPersonalClubCentWarningChange".equals(action);
        boolean team = "club.CClubCentWarningChange".equals(action);
        int status = Math.toIntExact(number(payload, "warnStatus", -1));
        JdbcClubService.State state = clubs.update(key(requestId, action), targetClubId, current -> {
            requireManager(current, actor);
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            Map<Long, JdbcClubService.MemberExtraState> extras = new LinkedHashMap<>(current.memberExtras());
            if (personal) {
                if (!current.members().containsKey(pid)) throw new IllegalArgumentException("club member missing");
                JdbcClubService.MemberExtraState old = extra(current, pid);
                extras.put(pid, new JdbcClubService.MemberExtraState(old.remarkName(), old.promotionManager(), old.upPlayerId(),
                        decimal(old.clubCent()), decimal(old.caseClubCent()), value, old.eliminatePoint()));
                if (status == 0 || status == 1) settings.put("personalWarningStatus." + pid,status);
            } else {
                settings.put("promotionWarning." + pid, value);
                if (team && current.members().containsKey(pid) && extra(current,pid).promotionManager()
                        && (status == 0 || status == 1)) {
                    settings.put("teamWarning." + pid,value);
                    settings.put("teamWarningStatus." + pid,status);
                }
            }
            settings.put("promotionWarningStatus." + pid, number(payload, "warnStatus", value.signum() == 0 ? 0 : 1));
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(), current.templates(), current.tables(),
                    current.invites(), current.records(), current.ledger(), settings, current.applications(), extras,
                    current.groupings(), current.roomBans(), current.viewedRooms());
        });
        return Map.of("saved", true, "clubId", state.id(), "pid", pid, "value", value);
    }

    private Map<String, Object> memberLifecycleMessages(long actor, Map<String, Object> payload) {
        // This menu is for authorized managers of the concrete Club, never the union roster.
        long clubId = clubId(payload);
        JdbcClubService.State state = requireMember(clubId, actor);
        requireManager(state, actor);
        int kind = memberLifecycleOption(payload, "kind", 0, 0, 2);
        int date = memberLifecycleOption(payload, "getType", 0, 0, 3);
        int page = memberLifecycleOption(payload, "pageNum", 1, 1, ClubMemberLifecycle.MAX_EVENTS / PAGE_SIZE);
        var target = memberLifecycleFilter(text(payload, "pid", ""));
        var operator = memberLifecycleFilter(text(payload, "execPid", ""));
        var window = ClubMemberLifecycle.window(clock.instant(), date);
        var events = new ArrayList<>(ClubMemberLifecycle.events(state));
        Collections.reverse(events); // Favor latest commits when two timestamps are identical.
        var matches = events.stream().filter(e -> (kind == 0 || e.kind().join == (kind == 1))
                        && target.matches(state, e.target()) && operator.matches(state, e.operator())
                        && !e.occurredAt().isBefore(window.start()) && e.occurredAt().isBefore(window.end()))
                .sorted(Comparator.comparing(ClubMemberLifecycle.Event::occurredAt).reversed())
                .skip((long) (page - 1) * PAGE_SIZE).limit(PAGE_SIZE + 1L).toList();
        boolean more = matches.size() > PAGE_SIZE;
        Map<Long, Map<String, Object>> people = new HashMap<>();
        List<Map<String, Object>> rows = matches.stream().limit(PAGE_SIZE).map(e -> {
            Map<String, Object> member = people.computeIfAbsent(e.target(), this::queryProfile);
            Map<String, Object> initiator = people.computeIfAbsent(e.operator(), this::queryProfile);
            return Map.<String, Object>of("kind", e.kind().name(), "occurredAt", e.occurredAt().toString(),
                    "targetName", memberLifecycleName(state, e.target(), member), "targetDisplayId", text(member, "displayId", ""),
                    "operatorName", memberLifecycleName(state, e.operator(), initiator), "operatorDisplayId", text(initiator, "displayId", ""));
        }).toList();
        // An over-cap window is explicitly distinguishable from a complete empty result.
        var truncated = ClubMemberLifecycle.truncation(state);
        boolean historyLimited = !truncated.isBefore(window.start()) && truncated.isBefore(window.end());
        return Map.of("clubId", clubId, "items", rows, "hasMore", more, "historyLimited", historyLimited);
    }

    private String memberLifecycleName(JdbcClubService.State state, long account, Map<String, Object> profile) {
        String remark = Objects.toString(extra(state, account).remarkName(), "").strip();
        return remark.isEmpty() ? text(profile, "name", "") : remark;
    }

    private int memberLifecycleOption(Map<String, Object> payload, String key, int fallback, int min, int max) {
        String value = text(payload, key, Integer.toString(fallback));
        if (!value.matches("[0-9]{1,3}")) throw new IllegalArgumentException("无效的成员消息筛选");
        int choice = Integer.parseInt(value);
        if (choice < min || choice > max) throw new IllegalArgumentException("无效的成员消息筛选");
        return choice;
    }

    private record MemberLifecycleFilter(long accountId, String remark) {
        boolean matches(JdbcClubService.State state, long account) {
            if (remark.isEmpty()) return accountId == 0 || accountId == account;
            var member = state.memberExtras().get(account);
            return member != null && Objects.toString(member.remarkName(), "").toLowerCase(Locale.ROOT).contains(remark);
        }
    }

    private MemberLifecycleFilter memberLifecycleFilter(String input) {
        String id = input.strip();
        if (id.isEmpty()) return new MemberLifecycleFilter(0, "");
        if (id.codePointCount(0, id.length()) > 32 || id.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("备注最多32个字");
        if (!id.matches("[0-9]+")) return new MemberLifecycleFilter(0, id.toLowerCase(Locale.ROOT));
        if (!id.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("请输入正确的成员公开ID");
        try {
            Long.parseLong(id);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("请输入正确的成员公开ID");
        }
        try {
            return new MemberLifecycleFilter(accountIdByDisplayId(id), "");
        } catch (IllegalArgumentException unknown) {
            // Unknown and no matching event have the same empty result.
            return new MemberLifecycleFilter(-1, "");
        }
    }

    private List<Map<String, Object>> dynamicRows(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (JdbcClubService.ApplicationState app : state.applications()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("execType", switch (app.status()) {
                case "PENDING" -> "JOIN".equals(app.type()) ? 4 : 5;
                case "APPROVED" -> "JOIN".equals(app.type()) ? 30 : 31;
                default -> 2;
            });
            row.put("createTime", app.createdAt().toString());
            row.put("pid", app.playerId());
            row.put("playerName", profile(app.playerId()).get("name"));
            row.put("execPid", actor);
            row.put("execName", profile(actor).get("name"));
            rows.add(row);
        }
        rows.addAll(clubCentDynamicRows(state, 0));
        rows.sort((a, b) -> String.valueOf(b.get("createTime")).compareTo(String.valueOf(a.get("createTime"))));
        return page(rows, (int) number(payload, "pageNum", 1));
    }

    /** Hall and future WS can share the same source-based point-ledger read. */
    public Map<String,Object> readPointLedger(long actor,long club,long target,String category,int date,int page) {
        var state = requireMember(club,actor);
        if ("PERSONNEL_CHANGE".equals(category)) requireManager(state,actor);
        if (target>0 && !state.members().containsKey(target)) throw new SecurityException("target outside club");
        boolean control=Set.of("OWNER","ADMIN","MANAGER").contains(state.members().getOrDefault(actor,""));
        var visible=Set.copyOf(visibleMembers(state,actor));
        return ClubPointLedgerQuery.filtered(state,target,
                Map.of("ledgerCategory",category,"getType",date,"pageNum",page),clock.instant(),this::profile,
                (recipient,contributor)->visible.contains(contributor) && (control || recipient==actor),
                contributor->{
                    String remark=extra(state,contributor).remarkName();
                    if(ClubPointLedgerQuery.realContributorName(remark,contributor))return remark;
                    return queryProfile(contributor).get("name");
                });
    }

    private List<Map<String, Object>> clubCentDynamic(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        long pid = number(payload, "pid", number(payload, "opPid", 0));
        int pageNumber = (int) number(payload, "pageNum", 1);
        // Slice the existing ledger order before rendering rows: rendering
        // resolves two player profiles over JDBC per row, not just JSON fields.
        // Keep the same membership gate, pid filter, page helper and ledger order.
        List<JdbcClubService.LedgerState> ledger = pid <= 0
                ? state.ledger() : clubCentMatchingLedger(state, pid).toList();
        List<JdbcClubService.LedgerState> selected = page(ledger, pageNumber);
        return selected.stream().map(row -> clubCentDynamicRow(state, row)).toList();
    }

    private Map<String, Object> markRoomViewed(long actor, String requestId, Map<String, Object> payload) {
        JdbcClubService.State state = clubs.update(key(requestId, "club.CClubRoomIdOperation"), clubId(payload), current -> {
            requireMember(current, actor);
            Set<String> viewed = new LinkedHashSet<>(current.viewedRooms());
            String room = String.valueOf(payload.getOrDefault("roomID", payload.getOrDefault("roomId", "")));
            if (number(payload, "type", 0) == 0) viewed.remove(room); else viewed.add(room);
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                    current.settings(), current.applications(), current.memberExtras(), current.groupings(),
                    current.roomBans(), viewed);
        });
        return Map.of("clubId", state.id(), "viewed", state.viewedRooms());
    }

    private List<Map<String, Object>> playerRecordRows(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        return selfFirst(state.members().keySet(), actor).stream().map(pid -> {
            BigInteger sum = state.records().stream().map(record -> BigInteger.valueOf(record.scores().getOrDefault(pid, 0L)))
                    .reduce(BigInteger.ZERO,BigInteger::add);
            long size = state.records().stream().filter(record -> record.scores().containsKey(pid)).count();
            Map<String, Object> row = new LinkedHashMap<>(profile(pid));
            row.put("point", sum);
            row.put("clubCent", decimal(extra(state, pid).clubCent()));
            row.put("size", size);
            row.put("winner", state.records().stream().filter(record -> record.scores().getOrDefault(pid, 0L) > 0).count());
            return row;
        }).toList();
    }

    /** Stable list policy: the authenticated account is first, all other rows retain source order. */
    private static List<Long> selfFirst(Collection<Long> ids, long actor) {
        List<Long> ordered = new ArrayList<>(ids.size());
        if (ids.contains(actor)) ordered.add(actor);
        for (long id : ids) if (id != actor) ordered.add(id);
        return List.copyOf(ordered);
    }

    /** Captains may inspect only themselves and players directly assigned to them. */
    private Collection<Long> visibleMembers(JdbcClubService.State state, long actor) {
        if (!isCaptainScope(state, actor)) return state.members().keySet();
        return state.members().keySet().stream()
                .filter(pid -> pid == actor || extra(state, pid).upPlayerId() == actor)
                .toList();
    }

    /** 2.22 captain page: current node plus only its first-level children. */
    private Collection<Long> directMembers(JdbcClubService.State state, long actor) {
        long owner = ownerId(state);
        return state.members().keySet().stream()
                .filter(pid -> pid == actor || effectiveParent(state, pid, owner) == actor)
                .toList();
    }

    /** Same active Club tree used to authorize the existing promotion rows. */
    private Map<Long,List<Long>> teamChildren(JdbcClubService.State state){
        long owner=ownerId(state);
        Map<Long,List<Long>> children=new HashMap<>();
        for(long member:state.members().keySet()){
            if(member==owner||member<=0)continue;
            long parent=effectiveParent(state,member,owner);
            if(parent>0&&state.members().containsKey(parent))
                children.computeIfAbsent(parent,key->new ArrayList<>()).add(member);
        }
        return children;
    }

    private Optional<BigDecimal> teamClubCent(JdbcClubService.State state,long captain,
                                               Map<Long,List<Long>> children){
        ArrayDeque<Long> pending=new ArrayDeque<>();
        Set<Long> seen=new HashSet<>();
        BigDecimal total=BigDecimal.ZERO;
        pending.add(captain);
        while(!pending.isEmpty()){
            long member=pending.removeFirst();
            if(!seen.add(member))return Optional.empty(); // broken cyclic team has no trustworthy aggregate
            // Use the person's live carry snapshot, not the owner pool projection,
            // safe-box, warning threshold, or accumulated game ledger.
            total=total.add(decimal(extra(state,member).clubCent()));
            List<Long> descendants=children.get(member);
            if(descendants!=null)pending.addAll(descendants);
        }
        return Optional.of(total);
    }

    private long effectiveParent(JdbcClubService.State state, long pid, long owner) {
        JdbcClubService.MemberExtraState member = extra(state, pid);
        if (pid != owner && member.upPlayerId() <= 0) return owner;
        // Earlier captain appointment packets could persist partnerPid=self. In 2.22 this node is
        // still a direct child of the creator, so normalize it at the read boundary.
        if (member.promotionManager() && member.upPlayerId() == pid) return owner;
        return member.upPlayerId();
    }

    private boolean isCaptainScope(JdbcClubService.State state, long actor) {
        String role = state.members().get(actor);
        boolean manager = "OWNER".equals(role) || "ADMIN".equals(role) || "MANAGER".equals(role);
        return !manager && extra(state, actor).promotionManager();
    }

    private Map<String, Object> playerRecordCount(long actor, Map<String, Object> payload) {
        JdbcClubService.State state = requireMember(clubId(payload), actor);
        BigInteger sum = state.records().stream().flatMap(record -> record.scores().values().stream())
                .map(BigInteger::valueOf).reduce(BigInteger.ZERO,BigInteger::add);
        long winners = state.records().stream().flatMap(record -> record.scores().values().stream()).filter(value -> value > 0).count();
        return Map.of("size", state.records().size(), "winner", winners, "sumPoint", sum);
    }

    private Map<String, Object> schoolReport(long actor, Map<String, Object> payload) {
        return Map.of("totalPageNum", 1, "clubPlayerRoomAloneLogBOS", playerRecordRows(actor, payload));
    }

    private List<Map<String, Object>> competitionTimes() {
        LocalDate today = LocalDate.now(clock);
        return List.of(
                competitionTime(0, "今日", today.atStartOfDay().toInstant(ZoneOffset.UTC)),
                competitionTime(1, "昨日", today.minusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)),
                competitionTime(2, "近三日", today.minusDays(2).atStartOfDay().toInstant(ZoneOffset.UTC)),
                competitionTime(3, "近三十日", today.minusDays(29).atStartOfDay().toInstant(ZoneOffset.UTC)));
    }

    private Map<String, Object> clubSummary(JdbcClubService.State state, long actor) {
        Map<String, Object> out = baseClub(state, actor);
        out.put("playingRoomCount", state.tables().stream().filter(table -> "PLAYING".equals(table.status())).count());
        out.put("peopleNum", state.members().size());
        out.put("player", profile(ownerId(state)));
        return out;
    }

    private Map<String, Object> clubDetail(JdbcClubService.State state, long actor) {
        Map<String, Object> out = baseClub(state, actor);
        out.put("memberCount", state.members().size());
        out.put("peopleNum", state.members().size());
        out.put("showOnlinePlayerNum", setting(state, "showOnlinePlayerNum", 1));
        out.put("showUplevelId", 1);
        out.put("showClubSign", 1);
        long unionId = setting(state, "unionId", 0);
        out.put("unionId", unionId);
        out.put("unionSign", setting(state, "unionSign", 0));
        out.put("unionName", text(state.settings(), "unionName", ""));
        out.put("unionPostType", unionId > 0 ? unionPostType(state, actor) : -1);
        // Legacy 2.2.2 uses this field as a captain/promoter identity flag.
        // Returning a constant made every ordinary member pass the captain UI branch.
        out.put("levelPromotion", extra(state, actor).promotionManager() ? 1 : 0);
        out.put("invite", 1);
        out.put("gameList", state.templates().stream().map(template -> gameNumber(template.game())).filter(value -> value > 0).toList());
        out.put("clubCent", allowClubCent(state, actor));
        out.put("caseClubCent", decimal(extra(state, actor).caseClubCent()));
        out.put("player", profile(ownerId(state)));
        return out;
    }

    private Map<String, Object> baseClub(JdbcClubService.State state, long actor) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", state.id());
        out.put("clubId", state.id());
        out.put("clubID", state.id());
        out.put("clubsign", state.id());
        out.put("clubName", state.name());
        out.put("name", state.name());
        out.put("status", state.status());
        out.put("minister", ministerCode(state.members().get(actor)));
        out.put("isPromotionManage", extra(state, actor).promotionManager());
        out.put("skinType", setting(state, "skinType", 0));
        out.put("skinTable", setting(state, "skinTable", -1));
        out.put("skinBackColor", setting(state, "skinBackColor", -1));
        out.put("unionId", setting(state, "unionId", 0));
        out.put("unionSign", setting(state, "unionSign", 0));
        return out;
    }

    private Map<String, Object> memberRow(JdbcClubService.State state, long pid) {
        JdbcClubService.MemberExtraState extra = extra(state, pid);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("pid", pid);
        row.put("status", 0);
        row.put("minister", ministerCode(state.members().get(pid)));
        row.put("clubCent", memberClubCent(state, pid));
        row.put("isBanGame", state.roomBans().containsKey(pid));
        row.put("isPromotionManage", extra.promotionManager());
        Map<String, Object> player = new LinkedHashMap<>(profile(pid));
        player.put("playerName", player.getOrDefault("name", ""));
        player.put("remarkName", Objects.requireNonNullElse(extra.remarkName(), ""));
        // Preserve legacy member-list display semantics for existing clients.
        if (extra.remarkName() != null && !extra.remarkName().isBlank()) player.put("name", extra.remarkName());
        row.put("shortPlayer", player);
        row.put("upShortPlayer", extra.upPlayerId() > 0 ? profile(extra.upPlayerId()) : Map.of());
        return row;
    }

    private Map<String, Object> managedRoom(JdbcClubService.State state, JdbcClubService.TemplateState template) {
        Map<String, Object> row = new LinkedHashMap<>();
        Map<String, Object> cfg = new LinkedHashMap<>();
        try {
            Object decoded = json.readValue(template.rules(), Map.class);
            if (decoded instanceof Map<?, ?> values) values.forEach((key, value) -> cfg.put(String.valueOf(key), value));
        } catch (Exception ignored) { /* Keep the stable management fields below. */ }
        cfg.put("gameIndex", template.index());
        cfg.put("playerNum", ruleNumber(template.rules(), "playerNum",
                ruleNumber(template.rules(), "playerCount", 0)));
        cfg.put("paymentRoomCardType", ruleNumber(template.rules(), "paymentRoomCardType", 0));
        cfg.put("clubWinnerPayConsume", ruleNumber(template.rules(), "clubWinnerPayConsume", 0));
        cfg.put("dataJsonCfg", template.rules());
        row.put("bRoomConfigure", cfg);
        row.put("configId", template.index());
        row.put("gameIndex", template.index());
        String gameCode = gameCode(template);
        row.put("gameType", gameCode);
        row.put("gameCode", gameCode);
        row.put("gameId", gameNumber(gameCode));
        row.put("roomCount", state.tables().stream().filter(table -> table.templateId().equals(template.id())).count());
        row.put("status", setting(state, "templateStatus." + template.index(), 0));
        row.put("roomName", template.name());
        return row;
    }

    private Map<String, Object> groupingRow(JdbcClubService.State state, JdbcClubService.GroupingState group) {
        return Map.of("groupingId", group.id(), "groupingSize", group.playerIds().size(),
                "playerList", group.playerIds().stream().filter(state.members()::containsKey).map(this::profile).toList());
    }

    private java.util.stream.Stream<JdbcClubService.LedgerState> clubCentMatchingLedger(JdbcClubService.State state, long pid) {
        return state.ledger().stream().filter(row -> pid <= 0 || row.playerId() == pid);
    }

    private List<Map<String, Object>> clubCentDynamicRows(JdbcClubService.State state, long pid) {
        // CClubDynamic combines these rows with applications and then sorts.
        // Its pre-existing order of materialization/pagination is unchanged.
        return clubCentMatchingLedger(state, pid)
                .map(row -> clubCentDynamicRow(state, row)).toList();
    }

    private Map<String, Object> clubCentDynamicRow(JdbcClubService.State state, JdbcClubService.LedgerState row) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("execType", row.amount().signum() >= 0 ? 114 : 115);
        item.put("createTime", row.createdAt().toString());
        item.put("time", row.createdAt().toString());
        item.put("pid", row.playerId());
        item.put("playerName", profile(row.playerId()).get("name"));
        item.put("execPid", ownerId(state));
        item.put("execName", profile(ownerId(state)).get("name"));
        item.put("value", row.amount());
        item.put("clubCent", row.amount());
        item.put("id", row.businessKey());
        item.put("winLoseValue", row.amount());
        item.put("consumeValue", 0);
        item.put("eliminatePoint", 0);
        item.put("pidCurValue", decimal(extra(state, row.playerId()).clubCent()));
        return item;
    }

    private Map<String, Object> tableRow(JdbcClubService.State state, JdbcClubService.TableState table) {
        JdbcClubService.TemplateState template = state.templates().stream().filter(item -> item.id().equals(table.templateId())).findFirst()
                .orElse(new JdbcClubService.TemplateState(table.templateId(), table.displayName(), "0", "{}", 0));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("roomId", numberText(table.id()));
        row.put("roomKey", table.id());
        String gameCode = gameCode(template);
        row.put("gameId", gameNumber(gameCode));
        row.put("gameCode", gameCode);
        row.put("gameName", gameCode);
        row.put("roomName", table.displayName());
        row.put("templateCode", template.id());
        putTemplateDeskColor(row, template);
        row.put("setId", 0);
        row.put("setCount", ruleNumber(template.rules(), "setCount", 0));
        row.put("playerNum", ruleNumber(template.rules(), "playerNum", 0));
        row.put("posList", List.of());
        row.put("state", table.status());
        return row;
    }

    private static boolean visibleProjectedDesk(String status) {
        // A legacy TableState without an authoritative occupied seat is not a terminal desk.
        return "OPEN".equals(status) || "PLAYING".equals(status);
    }

    private List<Map<String, Object>> queryHallClubRooms(long clubId) {
        try (Connection connection = source.getConnection()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            boolean retention = clubTerminalSeatSchema(connection);
            String current = "h.state IN ('OPEN','PLAYING') AND NOT COALESCE(("
                    + "JSON_EXTRACT(s.state_payload,'$.state.finished')=true AND JSON_EXTRACT(s.state_payload,'$.roundScored')=true "
                    + "AND CAST(JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roundNo')) AS UNSIGNED)>="
                    + "CAST(JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roundLimit')) AS UNSIGNED)),FALSE)";
            if (retention) current = "(" + current + " AND NOT EXISTS(SELECT 1 FROM aoo_hall_chengdu_rematch_intent i"
                    + " WHERE i.target_room_id=h.room_id AND i.expires_at IS NULL)) OR (h.state='DISSOLVED'"
                    + " AND EXISTS(SELECT 1 FROM aoo_hall_club_terminal_seat v WHERE v.display_room_id=h.room_id AND v.released_at IS NULL)"
                    + " AND (h.updated_at>? OR EXISTS(SELECT 1 FROM aoo_hall_chengdu_rematch_intent i"
                    + " WHERE i.source_room_id=h.room_id AND i.expires_at IS NULL)))";
            String sql = "SELECT h.room_id,h.game_id,h.play_version,h.state,h.club_template_code,h.rules_json,h.updated_at "
                    + "FROM aoo_hall_room h LEFT JOIN aoo_room_snapshot s ON s.room_id=h.room_id "
                    + "WHERE h.club_id=? AND (" + current + ") ORDER BY h.updated_at DESC,h.room_id DESC LIMIT 200";
            try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setLong(1, clubId);
            if (retention) query.setTimestamp(2, java.sql.Timestamp.from(clock.instant().minusSeconds(30)));
            List<Map<String, Object>> out = new ArrayList<>();
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("roomId", rows.getLong("room_id"));
                    row.put("roomKey", rows.getLong("room_id"));
                    row.put("gameId", rows.getLong("game_id"));
                    row.put("gameName", String.valueOf(rows.getLong("game_id")));
                    row.put("templateCode", Objects.toString(rows.getString("club_template_code"), ""));
                    row.put("roomName", Objects.toString(rows.getString("club_template_code"), "俱乐部房间"));
                    row.put("setId", 0);
                    Map<String, Object> rules;
                    try { rules = json.readValue(Objects.toString(rows.getString("rules_json"), "{}"), Map.class); }
                    catch (Exception ignored) { rules = Map.of(); }
                    row.put("setCount", numberValue(rules.getOrDefault("roundCount", rules.getOrDefault("setCount", 0))));
                    row.put("playerNum", numberValue(rules.getOrDefault("playerCount", rules.getOrDefault("playerNum", 0))));
                    // Project display fields from this room's saved rules, never a mutable template
                    // or the complete rules payload. Missing descriptions remain absent.
                    Object description = rules.get("ruleDescription");
                    if (description instanceof String text && !text.isBlank()) {
                        row.put("ruleDescription", text);
                    }
                    Map<String, Object> roomCfg = new LinkedHashMap<>();
                    // A running desk retains its locked gameplay value even after the template is edited.
                    if (rows.getLong("game_id")==ChengduMahjongBaseScore.GAME_ID
                            && rules.get("scoreScale") instanceof Number scale && scale.intValue()==100
                            && rules.get("baseScore") instanceof Number minor && minor.longValue()>0) {
                        BigDecimal display=BigDecimal.valueOf(minor.longValue(),2);
                        row.put("baseScore",display);
                        roomCfg.put("baseScore",display);
                    }
                    for (String field : List.of("playerCount", "playerNum", "roundCount", "setCount",
                            "paymentRoomCardType", "clubWinnerPayConsume")) {
                        Object value = rules.get(field);
                        if (value != null) roomCfg.put(field, value);
                    }
                    roomCfg.putIfAbsent("playerNum", row.get("playerNum"));
                    roomCfg.putIfAbsent("setCount", row.get("setCount"));
                    row.put("roomCfg", roomCfg);
                    long roomId = rows.getLong("room_id");
                    boolean terminal = "DISSOLVED".equals(rows.getString("state"));
                    List<Map<String,Object>> positions = terminal ? new ArrayList<>() : queryHallRoomPositions(connection, roomId);
                    if (retention) appendClubTerminalPositions(connection, roomId, numberValue(row.get("playerNum")), positions);
                    if (terminal && positions.isEmpty()) continue; // release could have committed after the list query
                    row.put("posList", positions);
                    row.put("state", terminal ? "AWAITING_CONTINUE" : rows.getString("state"));
                    row.put("playVersion", rows.getString("play_version"));
                    out.add(row);
                }
            }
            connection.commit();
            return out;
            }
        } catch (SQLException failure) {
            if (missingTable(failure)) return List.of();
            throw new IllegalStateException("club room projection query failed", failure);
        }
    }

    private boolean clubTerminalSeatSchema(Connection connection) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("SELECT 1 FROM aoo_hall_club_terminal_seat WHERE 1=0");
             ResultSet ignored = query.executeQuery()) { return true; }
        catch (SQLException failure) { if (missingTable(failure)) return false; throw failure; }
    }

    void appendClubTerminalPositions(Connection connection, long room, int capacity,
                                     List<Map<String,Object>> positions) throws SQLException {
        int max = capacity >= 2 && capacity <= 4 ? capacity : 4;
        Set<Integer> occupied = new HashSet<>();
        Set<Long> accounts = new HashSet<>();
        for (var position : positions) {
            occupied.add(numberValue(position.get("pos")));
            if (position.get("pid") instanceof Number id) accounts.add(id.longValue());
        }
        try (var query = connection.prepareStatement("""
                SELECT source_room_id,account_id,seat_no FROM aoo_hall_club_terminal_seat
                WHERE display_room_id=? AND released_at IS NULL ORDER BY seat_no,source_room_id,account_id
                """)){
            query.setLong(1,room);
            try(var rows=query.executeQuery()){
                while(rows.next()){
                    long account=rows.getLong(2);
                    if(account<=0 || !accounts.add(account))continue;
                    int seat=rows.getInt(3);
                    if(seat<0 || seat>=max || occupied.contains(seat)){
                        seat=0;
                        while(seat<max && occupied.contains(seat))seat++;
                    }
                    if(seat==max)continue;
                    occupied.add(seat);
                    var item=new LinkedHashMap<String,Object>();
                    item.put("pid",account);item.put("pos",seat);
                    var identity = profile(account);
                    item.put("name",identity.get("name"));
                    item.put("headImageUrl",identity.get("headImageUrl"));
                    item.put("heldSourceRoomId",rows.getLong(1));
                    positions.add(item);
                }
            }
        }
        positions.sort(Comparator.comparingInt(item -> numberValue(item.get("pos"))));
    }

    List<Map<String, Object>> queryHallRoomPositions(Connection connection, long roomId) throws SQLException {
        // A voluntary wait-room exit commits Hall membership without rewriting
        // the gameplay snapshot. Match its seated players against current JOINED
        // Hall rows; neither observers nor departed snapshot entries are seats.
        String sql = "SELECT s.state_payload,m.account_id,m.seat_no FROM aoo_room_snapshot s "
                + "JOIN aoo_hall_room_member m ON m.room_id=s.room_id AND m.status='JOINED' WHERE s.room_id=?";
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setLong(1, roomId);
            try (ResultSet rows = query.executeQuery()) {
                List<Map<String, Object>> positions = new ArrayList<>();
                if (!rows.next()) return positions;
                Map<String, Object> snapshot;
                try { snapshot = json.readValue(Objects.toString(rows.getString("state_payload"), "{}"), Map.class); }
                catch (Exception ignored) { return positions; }
                if (!(snapshot.get("players") instanceof Map<?, ?> players)) return positions;
                do {
                    int seat = rows.getInt("seat_no");
                    if (rows.wasNull() || seat < 0) continue;
                    long pid = rows.getLong("account_id");
                    if (pid <= 0 || !Long.toString(pid).equals(String.valueOf(players.get(Integer.toString(seat))))) continue;
                    Map<String, Object> player = new LinkedHashMap<>();
                    player.put("pid", pid);
                    player.put("pos", seat);
                    var identity = profile(pid);
                    player.put("name", identity.get("name"));
                    player.put("headImageUrl", identity.get("headImageUrl"));
                    positions.add(player);
                } while (rows.next());
                positions.sort(Comparator.comparingInt(player -> numberValue(player.get("pos"))));
                return positions;
            }
        }
    }

    private static int numberValue(Object value) {
        if (value instanceof Number number) return number.intValue();
        try { return Integer.parseInt(String.valueOf(value)); }
        catch (Exception ignored) { return 0; }
    }

    private long allocateUnionSign(long actor, long clubId) {
        Set<Long> used = new LinkedHashSet<>();
        for (JdbcClubService.State state : clubs.list()) {
            long sign = setting(state, "unionSign", 0);
            if (sign > 0) used.add(sign);
        }
        for (int attempt = 0; attempt < 64; attempt++) {
            long sign = 100000 + Math.floorMod(clock.millis() + actor * 37 + clubId * 17 + attempt * 7919, 900000);
            if (!used.contains(sign)) return sign;
        }
        throw new IllegalStateException("union sign allocation failed");
    }

    private Optional<JdbcClubService.State> unionByIdentifier(long identifier) {
        return clubs.list().stream()
                .filter(state -> "ACTIVE".equals(state.status()))
                .filter(state -> setting(state, "unionId", 0) > 0)
                .filter(state -> setting(state, "unionSign", 0) == identifier
                        || setting(state, "unionId", 0) == identifier
                        || setting(state, "unionOwnerClubId", state.id()) == identifier)
                .sorted(Comparator.comparing((JdbcClubService.State state) ->
                        setting(state, "unionOwnerClubId", state.id()) == state.id()).reversed())
                .findFirst();
    }

    private Map<String, Object> unionInfo(JdbcClubService.State state) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", setting(state, "unionId", 0));
        out.put("unionId", setting(state, "unionId", 0));
        out.put("unionSign", setting(state, "unionSign", 0));
        out.put("name", text(state.settings(), "unionName", ""));
        out.put("clubId", state.id());
        out.put("ownerId", setting(state, "unionOwnerId", ownerId(state)));
        out.put("ownerClubId", setting(state, "unionOwnerClubId", state.id()));
        out.put("join", setting(state, "unionJoin", 0));
        out.put("quit", setting(state, "unionQuit", 0));
        out.put("state", setting(state, "unionState", 0));
        out.put("joinClubSameUnion", setting(state, "unionJoinClubSameUnion", 0));
        out.put("tableNum", setting(state, "unionTableNum", 0));
        out.put("unionDiamondsAttentionMinister", setting(state, "unionDiamondsAttentionMinister", 500));
        out.put("unionDiamondsAttentionAll", setting(state, "unionDiamondsAttentionAll", 200));
        out.put("unionTotalScore", setting(state, "unionTotalScore", 2000));
        out.put("matchRate", setting(state, "unionMatchRate", 0));
        out.put("outSports", setting(state, "unionOutSports", 0));
        out.put("prizeType", setting(state, "unionPrizeType", 2));
        out.put("ranking", setting(state, "unionRanking", 0));
        out.put("value", setting(state, "unionValue", 0));
        out.put("skinTable", setting(state, "skinTable", -1));
        out.put("skinBackColor", setting(state, "skinBackColor", -1));
        return out;
    }

    private Map<String, Object> unionMemberRow(JdbcClubService.State state, long actor, int postType) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("clubId", state.id());
        row.put("clubSign", state.id());
        row.put("clubName", state.name());
        row.put("createId", ownerId(state));
        row.put("createName", profile(ownerId(state)).get("name"));
        row.put("unionPostType", postType);
        row.put("clubCent", memberClubCent(state, actor));
        row.put("alivePoint", extra(state, actor).eliminatePoint());
        row.put("status", 4);
        row.put("createTime", clock.instant().toString());
        return row;
    }

    private List<Map<String, Object>> withUnionMember(Object value, JdbcClubService.State club, long actor, int postType) {
        List<Map<String, Object>> rows = copyObjectRows(value, club.id());
        rows.add(unionMemberRow(club, actor, postType));
        return List.copyOf(rows);
    }

    private List<Map<String, Object>> withUnionApplication(Object value, JdbcClubService.State club, long actor) {
        List<Map<String, Object>> rows = copyObjectRows(value, club.id());
        Map<String, Object> row = unionMemberRow(club, actor, 1);
        row.put("status", 1);
        rows.add(row);
        return List.copyOf(rows);
    }

    private List<Map<String, Object>> copyObjectRows(Object value, long excludedClubId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (value instanceof Iterable<?> existing) {
            for (Object item : existing) {
                if (!(item instanceof Map<?, ?> raw)) continue;
                if (rawNumber(raw, "clubId", 0) == excludedClubId) continue;
                Map<String, Object> copy = new LinkedHashMap<>();
                raw.forEach((key, rowValue) -> { if (key != null) copy.put(String.valueOf(key), rowValue); });
                rows.add(copy);
            }
        }
        return rows;
    }

    private void copyUnionSettings(JdbcClubService.State source, Map<String, Object> target) {
        target.put("unionId", setting(source, "unionId", 0));
        target.put("unionSign", setting(source, "unionSign", 0));
        target.put("unionName", text(source.settings(), "unionName", ""));
        target.put("unionOwnerId", setting(source, "unionOwnerId", ownerId(source)));
        target.put("unionOwnerClubId", setting(source, "unionOwnerClubId", source.id()));
        target.put("unionJoin", setting(source, "unionJoin", 0));
        target.put("unionQuit", setting(source, "unionQuit", 0));
        target.put("unionTotalScore", setting(source, "unionTotalScore", 2000));
        target.put("unionMatchRate", setting(source, "unionMatchRate", 0));
        target.put("unionOutSports", setting(source, "unionOutSports", 0));
        target.put("unionPrizeType", setting(source, "unionPrizeType", 2));
        target.put("unionRanking", setting(source, "unionRanking", 0));
        target.put("unionValue", setting(source, "unionValue", 0));
        target.put("unionState", setting(source, "unionState", 0));
    }

    private int unionPostType(JdbcClubService.State state, long actor) {
        long unionId = setting(state, "unionId", 0);
        if (unionId <= 0) return -1;
        long ownerClubId = setting(state, "unionOwnerClubId", state.id());
        long unionOwner = setting(state, "unionOwnerId", ownerId(state));
        if (state.id() == ownerClubId && actor == unionOwner) return 3;
        if (ownerId(state) == actor) return 1;
        return 0;
    }

    private JdbcClubService.State initializeUnionTemplateBoundary(
            JdbcClubService.State current, long actor, String requestId) {
        int boundary = current.templates().stream().mapToInt(JdbcClubService.TemplateState::index)
                .max().orElse(0);
        return clubs.update(key(requestId, "union.template-boundary"), current.id(), state -> {
            requireManager(state, actor);
            if (state.settings().containsKey("unionTemplateStartIndex")) return state;
            Map<String, Object> settings = new LinkedHashMap<>(state.settings());
            settings.put("unionTemplateStartIndex", boundary);
            return JdbcClubService.copy(state, state.name(), state.status(), state.members(),
                    state.templates(), state.tables(), state.invites(), state.records(), state.ledger(),
                    settings, state.applications(), state.memberExtras(), state.groupings(),
                    state.roomBans(), state.viewedRooms());
        });
    }

    /**
     * 联盟模板和升级前的亲友圈模板共用持久化聚合，但使用不可回退的序号边界隔离。
     * 这样升级不会删改亲友圈历史数据，联盟大厅与房间管理也不会泄漏旧桌子。
     */
    private List<JdbcClubService.TemplateState> unionTemplates(JdbcClubService.State state) {
        long unionId = setting(state, "unionId", 0);
        String scope = unionTemplateScope(unionId);
        int currentMaximum = state.templates().stream().mapToInt(JdbcClubService.TemplateState::index)
                .max().orElse(0);
        int boundary = (int) setting(state, "unionTemplateStartIndex", currentMaximum);
        return state.templates().stream().filter(template -> {
            String stored = text(state.settings(), templateScopeKey(template.index()), "");
            return stored.isBlank() ? template.index() > boundary : stored.equals(scope);
        }).toList();
    }

    /** Club and every alliance generation retain independent template projections. */
    private List<JdbcClubService.TemplateState> clubTemplates(JdbcClubService.State state) {
        int boundary = (int) setting(state, "unionTemplateStartIndex", Integer.MAX_VALUE);
        return state.templates().stream().filter(template -> {
            String stored = text(state.settings(), templateScopeKey(template.index()), "");
            return stored.isBlank() ? template.index() <= boundary : stored.equals("CLUB");
        }).toList();
    }

    private JdbcClubService.State markTemplateScope(JdbcClubService.State state, long actor,
            String requestId, int templateIndex, String scope) {
        return clubs.update(key(requestId, "template-scope." + templateIndex), state.id(), current -> {
            requireManager(current, actor);
            Map<String, Object> settings = new LinkedHashMap<>(current.settings());
            settings.put(templateScopeKey(templateIndex), scope);
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(),
                    current.templates(), current.tables(), current.invites(), current.records(), current.ledger(),
                    settings, current.applications(), current.memberExtras(), current.groupings(),
                    current.roomBans(), current.viewedRooms());
        });
    }

    private static String templateScopeKey(int templateIndex) {
        return "templateScope." + templateIndex;
    }

    private static String unionTemplateScope(long unionId) {
        return "UNION:" + unionId;
    }

    private List<JdbcClubService.TemplateState> enabledUnionTemplates(JdbcClubService.State state) {
        return unionTemplates(state).stream()
                .filter(template -> setting(state, "templateStatus." + template.index(), 0) == 0)
                .toList();
    }

    private List<JdbcClubService.TemplateState> enabledTemplates(JdbcClubService.State state) {
        return clubTemplates(state).stream()
                .filter(template -> setting(state, "templateStatus." + template.index(), 0) == 0).toList();
    }

    private JdbcClubService.State requireMember(long clubId, long actor) {
        return requireMember(clubs.get(clubId), actor);
    }

    private long nonNegativeLong(Map<String, Object> payload, String field, long fallback) {
        long value = number(payload, field, fallback);
        if (value < 0) throw new IllegalArgumentException(field + " must be non-negative");
        return value;
    }

    private JdbcClubService.State requireMember(JdbcClubService.State state, long actor) {
        if (!"ACTIVE".equals(state.status()) || !state.members().containsKey(actor)) throw new SecurityException("active club membership required");
        return state;
    }

    private void requireManager(JdbcClubService.State state, long actor) {
        requireMember(state, actor);
        String role = state.members().get(actor);
        if (!"OWNER".equals(role) && !"ADMIN".equals(role) && !"MANAGER".equals(role)) throw new SecurityException("manager required");
    }

    private long ownerId(JdbcClubService.State state) {
        return state.members().entrySet().stream().filter(entry -> "OWNER".equals(entry.getValue())).mapToLong(Map.Entry::getKey).findFirst().orElse(0);
    }

    private int ministerCode(String role) {
        if ("OWNER".equals(role)) return 2;
        if ("ADMIN".equals(role) || "MANAGER".equals(role)) return 1;
        return 0;
    }

    private JdbcClubService.MemberExtraState extra(JdbcClubService.State state, long pid) {
        JdbcClubService.MemberExtraState value = state.memberExtras().get(pid);
        if (value == null) return new JdbcClubService.MemberExtraState("", false, 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0);
        return value;
    }

    private Map<String, Object> profile(long pid) {
        if (pid <= 0) return Map.of();
        Map<String, Object> row = queryProfile(pid);
        if (!row.isEmpty()) return row;
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("pid", pid);
        fallback.put("id", pid);
        fallback.put("name", "玩家" + pid);
        fallback.put("nickName", "玩家" + pid);
        fallback.put("iconUrl", "");
        fallback.put("headImageUrl", "");
        return fallback;
    }

    private Map<String, Object> queryProfile(long pid) {
        String sql = "SELECT i.account_id player_id,p.nickname,p.avatar_asset_id avatar_url,p.gender_code,i.normalized_value display_id "
                + "FROM aoo_account_identity i LEFT JOIN player_profile p ON p.player_id=i.account_id "
                + "WHERE i.account_id=? AND i.identity_type='DISPLAY_ID' AND i.status='ACTIVE'";
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement(sql)) {
            query.setLong(1, pid);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return Map.of();
                String name = rows.getString("nickname");
                Map<String, Object> out = new LinkedHashMap<>();
                String displayId = rows.getString("display_id");
                out.put("pid", pid);
                out.put("id", pid);
                out.put("accountId", pid);
                out.put("displayId", displayId == null || displayId.isBlank() ? Long.toString(pid) : displayId);
                out.put("name", name == null || name.isBlank() ? "玩家" + pid : name);
                out.put("nickName", out.get("name"));
                out.put("iconUrl", Objects.toString(rows.getString("avatar_url"), ""));
                out.put("headImageUrl", out.get("iconUrl"));
                out.put("sex", "MALE".equals(rows.getString("gender_code")) ? 1 : "FEMALE".equals(rows.getString("gender_code")) ? 2 : 0);
                return out;
            }
        } catch (SQLException failure) {
            if (missingTable(failure) || missingColumn(failure)) return Map.of();
            throw new IllegalStateException("player profile query failed", failure);
        }
    }

    private long currencyBalance(long playerId, String currency) {
        String sql = "SELECT balance FROM aoo_currency_balance WHERE player_id=? AND currency=? AND currency_scope_id=0";
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement(sql)) {
            query.setLong(1, playerId);
            query.setString(2, currency);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("currency balance query failed", failure);
        }
    }

    private long clubId(Map<String, Object> payload) {
        long id = number(payload, "clubId", number(payload, "id", number(payload, "clubID", 0)));
        if (id <= 0) throw new IllegalArgumentException("clubId is required");
        return id;
    }

    private String key(String requestId, String action) {
        String id = requestId == null || requestId.isBlank() ? UUID.randomUUID().toString() : requestId;
        return "legacy-wss:" + action + ":" + id;
    }

    private long setting(JdbcClubService.State state, String name, long fallback) {
        return number(state.settings(), name, fallback);
    }

    private static Map<String, Object> section(long id, long begin, long end, long value) {
        return Map.of("unionSectionId", id, "beginValue", begin, "endValue", end, "allowShareToValue", value, "shareToSelfValue", value);
    }

    private static Map<String, Object> competitionTime(int type, String name, Instant start) {
        return Map.of("type", type, "name", name, "beginTime", start.toString());
    }

    private static <T> List<T> page(List<T> rows, int page) {
        int from = Math.min(rows.size(), Math.max(0, page - 1) * PAGE_SIZE);
        return rows.subList(from, Math.min(rows.size(), from + PAGE_SIZE));
    }

    private static int pages(int size) {
        return Math.max(1, (size + PAGE_SIZE - 1) / PAGE_SIZE);
    }

    private static long number(Map<String, ?> map, String key, long fallback) {
        Object value = map.get(key);
        if (value instanceof Number number) return number.longValue();
        if (value instanceof String text && !text.isBlank()) {
            try { return Long.parseLong(text.trim()); }
            catch (NumberFormatException ignored) { return fallback; }
        }
        return fallback;
    }

    private static long rawNumber(Map<?, ?> map, String key, long fallback) {
        Object value = map.get(key);
        if (value instanceof Number number) return number.longValue();
        if (value instanceof String text && !text.isBlank()) {
            try { return Long.parseLong(text.trim()); }
            catch (NumberFormatException ignored) { return fallback; }
        }
        return fallback;
    }

    private static String text(Map<String, ?> map, String key, String fallback) {
        Object value = map.get(key);
        return value == null ? fallback : String.valueOf(value);
    }

    private static BigDecimal decimal(Object value) {
        if (value == null) return BigDecimal.ZERO;
        if (value instanceof BigDecimal decimal) return decimal;
        if (value instanceof Number number) return BigDecimal.valueOf(number.doubleValue());
        try { return new BigDecimal(String.valueOf(value)); }
        catch (NumberFormatException ignored) { return BigDecimal.ZERO; }
    }

    private static Set<Long> numbers(Object value) {
        if (!(value instanceof Iterable<?> items)) return Set.of();
        Set<Long> out = new LinkedHashSet<>();
        for (Object item : items) {
            if (item instanceof Number number) out.add(number.longValue());
            else if (item != null) try { out.add(Long.parseLong(String.valueOf(item))); }
            catch (NumberFormatException ignored) { }
        }
        return out;
    }

    private int ruleNumber(String rules, String key, int fallback) {
        if (rules == null || rules.isBlank()) return fallback;
        try {
            Object raw = json.readValue(rules, Map.class).get(key);
            if (raw instanceof Number number) return number.intValue();
            if (raw instanceof String text && !text.isBlank()) return Integer.parseInt(text);
        } catch (Exception ignored) { }
        return fallback;
    }

    private String ruleText(String rules, String key, String fallback) {
        if (rules == null || rules.isBlank()) return fallback;
        try {
            Object raw = json.readValue(rules, Map.class).get(key);
            if (raw != null && !String.valueOf(raw).isBlank()) return String.valueOf(raw);
        } catch (Exception ignored) { }
        return fallback;
    }

    private String gameCode(JdbcClubService.TemplateState template) {
        return ruleText(template.rules(), "gameCode", template.game());
    }

    private static long gameNumber(String game) {
        if (game == null || game.isBlank()) return 0;
        try { return Long.parseLong(game); }
        catch (NumberFormatException ignored) {
            String canonical = game.strip().toUpperCase(Locale.ROOT);
            var current = GameIdentityPolicy.currentByCode(canonical);
            if (current.isPresent()) return current.get().gameId();
            if (canonical.matches("^[A-Z]+\\d{3}$")) return Long.parseLong(canonical.replaceFirst("^[A-Z]+", ""));
            return 0;
        }
    }

    private static long numberText(String value) {
        try { return Long.parseLong(value); }
        catch (Exception ignored) { return 0; }
    }

    private static boolean missingTable(SQLException e) {
        String state = e.getSQLState();
        String message = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
        return "42S02".equals(state) || "42102".equals(state) || message.contains("table") && message.contains("not found");
    }

    private static boolean missingColumn(SQLException e) {
        String state = e.getSQLState();
        String message = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
        return "42S22".equals(state) || "42122".equals(state) || message.contains("column") && message.contains("not found");
    }
}
