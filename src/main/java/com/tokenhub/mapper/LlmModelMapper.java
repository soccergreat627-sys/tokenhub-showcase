package com.tokenhub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tokenhub.entity.LlmModel;

public interface LlmModelMapper extends BaseMapper<LlmModel> {
    @lombok.Getter
    @lombok.Setter
    class CatalogEntry extends LlmModel {
        private boolean supportsStreaming;
    }

    /** 一次查询确定上架、当前定价和有效渠道。临时冷却不改变目录配置。 */
    @org.apache.ibatis.annotations.Select("""
            select m.*, max(case when p.cancellation_mode='UNSUPPORTED'
                or (#{guarded} and p.cancellation_mode!='DISCONNECT') then 0 else 1 end) supports_streaming
            from models m
            join model_routes r on r.model_id=m.id and r.status='ACTIVE'
            join providers p on p.id=r.provider_id and p.status='ACTIVE'
            where m.status='ACTIVE'
              and (not #{guarded} or (r.cost_input_per_million is not null and r.cost_output_per_million is not null))
              and exists (select 1 from model_pricing x where x.model_id=m.id and x.effective_from<=now(3))
            group by m.id order by m.id
            """)
    java.util.List<CatalogEntry> available(@org.apache.ibatis.annotations.Param("guarded") boolean guarded);

    @org.apache.ibatis.annotations.Update("update models set status=#{status} where id=#{id}")
    int setStatus(@org.apache.ibatis.annotations.Param("id") long id,
                  @org.apache.ibatis.annotations.Param("status") String status);
}
