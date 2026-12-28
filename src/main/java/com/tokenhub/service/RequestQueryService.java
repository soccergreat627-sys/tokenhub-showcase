package com.tokenhub.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.common.BizException;
import com.tokenhub.config.DemoMode;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.entity.LlmModel;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.entity.User;
import com.tokenhub.mapper.LedgerMapper;
import com.tokenhub.mapper.LlmModelMapper;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.mapper.UpstreamAttemptMapper;
import com.tokenhub.mapper.UpstreamProviderMapper;
import com.tokenhub.mapper.UserMapper;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 给管理员看的请求记录。先查一页请求单，再按 id 批量去配成员名、模型名、实收和调用次数，不在循环里查库。 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
@RequiredArgsConstructor
public class RequestQueryService {

    private static final Set<String> STATES = Set.of("RESERVED", "IN_FLIGHT", "SUCCEEDED", "FAILED");

    private final RequestTicketMapper ticketMapper;
    private final UpstreamAttemptMapper attemptMapper;
    private final LedgerMapper ledgerMapper;
    private final UserMapper userMapper;
    private final LlmModelMapper modelMapper;
    private final UpstreamProviderMapper providerMapper;
    private final UsageHistory usage;
    private final DemoMode demo;

    public record Row(Long id, String requestId, Long userId, String username, String model, String state, String stateReason,
                      String hold, String charged, int attempts, OffsetDateTime createdAt, OffsetDateTime finishedAt,
                      boolean stream, String usageSource, Integer deliveredTokens, String estimateRule,
                      OffsetDateTime settleBy, Integer totalOnlyTokens) {}

    public record Page(List<Row> items, Long nextCursor) {}

    public record AttemptRow(int attemptNo, String attemptId, String provider, String upstreamModel, String state,
                             Integer httpStatus, String errorType, String errorMessage,
                             Integer promptTokens, Integer completionTokens, String cost,
                             OffsetDateTime startedAt, OffsetDateTime endedAt, String cancellationMode,
                             String settledCost, String costSource) {}

    public record Detail(Long id, String requestId, Long userId, String username, String model, String state, String stateReason,
                         String hold, String charged, Long pricingId, Integer inputBytes, Integer maxOutputTokens, String idempotencyKey,
                         OffsetDateTime createdAt, OffsetDateTime finishedAt, List<AttemptRow> attemptList,
                         boolean stream, String usageSource, Integer estPromptTokens, Integer deliveredTokens,
                         OffsetDateTime firstContentAt, OffsetDateTime lastCheckpointAt, Integer billedOutputTokens, Integer billedInputTokens, String estimateRule,
                         OffsetDateTime settleBy, Integer totalOnlyTokens) {}

    /** 新的在前，游标是上一页最后一张单的 id。 */
    public Page list(String state, Long cursor, int size) {
        return list(state,cursor,size,false);
    }

    public Page list(String state, Long cursor, int size, boolean includeFixtures) {
        if (state != null && !STATES.contains(state)) {
            throw BizException.badRequest("INVALID_STATE", "state must be one of " + STATES);
        }
        var where = new LambdaQueryWrapper<RequestTicket>();
        if (!includeFixtures && demo.localOnly()) {
            var tester = userMapper.selectOne(new LambdaQueryWrapper<User>().select(User::getId)
                    .eq(User::getUsername, DemoMode.TEST_USER));
            if (tester != null) where.ne(RequestTicket::getUserId, tester.getId());
            var fixtures = modelMapper.selectList(new LambdaQueryWrapper<LlmModel>().select(LlmModel::getId)
                    .in(LlmModel::getName, DemoMode.FIXTURE_MODELS)).stream().map(LlmModel::getId).toList();
            if (!fixtures.isEmpty()) where.and(w -> w.isNull(RequestTicket::getModelId)
                    .or().notIn(RequestTicket::getModelId, fixtures));
            if (!demo.archived().isEmpty()) where.notIn(RequestTicket::getRequestId, demo.archived());
        }
        List<RequestTicket> tickets = ticketMapper.selectList(where
                .eq(state != null, RequestTicket::getState, state)
                .lt(cursor != null, RequestTicket::getId, cursor)
                .orderByDesc(RequestTicket::getId)
                .last("LIMIT " + size));
        if (tickets.isEmpty()) {
            return new Page(List.of(), null);
        }
        Map<Long, String> usernames = usernames(tickets);
        Map<Long, String> models = modelNames(tickets);
        Map<String, BigDecimal> charges = charges(tickets);
        Map<String, Long> attempts = attemptMapper.selectList(new LambdaQueryWrapper<UpstreamAttempt>()
                        .select(UpstreamAttempt::getRequestId)
                        .in(UpstreamAttempt::getRequestId, tickets.stream().map(RequestTicket::getRequestId).toList()))
                .stream().collect(Collectors.groupingBy(UpstreamAttempt::getRequestId, Collectors.counting()));
        Map<String, Integer> totals = usage.totalOnlyTokens(tickets);
        List<Row> rows = tickets.stream().map(t -> new Row(t.getId(), t.getRequestId(), t.getUserId(), usernames.get(t.getUserId()),
                models.get(t.getModelId()), t.getState(), t.getStateReason(), t.getHoldAmount().toPlainString(),
                plain(charges.get(t.getRequestId())), attempts.getOrDefault(t.getRequestId(), 0L).intValue(),
                utc(t.getCreatedAt()), utc(t.getFinishedAt()), t.getIsStream(), t.getUsageSource(), t.getDeliveredTokens(),
                t.getEstimateRule(), utc(t.getSettleBy()), totals.get(t.getRequestId()))).toList();
        return new Page(rows, tickets.size() == size ? tickets.getLast().getId() : null);
    }

