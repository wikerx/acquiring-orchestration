package com.scott.payment.link.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.scott.payment.link.entity.PaymentLinkAccessDO;

/** 随链接创建保存签名版本和令牌摘要，分享时按链接编号取回原签名上下文。 */
public interface PaymentLinkManagementAccessMapper extends BaseMapper<PaymentLinkAccessDO> {
}
