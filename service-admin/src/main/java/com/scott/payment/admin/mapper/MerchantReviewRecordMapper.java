package com.scott.payment.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.scott.payment.admin.entity.merchant.MerchantOnboardingEntities.MerchantReviewRecordDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 商户开户审核不可变记录 Mapper，仅负责审核审计记录的数据访问
 */
public interface MerchantReviewRecordMapper extends BaseMapper<MerchantReviewRecordDO> {

    /**
     * 仅通过原管理端账号核实历史提交主体，不能用可变的显示名推断提交人。
     *
     * @param accountId 历史提交记录中的账号主键
     * @return 可核实的用户主键，账号已删除或不属于管理端时为空
     */
    @Select("""
            SELECT a.user_id
              FROM sys_account a
              JOIN sys_app app ON app.id = a.app_id AND app.app_code = 'ADMIN' AND app.deleted = 0
             WHERE a.id = #{accountId} AND a.deleted = 0 AND a.user_id > 0
            """)
    Long findHistoricalAdminUserId(@Param("accountId") long accountId);
}
