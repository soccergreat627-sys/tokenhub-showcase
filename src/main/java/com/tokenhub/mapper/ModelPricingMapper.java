package com.tokenhub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tokenhub.entity.ModelPricing;

public interface ModelPricingMapper extends BaseMapper<ModelPricing> {
    @org.apache.ibatis.annotations.Select("""
        select p.* from models m join model_pricing p on p.id=(
            select id from model_pricing where model_id=m.id and effective_from<=now(3)
            order by effective_from desc,id desc limit 1)
        """)
    java.util.List<ModelPricing> latest();
}
