package com.tokenhub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tokenhub.entity.ModelRoute;

public interface ModelRouteMapper extends BaseMapper<ModelRoute> {
    @org.apache.ibatis.annotations.Select("""
            select p.base_url from model_routes r join providers p on p.id=r.provider_id
            where r.model_id=#{modelId}
            """)
    java.util.List<String> providerUrls(long modelId);

    @org.apache.ibatis.annotations.Update("""
            update model_routes set status=#{status} where id=#{routeId} and model_id=#{modelId}
            """)
    int setStatus(@org.apache.ibatis.annotations.Param("modelId") long modelId,
                  @org.apache.ibatis.annotations.Param("routeId") long routeId,
                  @org.apache.ibatis.annotations.Param("status") String status);
}
