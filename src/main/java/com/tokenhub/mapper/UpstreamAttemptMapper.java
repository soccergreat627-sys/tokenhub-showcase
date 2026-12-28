package com.tokenhub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tokenhub.entity.UpstreamAttempt;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

public interface UpstreamAttemptMapper extends BaseMapper<UpstreamAttempt> {

    /**
     * 一次调用结束，写上结果。WHERE 里带着 PREPARED：只有第一个来收尾的人改得动。
     * 按主键找，不按 attempt_id 找：恢复任务是从 request_id 那个索引找到这一行的，两边从不同的索引进来锁同一行，会死锁。
     */
    @Update("""
            update upstream_attempts
               set state = #{state}, http_status = #{httpStatus},
                   error_type = #{errorType}, error_message = #{errorMessage},
                   provider_response_id = #{providerResponseId},
                   prompt_tokens = #{promptTokens}, completion_tokens = #{completionTokens},
                   cost = #{cost}, ended_at = now(3)
             where id = #{id} and state = 'PREPARED'
            """)
    int finish(UpstreamAttempt attempt);

    /**
     * 只接收与请求匹配的 PREPARED 尝试。单条语句同时取得结束权并保存上游用量。
     * 先锁请求，再按主键锁尝试。中途崩溃也不会留下只有 FINALIZING 的半条证据。
     */
    @Update("""
        update requests r force index (uk_requests_request_id)
        straight_join upstream_attempts a force index (primary)
          on a.id=#{attempt.id} and a.request_id=r.request_id
           set r.state_reason='FINALIZING', r.delivered_tokens=#{delivered}, r.last_checkpoint_at=now(3),
               a.state='COMPLETED', a.http_status=200, a.provider_response_id=#{attempt.providerResponseId},
               a.prompt_tokens=#{attempt.promptTokens}, a.completion_tokens=#{attempt.completionTokens},
               a.cost=#{attempt.cost}, a.ended_at=now(3)
         where r.request_id=#{attempt.requestId} and r.state='IN_FLIGHT'
           and r.is_stream=1 and r.state_reason is null and a.state='PREPARED'
           and a.attempt_id=#{attempt.attemptId}
        """)
    int completeStream(@org.apache.ibatis.annotations.Param("attempt") UpstreamAttempt attempt,
                       @org.apache.ibatis.annotations.Param("delivered") int delivered);

    /** 恢复任务用：这张单的调用记录，读的同时锁住。事务结束之前，别人写不进结果。 */
    @Select("select * from upstream_attempts where request_id = #{requestId} order by attempt_no for update")
    List<UpstreamAttempt> lockByRequest(String requestId);
}
