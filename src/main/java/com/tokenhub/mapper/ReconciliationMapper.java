package com.tokenhub.mapper;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 对账用的查询，只查不改。每一条都只留下"有问题"的行：一行都没查出来，就是没问题。
 *
 * userId 传 null 是查所有人，传了就只查这一个成员。
 * limit 101：页面最多列 100 行，多查的一行是为了知道后面还有没有。
 */
public interface ReconciliationMapper {

    // ---------- 一、钱包对不对 ----------

    /** 1. 余额，应该等于这个人所有流水加起来。 */
    @Select("""
            select * from (
                select u.id userId, u.username, w.balance,
                       (select coalesce(sum(l.amount), 0) from wallet_ledger l where l.user_id = u.id) ledgerTotal
                  from users u left join user_wallets w on w.user_id = u.id
                 where (#{userId} is null or u.id = #{userId})
            ) t
             where t.balance is null or t.balance <> t.ledgerTotal
             limit 101
            """)
    List<Map<String, Object>> balanceDiffersFromLedger(Long userId);

    /** 2. 占着的钱，应该等于这个人没结束的单子占的钱加起来。 */
    @Select("""
            select * from (
                select u.id userId, u.username, w.reserved,
                       (select coalesce(sum(r.hold_amount), 0) from requests r
                         where r.user_id = u.id and r.state not in ('SUCCEEDED', 'FAILED')) openHolds
                  from users u left join user_wallets w on w.user_id = u.id
                 where (#{userId} is null or u.id = #{userId})
            ) t
             where t.reserved is null or t.reserved <> t.openHolds
             limit 101
            """)
    List<Map<String, Object>> reservedDiffersFromOpenRequests(Long userId);

    /** 3. 余额不能比占着的钱还少，不然就是透支了。 */
    @Select("""
            select w.user_id userId, u.username, w.balance, w.reserved
              from user_wallets w left join users u on u.id = w.user_id
             where w.balance < w.reserved
               and (#{userId} is null or w.user_id = #{userId})
             limit 101
            """)
    List<Map<String, Object>> overdrawn(Long userId);

    // ---------- 二、单子和扣款，一张对一条 ----------

    /** 4. 每张成功的单，都有一条扣款，扣的是本人，不超过当初占的。中途失败允许有交付进度，失败单扣费由反向检查捕获。 */
    @Select("""
            select r.request_id requestId, u.username, r.hold_amount hold, l.amount, l.user_id chargedUserId
              from requests r
              left join users u on u.id = r.user_id
              left join wallet_ledger l on l.idem_key = concat('charge:', r.request_id)
             where r.state = 'SUCCEEDED'
               and (l.id is null or l.entry_type <> 'CHARGE' or l.user_id <> r.user_id or l.amount > 0 or -l.amount > r.hold_amount
                    or (r.usage_source = 'ESTIMATED' and coalesce(r.estimate_rule,'') <> 'STOP_TOTAL'
                        and coalesce(r.delivered_tokens, 0) = 0))
               and (#{userId} is null or r.user_id = #{userId})
             limit 101
            """)
    List<Map<String, Object>> succeededWithoutProperCharge(Long userId);

    /** 5. 反过来，每条扣款都能找到一张成功的单。失败的单被扣了钱、凭空多出来的扣款，都在这里露馅。 */
    @Select("""
            select l.id ledgerId, u.username, l.amount, l.idem_key idemKey, r.state
              from wallet_ledger l
              left join users u on u.id = l.user_id
              left join requests r on r.request_id = substring(l.idem_key, 8) and l.idem_key like 'charge:%'
             where l.entry_type = 'CHARGE'
               and (r.id is null or r.state <> 'SUCCEEDED')
               and (#{userId} is null or l.user_id = #{userId})
             limit 101
            """)
    List<Map<String, Object>> chargedWithoutSuccess(Long userId);

    // ---------- 三、扣的数对不对，有没有漏记 ----------

    // 6 和 10 用同一份价格快照。停止有三种证据：输入输出明细、只有总数、没有最终回执。
    // 单独核实停止单的证据归属和计费基数（第 7 项），不能拿已交付段数代替供应商计量。
    String USAGE_COST = """
        (case
           when r.estimate_rule='STOP_TOTAL' then ss.total_tokens * least(p.input_per_million,p.output_per_million)
           when r.estimate_rule in ('STOP_RECEIPT','STOP_STATEMENT')
             then r.billed_input_tokens * p.input_per_million + r.billed_output_tokens * p.output_per_million
                - coalesce(ss.audit_cached,0) * greatest(0,p.input_per_million-coalesce(ss.cached_input_price,p.input_per_million))
           when r.usage_source='ESTIMATED'
             then coalesce(r.billed_input_tokens,r.est_prompt_tokens) * p.input_per_million
                + coalesce(r.billed_output_tokens,r.delivered_tokens) * p.output_per_million
           else a.prompt_tokens * p.input_per_million + a.completion_tokens * p.output_per_million
        end) / 1000000
        """;

