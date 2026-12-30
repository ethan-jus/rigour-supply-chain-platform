package com.rigour.order.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.rigour.order.infrastructure.persistence.entity.InternalSalesOrderEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface InternalSalesOrderMapper extends BaseMapper<InternalSalesOrderEntity> {
    /** 仅从本租户核实投影收取门店标识。换客户时去掉旧关联，订单原始凭据保留。 */
    @org.apache.ibatis.annotations.Update("""
                UPDATE order_sales_order o LEFT JOIN order_customer_store_link l
                  ON l.tenant_id=#{tenant} AND l.customer_id=o.customer_id AND l.status='ACTIVE'
                  AND l.effective_from<=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000
                  AND l.effective_to>UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000
                SET o.store_id=l.store_id,o.store_name_snapshot=l.store_name,o.store_link_id=l.link_id,
                    o.updated_time=o.updated_time
                WHERE o.tenant_id=#{tenant} AND o.id=#{id} AND o.ownership_id IS NULL
                  AND o.store_request_id IS NULL AND o.store_submission_status IS NULL
                  AND o.store_effective_at IS NULL AND o.crm_fact_revision=0
                  AND (o.store_id IS NULL OR o.store_link_id IS NOT NULL)
                  AND (o.store_link_id IS NOT NULL OR l.link_id IS NOT NULL)
                """)
    int resolveStore(@org.apache.ibatis.annotations.Param("tenant") String tenant,
                     @org.apache.ibatis.annotations.Param("id") Long id);

    /** 历史关联订单的收款只能通过接续账本变更。 */
    @org.apache.ibatis.annotations.Select("SELECT COUNT(*) FROM order_history_member WHERE tenant_id=#{tenant} AND order_id=#{id}")
    long historyMemberCount(@org.apache.ibatis.annotations.Param("tenant") String tenant,@org.apache.ibatis.annotations.Param("id") Long id);
}
