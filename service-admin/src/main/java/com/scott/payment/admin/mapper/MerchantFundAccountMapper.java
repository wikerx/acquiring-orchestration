package com.scott.payment.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.scott.payment.admin.entity.fund.FundAccountEntities.MerchantFundAccountDO;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/**
 * 商户资金账户开户、查询和余额变更锁数据访问。
 */
public interface MerchantFundAccountMapper extends BaseMapper<MerchantFundAccountDO> {

    /**
     * 按主键锁定资金账户，保证余额变更和流水入账串行执行。
     */
    @Select("SELECT * FROM merchant_fund_account WHERE id = #{id} AND deleted = 0 FOR UPDATE")
    MerchantFundAccountDO selectByIdForUpdate(@Param("id") Long id);

    /**
     * 幂等创建零余额账户，唯一索引兜底商户重复开户。
     */
    @Insert("""
            INSERT IGNORE INTO merchant_fund_account (
                account_no, merchant_id, settlement_currency, available_balance,
                account_status, account_version, create_by, create_time,
                update_by, update_time, deleted
            ) VALUES (
                #{account.accountNo}, #{account.merchantId}, #{account.settlementCurrency}, 0,
                'NORMAL', 0, #{account.createBy}, #{account.createTime},
                #{account.updateBy}, #{account.updateTime}, 0
            )
            """)
    int insertIfAbsent(@Param("account") MerchantFundAccountDO account);

    /** 按账户实际币种读取有效的最小单位精度，未知币种不能默认按两位小数记账。 */
    @Select("""
            SELECT fraction_digits FROM base_iso_currency
            WHERE alpha3_code = #{currency} AND status = 1 AND deleted = 0 FOR SHARE
            """)
    Integer selectFractionDigits(@Param("currency") String currency);

    /** 换币已持有账户锁，使用当前读检查在等待期间可能提交的流水及保证金事实。 */
    @Select("""
            SELECT EXISTS (SELECT 1 FROM merchant_fund_ledger
                           WHERE account_id = #{accountId} AND merchant_id = #{merchantId} FOR UPDATE)
                OR EXISTS (SELECT 1 FROM merchant_reserve_item
                           WHERE account_id = #{accountId} AND merchant_id = #{merchantId} FOR UPDATE)
            """)
    boolean hasAccountRecords(@Param("accountId") Long accountId, @Param("merchantId") String merchantId);

    /** 未入账且未驳回的申请仍占用原币种。当前读与建单、复核统一先锁账户。 */
    @Select("""
            SELECT EXISTS (SELECT 1 FROM merchant_fund_recharge
                           WHERE account_id = #{accountId} AND deleted = 0
                             AND recharge_status NOT IN ('POSTED', 'REJECTED') FOR UPDATE)
                OR EXISTS (SELECT 1 FROM merchant_fund_deduction
                           WHERE account_id = #{accountId} AND deleted = 0
                             AND deduction_status NOT IN ('POSTED', 'REJECTED') FOR UPDATE)
            """)
    boolean hasPendingRequests(@Param("accountId") Long accountId);

    /** 仅更新原零余额账户的币种和版本，禁止以过期的整行快照覆盖余额或冻结状态。 */
    @Update("""
            UPDATE merchant_fund_account
            SET settlement_currency = #{currency}, account_version = account_version + 1,
                update_by = #{operator}, update_time = #{now}
            WHERE id = #{account.id} AND merchant_id = #{account.merchantId} AND deleted = 0
              AND account_version = #{account.accountVersion}
              AND settlement_currency = #{account.settlementCurrency} AND available_balance = 0
            """)
    int changeCurrency(@Param("account") MerchantFundAccountDO account, @Param("currency") String currency,
                       @Param("operator") String operator, @Param("now") LocalDateTime now);
}