    /** 6. 实收应等于用量乘以当时的单价，不能超过预留。 */
    @Select("""
            select * from (
                select r.request_id requestId, u.username, -l.amount charged, r.usage_source usageSource,
                       least(r.hold_amount,
            """ + USAGE_COST + """
                       ) expected
                  from requests r
                  left join users u on u.id = r.user_id
                  join wallet_ledger l on l.idem_key = concat('charge:', r.request_id)
                  left join upstream_attempts a on a.request_id = r.request_id and a.state = 'COMPLETED'
                  left join stop_settlements ss on ss.request_id = r.request_id and r.estimate_rule in ('STOP_TOTAL','STOP_STATEMENT')
                  left join model_pricing p on p.id = r.pricing_id
                 where r.state = 'SUCCEEDED'
                   and (a.id is not null or r.usage_source = 'ESTIMATED' or r.estimate_rule in ('STOP_RECEIPT','STOP_STATEMENT'))
                   and (#{userId} is null or r.user_id = #{userId})
            ) t
             where not (t.charged <=> t.expected)
             limit 101
            """)
    List<Map<String, Object>> chargeDiffersFromUsage(Long userId);

    /**
     * 7. 正常回执需且只需一条 COMPLETED。停止的调用保留 UNKNOWN，必须能按请求号和调用号
     * 找到对应证据。旧估算单没有停止凭证，仍校验有调用且没有 COMPLETED。
     */
    @Select("""
            select r.request_id requestId, u.username, r.usage_source usageSource, r.estimate_rule estimateRule,
                   count(a.id) calls, coalesce(sum(a.state = 'COMPLETED'), 0) answered,
                   count(case when ss.attempt_id is not null and r.state_reason='CLIENT_STOP'
                          and a.state='UNKNOWN' and a.error_type='CLIENT_STOP'
                          and case r.estimate_rule
                              when 'STOP_RECEIPT' then ss.evidence='RECEIPT' and r.usage_source='REPORTED'
                                and a.prompt_tokens=r.billed_input_tokens and a.completion_tokens=r.billed_output_tokens
                              when 'STOP_STATEMENT' then ss.evidence='STATEMENT' and r.usage_source='REPORTED'
                                and ((ss.audit_request_id is null and s.basis='INVOICE'
                                  and s.prompt_tokens=r.billed_input_tokens and s.completion_tokens=r.billed_output_tokens)
                                or (ss.audit_request_id is not null and ss.audit_input=r.billed_input_tokens
                                  and ss.audit_output=r.billed_output_tokens
                                  and a.provider_response_id in (ss.audit_request_id,concat('chatcmpl-',ss.audit_request_id))
                                  and (s.attempt_id is null or (s.prompt_tokens=ss.audit_input and s.completion_tokens=ss.audit_output))))
                              when 'STOP_BPE' then ss.evidence is null and ss.glm_bpe=1 and r.usage_source='ESTIMATED'
                                and ss.fallback_input=r.billed_input_tokens and ss.fallback_output=r.billed_output_tokens
                              when 'STOP_TOTAL' then ss.evidence='TOTAL' and r.usage_source='ESTIMATED'
                                and ss.total_tokens is not null and ss.total_paid is not null
                                and r.billed_input_tokens is null and r.billed_output_tokens is null
                              else false end
                          then 1 end) stopEvidence
              from requests r
              left join users u on u.id = r.user_id
              left join upstream_attempts a on a.request_id = r.request_id
              left join stop_settlements ss on ss.request_id = r.request_id and ss.attempt_id = a.attempt_id
              left join provider_statements s on s.attempt_id = ss.attempt_id
             where r.state = 'SUCCEEDED' and (r.usage_source is not null or r.id >= #{firstId})
               and (#{userId} is null or r.user_id = #{userId})
             group by r.request_id, u.username, r.usage_source, r.estimate_rule
            having calls = 0 or case when estimateRule in ('STOP_RECEIPT','STOP_STATEMENT','STOP_TOTAL','STOP_BPE')
                then answered <> 0 or stopEvidence <> 1
                else answered <> if(usageSource = 'ESTIMATED', 0, 1) end
             limit 101
            """)
    List<Map<String, Object>> succeededWithoutOneAnswer(@Param("userId") Long userId, @Param("firstId") long firstId);

    // ---------- 四、提醒：账没错，但该有人看一眼 ----------

