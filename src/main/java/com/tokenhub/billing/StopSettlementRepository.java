package com.tokenhub.billing;

import java.math.BigDecimal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Lock evidence only after locking requests, in the same transaction as the wallet debit. */
@Repository
public class StopSettlementRepository {
    private final JdbcTemplate db;

    public StopSettlementRepository(JdbcTemplate db) {
        this.db = db;
    }

    record Evidence(
            String kind,
            Integer fallbackInput,
            Integer fallbackOutput,
            Integer totalTokens,
            Integer receiptInput,
            Integer receiptOutput,
            Integer statementInput,
            Integer statementOutput,
            Integer cachedInput,
            BigDecimal cachedPrice,
            boolean tokenized,
            boolean expired) {}

    void stage(
            String rid,
            String attemptId,
            int input,
            int output,
            boolean receipt,
            boolean tokenized,
            BigDecimal cachePrice,
            int delivered,
            int seconds) {
        if (db.update(
                        """
                insert into stop_settlements(request_id,attempt_id,fallback_input,fallback_output,evidence,glm_bpe,cached_input_price)
                select request_id,attempt_id,?,?,?,?,? from upstream_attempts
                 where request_id=? and attempt_id=? and state='UNKNOWN' and error_type='CLIENT_STOP'
                """,
                        input,
                        output,
                        receipt ? "RECEIPT" : null,
                        tokenized,
                        cachePrice,
                        rid,
                        attemptId)
                != 1) {
            throw new IllegalStateException("missing stop attempt");
        }
        if (db.update(
                        """
                update requests set state_reason='AWAITING_USAGE', delivered_tokens=?,
                    settle_by=timestampadd(second,?,now(3)), last_checkpoint_at=now(3)
                where request_id=? and is_stream=1 and state='IN_FLIGHT' and state_reason='STOPPING'
                """,
                        delivered,
                        seconds,
                        rid)
                != 1) {
            throw new IllegalStateException("lost stop claim");
        }
    }

    void complete(String rid, String source, String rule, Integer input, Integer output) {
        if (db.update(
                        """
                update requests set state='SUCCEEDED',state_reason='CLIENT_STOP',usage_source=?,estimate_rule=?,
                       billed_input_tokens=?, billed_output_tokens=?, finished_at=now(3)
                 where request_id=? and state='IN_FLIGHT' and state_reason='AWAITING_USAGE'
                """,
                        source,
                        rule,
                        input,
                        output,
                        rid)
                != 1) {
            throw new IllegalStateException("lost stop settlement");
        }
    }

    Evidence lockEvidence(String rid) {
        return db.queryForObject(
                """
                select ss.evidence, ss.fallback_input, ss.fallback_output, ss.total_tokens,
                       a.prompt_tokens receipt_input, a.completion_tokens receipt_output,
                       coalesce(ss.audit_input, s.prompt_tokens) statement_input,
                       coalesce(ss.audit_output, s.completion_tokens) statement_output,
                       ss.audit_cached, ss.cached_input_price, ss.glm_bpe tokenized,
                       r.settle_by <= now(3) expired
                  from stop_settlements ss join requests r on r.request_id = ss.request_id
                  join upstream_attempts a on a.attempt_id = ss.attempt_id and a.request_id = ss.request_id
                  left join provider_statements s on s.attempt_id = a.attempt_id and s.basis = 'INVOICE'
                 where ss.request_id = ? and a.state = 'UNKNOWN' and a.error_type = 'CLIENT_STOP'
                 for update
                """,
                (rs, index) ->
                        new Evidence(
                                rs.getString("evidence"),
                                        rs.getObject("fallback_input", Integer.class),
                                rs.getObject("fallback_output", Integer.class),
                                        rs.getObject("total_tokens", Integer.class),
                                rs.getObject("receipt_input", Integer.class),
                                        rs.getObject("receipt_output", Integer.class),
                                rs.getObject("statement_input", Integer.class),
                                        rs.getObject("statement_output", Integer.class),
                                rs.getObject("audit_cached", Integer.class),
                                        rs.getBigDecimal("cached_input_price"),
                                rs.getBoolean("tokenized"), rs.getBoolean("expired")),
                rid);
    }
}
