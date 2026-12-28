package com.tokenhub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tokenhub.entity.RequestTicket;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

public interface RequestTicketMapper extends BaseMapper<RequestTicket> {

    @Update("update requests force index (uk_requests_request_id) set state = 'IN_FLIGHT' " +
            "where request_id = #{requestId} and state = 'RESERVED' and state_reason is null")
    int markInFlight(@Param("requestId") String requestId);

    /** 换下一家之前确认一下：这张单还在调用中，没被别人收尾。锁住这一行，直到新的调用记录插进去。 */
    @Select("select count(*) from requests force index (uk_requests_request_id) where request_id = #{requestId} and state = 'IN_FLIGHT' and state_reason is null for update")
    int lockIfInFlight(@Param("requestId") String requestId);

    /** 流式：第一段字发给成员之前，先记下。0 行 = 这张单已经被别人收尾了，不能再发。 */
    @Update("update requests force index (uk_requests_request_id) set first_content_at = now(3), last_checkpoint_at = now(3), " +
            "       est_prompt_tokens = #{estPromptTokens}, delivered_tokens = 0 " +
            "where request_id = #{requestId} and state = 'IN_FLIGHT' and (state_reason is null or state_reason='STOPPING')")
    int markFirstContent(@Param("requestId") String requestId, @Param("estPromptTokens") int estPromptTokens);

    /** 停止和进度快照共用行锁。停止后停止常规快照，由生成线程刷完尾段并一次结算。 */
    @Update("update requests force index (uk_requests_request_id) set delivered_tokens = #{deliveredTokens}, last_checkpoint_at = now(3) " +
            "where request_id = #{requestId} and state = 'IN_FLIGHT' and state_reason is null")
    int checkpoint(@Param("requestId") String requestId, @Param("deliveredTokens") int deliveredTokens);

    /** 正常流复用预留时的快照。所有与钱相关的快照字段必须和数据库一致。 */
    @Update("""
        update requests force index (uk_requests_request_id)
           set state='SUCCEEDED', usage_source='REPORTED', state_reason=#{reason}, finished_at=now(3)
         where request_id=#{ticket.requestId} and user_id=#{ticket.userId}
           and pricing_id=#{ticket.pricingId} and hold_amount=#{ticket.holdAmount}
           and is_stream=1 and state='IN_FLIGHT' and state_reason='FINALIZING'
           and exists (select 1 from upstream_attempts where request_id=#{ticket.requestId} and state='COMPLETED')
        """)
    int finishReportedStream(@Param("ticket") RequestTicket ticket, @Param("reason") String reason);

    /** 收钱用的是谁的数、为什么没说完，和状态在同一条语句里写：对账要靠它们重算一遍。 */
    @Update("update requests force index (uk_requests_request_id) set state = 'SUCCEEDED', usage_source = #{usageSource}, " +
            "       billed_input_tokens = #{billedInput}, billed_output_tokens = #{billedOutput}, estimate_rule = #{estimateRule}, " +
            "       delivered_tokens = #{deliveredTokens}, state_reason = #{reason}, finished_at = now(3) " +
            "where request_id = #{requestId} and state = 'IN_FLIGHT' and coalesce(state_reason,'') <> 'AWAITING_USAGE'")
    int markSucceeded(@Param("requestId") String requestId, @Param("usageSource") String usageSource,
                      @Param("deliveredTokens") Integer deliveredTokens, @Param("reason") String reason,
                      @Param("billedInput") Integer billedInput, @Param("billedOutput") Integer billedOutput, @Param("estimateRule") String estimateRule);

    @Update("update requests force index (uk_requests_request_id) set state = 'FAILED', delivered_tokens = coalesce(#{delivered}, delivered_tokens), idempotency_key = null, state_reason = #{reason}, finished_at = now(3) " +
            "where request_id = #{requestId} and state in ('RESERVED','IN_FLIGHT') and coalesce(state_reason,'') <> 'AWAITING_USAGE'")
    int markFailed(@Param("requestId") String requestId, @Param("reason") String reason, @Param("delivered") Integer delivered);

    @Select("select request_id from requests where api_key_id=#{key} and idempotency_key=#{idem} for share")
    String original(@Param("key") long key,@Param("idem") String idem);

    @Select("select count(*) from requests where request_id=#{requestId} and state in ('RESERVED','IN_FLIGHT') and state_reason in ('STOPPING','CLIENT_STOP')")
    boolean stopRequested(String requestId);

    /** A failed COMMIT may still have sealed the replay. Never undo a finalizing order. */
    @Select("""
            select count(*) from requests
             where request_id = #{requestId} and state = 'IN_FLIGHT'
               and coalesce(state_reason, '') <> 'FINALIZING'
            """)
    boolean canReleaseAfterStorageFailure(@Param("requestId") String requestId);

    // ---------- 恢复任务用的 ----------

    /** 数据库现在几点。单子的创建时间是数据库写的，要比，就得问同一只钟。 */
    @Select("select now(3)")
    LocalDateTime now();

    /** 肯定已经死了的单：bornAt 之前建的（传 null 就不看这一条），或者建了超过 longestSeconds 秒的。 */
    @Select("""
        select r.request_id from requests r left join gateway_instances g on g.instance_id=r.instance_id
        where r.state in ('RESERVED','IN_FLIGHT') and coalesce(r.state_reason,'') <> 'AWAITING_USAGE' and
        (r.created_at < #{bornAt} or r.created_at < now(3) - interval #{longestSeconds} second
         or g.expires_at<=now(3)) order by r.id
        """)
    List<String> dead(@Param("bornAt") LocalDateTime bornAt, @Param("longestSeconds") long longestSeconds);

    // A terminal request may have crashed while recording the provider outcome.
    @Update("""
        update upstream_attempts a join requests r on r.request_id=a.request_id
           set a.state='UNKNOWN', a.error_type='RECOVERED', a.ended_at=now(3)
         where a.state='PREPARED' and r.state in ('FAILED','SUCCEEDED')
           and (r.created_at < #{bornAt} or r.created_at < now(3) - interval #{longestSeconds} second)
        """)
    int closeOrphans(@Param("bornAt") LocalDateTime bornAt, @Param("longestSeconds") long longestSeconds);

    /** 锁住这张单再看。事务结束之前，别人结不了账，也记不了进度。 */
    @org.apache.ibatis.annotations.Options(flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    @Select("select * from requests force index (uk_requests_request_id) where request_id = #{requestId} for update")
    RequestTicket lock(String requestId);
}
