package com.scott.payment.link.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.scott.payment.link.entity.PaymentLinkEventDO;

/** 在链接管理事务内写入创建、分享和停用事件，保留操作主体及原因。 */
public interface PaymentLinkManagementEventMapper extends BaseMapper<PaymentLinkEventDO> {
}
