package com.tokenhub.billing;

import com.tokenhub.entity.RequestTicket;
import com.tokenhub.mapper.ModelPricingMapper;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.upstream.AttemptRecorder;
import com.tokenhub.upstream.UpstreamCaller;
import com.tokenhub.upstream.UpstreamResult;
import java.math.BigDecimal;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The stop acknowledges a finished stream, not a debit. The row lock serializes evidence, expiry,
 * recovery and workers on other gateways. No network I/O here.
 */
@Service
public class StopSettlements {
    private final StopSettlementRepository repository;
    private final RequestTicketMapper tickets;
    private final ModelPricingMapper prices;
    private final AttemptRecorder recorder;
    private final CostCalculator calculator;
    private final SettlementService wallet;
    private final int seconds;
    private final ProviderMetering metering;

    public StopSettlements(
            StopSettlementRepository repository,
            RequestTicketMapper tickets,
            ModelPricingMapper prices,
            AttemptRecorder recorder,
            CostCalculator calculator,
            SettlementService wallet,
            @Value("${tokenhub.settlement.wait-seconds:120}") int seconds,
            ProviderMetering metering) {
        this.metering = metering;
        if (seconds < 1 || seconds > 86400)
            throw new IllegalArgumentException("invalid settlement wait");
        this.repository = repository;
        this.tickets = tickets;
        this.prices = prices;
        this.recorder = recorder;
        this.calculator = calculator;
        this.wallet = wallet;
        this.seconds = seconds;
    }

    @Transactional
    public boolean stage(
            UpstreamCaller.Opened call,
            int delivered,
            int input,
            int output,
            UpstreamResult report) {
        return stage(call, delivered, input, output, report, false);
    }

    @Transactional
    public boolean stage(
            UpstreamCaller.Opened call,
            int delivered,
            int input,
            int output,
            UpstreamResult report,
            boolean bpe) {
        var attempt = call.attempt();
        var strategy = metering.forModel(attempt.getUpstreamModel());
        String rid = attempt.getRequestId();
        var ticket = tickets.lock(rid);
        if (ticket == null
                || !"IN_FLIGHT".equals(ticket.getState())
                || !"STOPPING".equals(ticket.getStateReason())) return false;
        if (input < 0
                || input > ticket.getInputBytes()
                || output < 1
                || delivered <= 0
                || (!bpe && output > delivered)
                || (bpe && strategy.captureLimit() == 0))
            throw new IllegalArgumentException("invalid fallback units");

        if (report == null) {
            attempt.setErrorMessage(call.stream().partialUsageNote());
            recorder.stopped(attempt, "CLIENT_STOP");
        } else {
            recorder.stoppedWithReport(attempt, "CLIENT_STOP", call.selected().route(), report);
        }
        boolean receipt =
                report != null
                        && report.promptTokens() >= 0
                        && report.completionTokens() > 0
                        && report.completionTokens() <= ticket.getMaxOutputTokens();
        repository.stage(
                rid,
                attempt.getAttemptId(),
                input,
                Math.min(output, ticket.getMaxOutputTokens()),
                receipt,
                bpe,
                strategy.cachedInputPrice(),
                delivered,
                seconds);
        return !receipt || resolve(rid);
    }

    /** One order per transaction. A worker crash leaves the durable row eligible again. */
    @Transactional
    public boolean resolve(String rid) {
        RequestTicket ticket = tickets.lock(rid);
        if (ticket == null
                || !"IN_FLIGHT".equals(ticket.getState())
                || !"AWAITING_USAGE".equals(ticket.getStateReason())) return false;
        var row = repository.lockEvidence(rid);
        String evidence = row.kind();
        if (evidence == null && !row.expired()) return false;
        var price = prices.selectById(ticket.getPricingId());
        if (price == null || !Objects.equals(price.getModelId(), ticket.getModelId()))
            throw new IllegalStateException("missing pricing snapshot");

        String rule, source;
        Integer input, output;
        BigDecimal amount;
        if ("TOTAL".equals(evidence)) {
            int total = row.totalTokens();
            input = output = null;
            source = "ESTIMATED";
            rule = "STOP_TOTAL";
            amount = calculator.cost(total, 0, price).min(calculator.cost(0, total, price));
        } else {
            if (evidence == null) {
                input = row.fallbackInput();
                output = row.fallbackOutput();
                source = "ESTIMATED";
                rule = row.tokenized() ? "STOP_BPE" : "STOP_TEXT";
            } else {
                boolean receipt = "RECEIPT".equals(evidence);
                input = receipt ? row.receiptInput() : row.statementInput();
                output = receipt ? row.receiptOutput() : row.statementOutput();
                source = "REPORTED";
                rule = receipt ? "STOP_RECEIPT" : "STOP_STATEMENT";
            }
            if (input == null
                    || input < 0
                    || output == null
                    || output <= 0
                    || output > ticket.getMaxOutputTokens())
                throw new IllegalStateException("invalid stopped usage");
            amount = calculator.cost(input, output, price);
            Integer hit = row.cachedInput();
            BigDecimal rate = row.cachedPrice();
            if ("STOP_STATEMENT".equals(rule) && hit != null && rate != null) {
                if (hit < 0 || hit > input) throw new IllegalStateException("invalid cache count");
                BigDecimal discount =
                        price.getInputPerMillion().subtract(rate).max(BigDecimal.ZERO);
                amount =
                        amount.subtract(
                                discount.multiply(BigDecimal.valueOf(hit)).movePointLeft(6));
            }
        }
        repository.complete(rid, source, rule, input, output);
        wallet.debitStopped(ticket, amount);
        return true;
    }
}