    /** 8. 15 分钟还没结束的单。正常的请求最多跑 10 分钟（流式），所以多半是网关当时死了，钱还占着，等恢复任务来收拾。 */
    @Select("""
            select r.request_id requestId, u.username, r.state, r.hold_amount hold, r.created_at createdAt
              from requests r left join users u on u.id = r.user_id
             where r.state not in ('SUCCEEDED', 'FAILED') and r.created_at < now(3) - interval 15 minute
               and (coalesce(r.state_reason,'')<>'AWAITING_USAGE' or r.settle_by is null or r.settle_by<now(3))
               and (#{userId} is null or r.user_id = #{userId})
             order by r.id
             limit 101
            """)
    List<Map<String, Object>> stuckRequests(Long userId);

    /**
     * 9. 成员没付钱、上游却可能收了我们钱的调用：说不清收没收的、结果没记上的、上游答完了但单子没成的。
     * 按我们自己的数收过钱的单，最后那次调用成员已经付过钱了，不算。
     */
    @Select("""
            select p.name provider, a.state, a.error_type errorType, count(*) calls,
                   case when min(r.id) = max(r.id) then min(r.request_id) end requestId,
                   case when min(r.user_id) = max(r.user_id) then min(u.username) end username,
                   case when count(coalesce(s.amount,a.cost)) = count(*)
                        then sum(coalesce(s.amount,a.cost)) end cost
              from upstream_attempts a
              join requests r on r.request_id = a.request_id
              left join users u on u.id = r.user_id
              left join providers p on p.id = a.provider_id
              left join provider_statements s on s.attempt_id = a.attempt_id
              left join stop_settlements ss on ss.request_id = r.request_id and ss.attempt_id = a.attempt_id
             where (s.amount is null or s.amount > 0)
               and (a.state = 'UNKNOWN'
                    or (a.state = 'FAILED' and s.amount > 0)
                    or (a.state = 'PREPARED' and r.state in ('SUCCEEDED', 'FAILED'))
                    or (a.state = 'COMPLETED' and r.state = 'FAILED'))
               and not (ss.attempt_id is not null and (
                    (r.state='IN_FLIGHT' and r.state_reason <=> 'AWAITING_USAGE')
                    or (r.state='SUCCEEDED' and coalesce(r.estimate_rule,'') in ('STOP_RECEIPT','STOP_STATEMENT','STOP_TOTAL'))))
               and not (r.state = 'SUCCEEDED' and r.usage_source <=> 'ESTIMATED'
                        and a.attempt_no = (select max(x.attempt_no) from upstream_attempts x where x.request_id = r.request_id))
               and (#{userId} is null or r.user_id = #{userId})
             group by p.name, a.state, a.error_type
             order by calls desc
             limit 101
            """)
    List<Map<String, Object>> callsNobodyPaidFor(Long userId);

    /** 10. 实际花费比占的钱还多的单。多出来的不向成员要，是平台垫的，说明占少了。用谁的数算，和第 6 条一样。 */
    @Select("""
            select * from (
                select r.request_id requestId, u.username, r.hold_amount hold,
            """ + USAGE_COST + """
                       actual
                  from requests r
                  left join users u on u.id = r.user_id
                  left join upstream_attempts a on a.request_id = r.request_id and a.state = 'COMPLETED'
                  left join stop_settlements ss on ss.request_id = r.request_id and r.estimate_rule in ('STOP_TOTAL','STOP_STATEMENT')
                  join model_pricing p on p.id = r.pricing_id
                 where r.state = 'SUCCEEDED'
                   and (#{userId} is null or r.user_id = #{userId})
            ) t
             where t.actual > t.hold
             limit 101
            """)
    List<Map<String, Object>> costAboveHold(Long userId);

    // ---------- 另外两个数 ----------

    /** 第一张有调用记录的单。比它老的单，那时还没有调用记录这张表，第 7 条没法查。 */
    @Select("""
            select coalesce((select r.id from upstream_attempts a join requests r on r.request_id = a.request_id
                              order by a.id limit 1), 0)
            """)
    long firstRequestWithCallRecord();

    /** 这次一共对了多少东西。只说"没问题"不够，得让人看到不是因为什么都没查。 */
    @Select("""
            select (select count(*) from user_wallets w where (#{userId} is null or w.user_id = #{userId})) wallets,
                   (select count(*) from requests r where (#{userId} is null or r.user_id = #{userId})) requests,
                   (select count(*) from wallet_ledger l where (#{userId} is null or l.user_id = #{userId})) ledgerEntries,
                   (select count(*) from upstream_attempts a join requests r on r.request_id = a.request_id
                     where (#{userId} is null or r.user_id = #{userId})) upstreamCalls,
                   (select count(*) from requests r where r.state = 'SUCCEEDED' and r.usage_source is null and r.id < #{firstId}
                       and (#{userId} is null or r.user_id = #{userId})) tooOldToCheckCalls
            """)
    Map<String, Object> totals(@Param("userId") Long userId, @Param("firstId") long firstId);
}
