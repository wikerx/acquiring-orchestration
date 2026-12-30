package com.scott.payment.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.scott.payment.admin.entity.fund.FundAccountEntities.MerchantFundLedgerDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 不可变资金流水查询访问，不提供更新或删除能力。
 */
public interface MerchantFundLedgerMapper extends BaseMapper<MerchantFundLedgerDO> {

    /**
     * 持有账户锁后按唯一索引当前读，避免复核预读的旧快照复用已经提交的流水序号。
     *
     * @param accountId 资金账户主键
     * @return 当前最大账户流水序号；没有流水时返回零
     */
    @Select("""
            SELECT COALESCE((
                SELECT account_sequence FROM merchant_fund_ledger
                WHERE account_id = #{accountId}
                ORDER BY account_sequence DESC LIMIT 1 FOR UPDATE
            ), 0)
            """)
    long selectMaxAccountSequence(@Param("accountId") Long accountId);
}
