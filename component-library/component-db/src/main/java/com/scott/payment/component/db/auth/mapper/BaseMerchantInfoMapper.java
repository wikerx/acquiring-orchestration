package com.scott.payment.component.db.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.scott.payment.component.db.auth.entity.BaseMerchantInfoDO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 商户基础信息 Mapper
 */
public interface BaseMerchantInfoMapper extends BaseMapper<BaseMerchantInfoDO> {

    /** 调用方先锁定商户主记录，随后对历史材料执行当前读。 */
    @Select("""
            SELECT EXISTS(SELECT 1 FROM base_merchant_jwt_key WHERE merchant_id = #{merchantId} FOR UPDATE)
                OR EXISTS(SELECT 1 FROM base_platform_payload_key WHERE merchant_id = #{merchantId} FOR UPDATE)
                OR EXISTS(SELECT 1 FROM base_merchant_response_key WHERE merchant_id = #{merchantId} FOR UPDATE)
            """)
    boolean hasKeyHistory(@Param("merchantId") String merchantId);
}
