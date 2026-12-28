package com.tokenhub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tokenhub.entity.UpstreamProvider;

public interface UpstreamProviderMapper extends BaseMapper<UpstreamProvider> {
    @org.apache.ibatis.annotations.Update("update providers set status=#{status},generation=generation+1 where id=#{id}")
    int setStatus(Long id,String status);

    @org.apache.ibatis.annotations.Update("update providers set status='DISABLED' where id=#{id} and generation=#{generation}")
    int disableCurrent(Long id,long generation);

    @org.apache.ibatis.annotations.Update("""
        update providers set cancellation_mode=#{cancellation}, input_meter=#{meter},
        generation=generation+1 where id=#{id}
        """)
    int setStreamPolicy(long id, String cancellation, String meter);
}
