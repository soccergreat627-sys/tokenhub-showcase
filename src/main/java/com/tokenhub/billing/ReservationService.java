package com.tokenhub.billing;

import com.tokenhub.common.BizException;
import com.tokenhub.common.Ulid;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.mapper.WalletMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.resilience.annotation.Retryable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ReservationService {

    private final RequestTicketMapper requestTicketMapper;
    private final WalletMapper walletMapper;
    private final com.tokenhub.job.GatewayLease lease;

    public static class DuplicateRequest extends BizException {
        public final String original;
        DuplicateRequest(String original) {
            super(org.springframework.http.HttpStatus.CONFLICT,"DUPLICATE_IDEMPOTENCY_KEY","this idempotency key was already used");
            this.original=original;
        }
    }

    /**
     * 事务 1：先插请求单，再条件预留。任何一步失败整个回滚。
     * 撞上死锁，整个事务重来，最多 3 次，隔的时间一次比一次长，再加一点随机，免得几个人又撞在一起（怎么撞上的：docs/api/03 第 3.6 节）。
     * 等锁等到超时的不重来，已经等得够久了。
     */
    @Retryable(includes = PessimisticLockingFailureException.class, excludes = CannotAcquireLockException.class,
            maxRetries = 3, delay = 20, multiplier = 2, jitter = 20)
    @Transactional
    public RequestTicket reserve(ReserveCommand cmd) {
        if (cmd.hold() == null || cmd.hold().signum() < 0) {                 // 0 可以：免费的模型
            throw BizException.badRequest("INVALID_AMOUNT", "hold must not be negative");
        }

        // Both the hold and the wallet use DECIMAL(24,12). Reject overflow and rounding before inserting.
        if (cmd.hold().compareTo(java.math.BigDecimal.TEN.pow(12)) >= 0 || cmd.hold().stripTrailingZeros().scale() > 12)
            throw BizException.badRequest("HOLD_OUT_OF_RANGE", "预留金额超出范围，请降低输出上限或核查定价");

        // ① 请求单：幂等键重复在这里就被挡住，钱包还没碰
        RequestTicket ticket = new RequestTicket();
        if(!lease.active()) throw BizException.serviceUnavailable("LEASE_LOST","gateway lease expired");
        ticket.setRequestId(Ulid.next());
        ticket.setInstanceId(lease.owner());
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                instanceof org.springframework.web.context.request.ServletRequestAttributes attrs) {
            if (cmd.stream()) ticket.setStopRef((String) attrs.getRequest().getAttribute("tokenhub.stopRef"));
            ticket.setSlotId((String)attrs.getRequest().getAttribute("tokenhub.slotId"));
        }
        ticket.setUserId(cmd.userId());
        ticket.setApiKeyId(cmd.apiKeyId());
        ticket.setIdempotencyKey(cmd.idempotencyKey());
        ticket.setHoldAmount(cmd.hold());
        ticket.setModelId(cmd.modelId());
        ticket.setPricingId(cmd.pricingId());
        ticket.setInputBytes(cmd.inputBytes());
        ticket.setMaxOutputTokens(cmd.maxOutputTokens());
        ticket.setIsStream(cmd.stream());
        ticket.setReplayEnabled(cmd.stream());
        ticket.setState("RESERVED");
        try {
            requestTicketMapper.insert(ticket);
        } catch (DuplicateKeyException e) {
            String original = cmd.idempotencyKey() == null ? null : requestTicketMapper.original(cmd.apiKeyId(),cmd.idempotencyKey());
            if (original == null) throw BizException.conflict("DUPLICATE_REFERENCE","duplicate request reference");
            throw new DuplicateRequest(original);
        }

        // ② 条件预留：够不够和扣在同一条语句里。0 行 = 不够 → 运行时异常 → 连 ① 一起回滚
        int rows = walletMapper.reserve(cmd.userId(), cmd.hold());
        if (rows != 1) {
            throw new InsufficientCreditException();
        }
        return ticket;
    }

    /** 调上游之前把单推进到 IN_FLIGHT。返回 false 表示已被别人收尾，不要再调上游。 */
    public boolean markInFlight(String requestId) {
        return requestTicketMapper.markInFlight(requestId) == 1;
    }
}