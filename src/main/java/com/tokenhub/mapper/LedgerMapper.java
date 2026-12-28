package com.tokenhub.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tokenhub.entity.LedgerEntry;
import org.apache.ibatis.annotations.Select;

public interface LedgerMapper extends BaseMapper<LedgerEntry> {
    // A duplicate insert can have waited for another transaction. Read its committed row.
    @Select("select * from wallet_ledger where idem_key=#{key} for share")
    LedgerEntry existingGrant(String key);
}
