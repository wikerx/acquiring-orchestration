package com.scott.payment.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.scott.payment.admin.entity.channel.ChannelEntities.ChannelLimitRuleDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 渠道限额规则的持久化和生效范围校验。 */
public interface ChannelLimitRuleMapper extends BaseMapper<ChannelLimitRuleDO> {

    /**
     * 在写事务中锁定读取本次变更规则与重叠范围的相反边界，避免并发启用时只看到旧快照。
     * 区间包含两个端点，只有严格倒置才没有合法金额。
     *
     * @param id 本次保存或启用的规则主键
     * @return 冲突规则主键，未冲突时为空
     */
    @Select("""
            SELECT peer.id
            FROM channel_limit_rule changed
            JOIN channel_limit_rule peer
              ON peer.channel_id = changed.channel_id
             AND peer.business_type = changed.business_type
             AND peer.limit_currency = changed.limit_currency
             AND (peer.payment_method = changed.payment_method OR peer.payment_method = 'ALL'
                  OR changed.payment_method = 'ALL')
             AND (peer.card_brand = changed.card_brand OR peer.card_brand = 'ALL' OR changed.card_brand = 'ALL')
            WHERE changed.id = #{id} AND changed.deleted = 0 AND changed.rule_status = 1
              AND changed.business_type = 'ACQUIRING'
              AND peer.deleted = 0 AND peer.rule_status = 1
              AND ((changed.limit_type = 'SINGLE_MIN' AND peer.limit_type = 'SINGLE_MAX'
                    AND changed.limit_amount > peer.limit_amount)
                OR (changed.limit_type = 'SINGLE_MAX' AND peer.limit_type = 'SINGLE_MIN'
                    AND changed.limit_amount < peer.limit_amount))
            LIMIT 1 FOR UPDATE
            """)
    Long selectConflictingSingleLimit(@Param("id") Long id);
}