    private final SupplierAccounting accounting;

    public Detail detail(String requestId) {
        RequestTicket t = ticketMapper.selectOne(new LambdaQueryWrapper<RequestTicket>().eq(RequestTicket::getRequestId, requestId));
        if (t == null) {
            throw BizException.notFound("REQUEST_NOT_FOUND", "request not found: " + requestId);
        }
        List<RequestTicket> one = List.of(t);
        List<UpstreamAttempt> attempts = attemptMapper.selectList(new LambdaQueryWrapper<UpstreamAttempt>()
                .eq(UpstreamAttempt::getRequestId, requestId)
                .orderByAsc(UpstreamAttempt::getAttemptNo));
        Map<Long, String> providers = attempts.isEmpty() ? Map.of()
                : providerMapper.selectByIds(attempts.stream().map(UpstreamAttempt::getProviderId).distinct().toList())
                        .stream().collect(Collectors.toMap(UpstreamProvider::getId, UpstreamProvider::getName));
        var statements = accounting.byRequest(requestId);
        List<AttemptRow> rows = attempts.stream().map(a -> new AttemptRow(a.getAttemptNo(), a.getAttemptId(),
                providers.getOrDefault(a.getProviderId(), "?"), a.getUpstreamModel(), a.getState(), a.getHttpStatus(),
                a.getErrorType(), a.getErrorMessage(), a.getPromptTokens(), a.getCompletionTokens(), plain(a.getCost()),
                utc(a.getStartedAt()), utc(a.getEndedAt()), a.getCancellationMode(),
                statements.containsKey(a.getAttemptId()) ? statements.get(a.getAttemptId()).amount() : plain(a.getCost()),
                statements.containsKey(a.getAttemptId()) ? statements.get(a.getAttemptId()).basis()
                        : a.getCost() == null ? "UNKNOWN" : "FAILED".equals(a.getState()) ? "NO_COST" : "REPORTED")).toList();
        return new Detail(t.getId(), t.getRequestId(), t.getUserId(), usernames(one).get(t.getUserId()), modelNames(one).get(t.getModelId()),
                t.getState(), t.getStateReason(), t.getHoldAmount().toPlainString(), plain(charges(one).get(t.getRequestId())),
                t.getPricingId(), t.getInputBytes(), t.getMaxOutputTokens(), t.getIdempotencyKey(),
                utc(t.getCreatedAt()), utc(t.getFinishedAt()), rows,
                t.getIsStream(), t.getUsageSource(), t.getEstPromptTokens(), t.getDeliveredTokens(),
                utc(t.getFirstContentAt()), utc(t.getLastCheckpointAt()), t.getBilledOutputTokens(), t.getBilledInputTokens(), t.getEstimateRule(),
                utc(t.getSettleBy()), usage.totalOnlyTokens(one).get(requestId));
    }

    private Map<Long, String> usernames(List<RequestTicket> tickets) {
        return userMapper.selectByIds(tickets.stream().map(RequestTicket::getUserId).distinct().toList())
                .stream().collect(Collectors.toMap(User::getId, User::getUsername));
    }

    private Map<Long, String> modelNames(List<RequestTicket> tickets) {
        List<Long> ids = tickets.stream().map(RequestTicket::getModelId).filter(Objects::nonNull).distinct().toList();
        return ids.isEmpty() ? Map.of() : modelMapper.selectByIds(ids).stream().collect(Collectors.toMap(LlmModel::getId, LlmModel::getName));
    }

    /** 实收 = 那条 CHARGE 流水的金额，取正数。没有流水就是没收钱。 */
    private Map<String, BigDecimal> charges(List<RequestTicket> tickets) {
        return ledgerMapper.selectList(new LambdaQueryWrapper<LedgerEntry>()
                        .eq(LedgerEntry::getEntryType, "CHARGE")
                        .in(LedgerEntry::getIdemKey, tickets.stream().map(t -> "charge:" + t.getRequestId()).toList()))
                .stream().collect(Collectors.toMap(e -> e.getIdemKey().substring("charge:".length()), e -> e.getAmount().negate()));
    }

    private static String plain(BigDecimal v) {
        return v == null ? null : v.toPlainString();
    }

    private static OffsetDateTime utc(LocalDateTime t) {
        return t == null ? null : t.atOffset(ZoneOffset.UTC);
    }
}
