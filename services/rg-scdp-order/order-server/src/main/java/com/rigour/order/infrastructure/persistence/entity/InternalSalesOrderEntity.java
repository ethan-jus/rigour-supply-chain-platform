package com.rigour.order.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 自研销售订单头实体，对应 `order_sales_order`。 */
@TableName("order_sales_order")
public class InternalSalesOrderEntity {
    private String storeNameSnapshot;
    public String getStoreNameSnapshot() { return storeNameSnapshot; }
    public void setStoreNameSnapshot(String value) { storeNameSnapshot=value; }
    private String storeLinkId;
    public String getStoreLinkId() { return storeLinkId; }
    public void setStoreLinkId(String value) { storeLinkId=value; }
    public boolean usesStoreAuthorization() { return storeId != null && storeLinkId == null; }
    private Long storeId;
    public Long getStoreId() { return storeId; }
    public void setStoreId(Long value) { storeId=value; }
    private String storeSubmissionStatus;
    public String getStoreSubmissionStatus() { return storeSubmissionStatus; }
    public void setStoreSubmissionStatus(String value) { storeSubmissionStatus=value; }
    private String storeOperatorUserId;
    public String getStoreOperatorUserId() { return storeOperatorUserId; }
    public void setStoreOperatorUserId(String value) { storeOperatorUserId=value; }
    private LocalDateTime storeAuthorizationExpiresAt;
    public LocalDateTime getStoreAuthorizationExpiresAt() { return storeAuthorizationExpiresAt; }
    public void setStoreAuthorizationExpiresAt(LocalDateTime value) { storeAuthorizationExpiresAt=value; }
    private LocalDateTime storeAuthorizedAt;
    public LocalDateTime getStoreAuthorizedAt() { return storeAuthorizedAt; }
    public void setStoreAuthorizedAt(LocalDateTime value) { storeAuthorizedAt=value; }
    private LocalDateTime storeEffectiveAt;
    public LocalDateTime getStoreEffectiveAt() { return storeEffectiveAt; }
    public void setStoreEffectiveAt(LocalDateTime value) { storeEffectiveAt=value; }

    /** ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 租户ID。 */
    private String tenantId;
    /** 销售订单号，由 Order 编码规则生成。 */
    private String orderNo;
    /** 来源系统编码；订货宝同步为 DINGHUOBAO，手工订单为空。 */
    private String sourceSystemCode;
    /** 来源平台订单号，用于展示、搜索和人工对账。 */
    private String sourceOrderNo;
    /** 来源平台订单状态原值，用于展示、筛选和对账，不驱动我方流程。 */
    private String sourceStatusCode;
    /** 来源平台制单人ID。 */
    private String sourceCreatorId;
    /** 来源平台制单人匹配到的我方员工编码。 */
    private String sourceCreatorStaffCode;
    /** 来源平台制单人名称。 */
    private String sourceCreatorName;
    /** 来源真实创建时间。 */
    private LocalDateTime sourceCreatedAt;
    /** 来源真实修改时间。 */
    private LocalDateTime sourceUpdatedAt;
    /** 最后一次有效调减金额，仅用于单据核对。 */
    private BigDecimal settlementReductionAmount;
    public BigDecimal getSettlementReductionAmount() { return settlementReductionAmount; }
    public void setSettlementReductionAmount(BigDecimal value) { settlementReductionAmount = value; }
    /** 应收调减的业务时间下限，独立于后续同步、审核及物流修改。 */
    private LocalDateTime settlementNotBefore;
    public LocalDateTime getSettlementNotBefore() { return settlementNotBefore; }
    public void setSettlementNotBefore(LocalDateTime value) { settlementNotBefore = value; }
    /** 来源真实修改人ID。 */
    private String sourceModifierId;
    /** 来源真实修改人名称。 */
    private String sourceModifierName;
    /** 导入数据质量状态：COMPLETE、NEEDS_REVIEW。 */
    private String dataQualityStatusCode;
    /** 导入数据质量说明，提示业务人员补齐缺失映射。 */
    private String dataQualityMessage;
    /** CRM 客户ID。 */
    private Long customerId;
    /** 客户编号快照。 */
    private String customerCodeSnapshot;
    /** 客户名称快照。 */
    private String customerNameSnapshot;
    /** 联系人快照。 */
    private String contactNameSnapshot;
    /** 联系电话快照。 */
    private String contactPhoneSnapshot;
    /** 客户归属地区。 */
    private String regionCode;
    /** 归属销售用户ID，旧字段兼容；新流程优先使用 ownerEmployeeCode。 */
    private String ownerSalesUserId;
    /** 归属销售名称快照。 */
    private String ownerSalesName;
    /** 归属销售人员工编码，来自 HR 员工主档。 */
    private String ownerEmployeeCode;
    /** 归属销售人员姓名快照。 */
    private String ownerEmployeeNameSnapshot;
    /** 销售日期。 */
    private LocalDateTime orderDate;
    /** 付款时间，来自关联资金付款单。 */
    private LocalDateTime paymentTime;
    /** 发货时间，来自关联销售发货单或销售出库确认。 */
    private LocalDateTime shipmentTime;
    /** 销售订单状态。 */
    private String orderStatusCode;
    /** 订单类型。 */
    private String orderTypeCode;
    /** 付款方式。 */
    private String paymentMethodCode;
    /** 订单级付款凭证COS key数组JSON。 */
    private String paymentVoucherKeysJson;
    /** 收款状态。 */
    private String paymentStatusCode;
    /** 出库状态。 */
    private String outboundStatusCode;
    /** 总数量。 */
    private BigDecimal totalQuantity;
    /** 原价小计。 */
    private BigDecimal originalAmount;
    /** 整单优惠比例。 */
    private BigDecimal discountRate;
    /** 优惠金额。 */
    private BigDecimal discountAmount;
    /** 应收金额。 */
    private BigDecimal payableAmount;
    /** 已收金额。 */
    private BigDecimal paidAmount;
    /** 待收金额。 */
    private BigDecimal unpaidAmount;
    /** 来源订单显式待收金额；飞书导入用于保留来源对账口径。 */
    private BigDecimal sourceUnpaidAmount;
    /** 备注。 */
    private String remark;
    /** 乐观锁。 */
    private Integer revision;
    /** 创建人。 */
    private String createdBy;
    /** 创建时间。 */
    private LocalDateTime createdTime;
    /** 更新人。 */
    private String updatedBy;
    /** 更新时间。 */
    private LocalDateTime updatedTime;
    /** 最近成功同步人。 */
    private String syncedBy;
    /** 最近成功同步时间。 */
    private LocalDateTime syncedAt;
    /** 删除标识：0未删除，1已删除。 */
    private Integer deleted;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getTenantId() { return tenantId; }
    public void setTenantId(String tenantId) { this.tenantId = tenantId; }
    public String getOrderNo() { return orderNo; }
    public void setOrderNo(String orderNo) { this.orderNo = orderNo; }
    public String getSourceSystemCode() { return sourceSystemCode; }
    public void setSourceSystemCode(String sourceSystemCode) { this.sourceSystemCode = sourceSystemCode; }
    public String getSourceOrderNo() { return sourceOrderNo; }
    public void setSourceOrderNo(String sourceOrderNo) { this.sourceOrderNo = sourceOrderNo; }
    public String getSourceStatusCode() { return sourceStatusCode; }
    public void setSourceStatusCode(String sourceStatusCode) { this.sourceStatusCode = sourceStatusCode; }
    public String getSourceCreatorId() { return sourceCreatorId; }
    public void setSourceCreatorId(String sourceCreatorId) { this.sourceCreatorId = sourceCreatorId; }
    public String getSourceCreatorStaffCode() { return sourceCreatorStaffCode; }
    public void setSourceCreatorStaffCode(String sourceCreatorStaffCode) { this.sourceCreatorStaffCode = sourceCreatorStaffCode; }
    public String getSourceCreatorName() { return sourceCreatorName; }
    public void setSourceCreatorName(String sourceCreatorName) { this.sourceCreatorName = sourceCreatorName; }
    public LocalDateTime getSourceCreatedAt() { return sourceCreatedAt; }
    public void setSourceCreatedAt(LocalDateTime sourceCreatedAt) { this.sourceCreatedAt = sourceCreatedAt; }
    public LocalDateTime getSourceUpdatedAt() { return sourceUpdatedAt; }
    public void setSourceUpdatedAt(LocalDateTime sourceUpdatedAt) { this.sourceUpdatedAt = sourceUpdatedAt; }
    public String getSourceModifierId() { return sourceModifierId; }
    public void setSourceModifierId(String sourceModifierId) { this.sourceModifierId = sourceModifierId; }
    public String getSourceModifierName() { return sourceModifierName; }
    public void setSourceModifierName(String sourceModifierName) { this.sourceModifierName = sourceModifierName; }
    public String getDataQualityStatusCode() { return dataQualityStatusCode; }
    public void setDataQualityStatusCode(String dataQualityStatusCode) { this.dataQualityStatusCode = dataQualityStatusCode; }
    public String getDataQualityMessage() { return dataQualityMessage; }
    public void setDataQualityMessage(String dataQualityMessage) { this.dataQualityMessage = dataQualityMessage; }
    public Long getCustomerId() { return customerId; }
    public void setCustomerId(Long customerId) { this.customerId = customerId; }
    public String getCustomerCodeSnapshot() { return customerCodeSnapshot; }
    public void setCustomerCodeSnapshot(String customerCodeSnapshot) { this.customerCodeSnapshot = customerCodeSnapshot; }
    public String getCustomerNameSnapshot() { return customerNameSnapshot; }
    public void setCustomerNameSnapshot(String customerNameSnapshot) { this.customerNameSnapshot = customerNameSnapshot; }
    public String getContactNameSnapshot() { return contactNameSnapshot; }
    public void setContactNameSnapshot(String contactNameSnapshot) { this.contactNameSnapshot = contactNameSnapshot; }
    public String getContactPhoneSnapshot() { return contactPhoneSnapshot; }
    public void setContactPhoneSnapshot(String contactPhoneSnapshot) { this.contactPhoneSnapshot = contactPhoneSnapshot; }
    public String getRegionCode() { return regionCode; }
    public void setRegionCode(String regionCode) { this.regionCode = regionCode; }
    public String getOwnerSalesUserId() { return ownerSalesUserId; }
    public void setOwnerSalesUserId(String ownerSalesUserId) { this.ownerSalesUserId = ownerSalesUserId; }
    public String getOwnerSalesName() { return ownerSalesName; }
    public void setOwnerSalesName(String ownerSalesName) { this.ownerSalesName = ownerSalesName; }
    public String getOwnerEmployeeCode() { return ownerEmployeeCode; }
    public void setOwnerEmployeeCode(String ownerEmployeeCode) { this.ownerEmployeeCode = ownerEmployeeCode; }
    public String getOwnerEmployeeNameSnapshot() { return ownerEmployeeNameSnapshot; }
    public void setOwnerEmployeeNameSnapshot(String ownerEmployeeNameSnapshot) { this.ownerEmployeeNameSnapshot = ownerEmployeeNameSnapshot; }
    public LocalDateTime getOrderDate() { return orderDate; }
    public void setOrderDate(LocalDateTime orderDate) { this.orderDate = orderDate; }
    public LocalDateTime getPaymentTime() { return paymentTime; }
    public void setPaymentTime(LocalDateTime paymentTime) { this.paymentTime = paymentTime; }
    public LocalDateTime getShipmentTime() { return shipmentTime; }
    public void setShipmentTime(LocalDateTime shipmentTime) { this.shipmentTime = shipmentTime; }
    public String getOrderStatusCode() { return orderStatusCode; }
    public void setOrderStatusCode(String orderStatusCode) { this.orderStatusCode = orderStatusCode; }
    public String getOrderTypeCode() { return orderTypeCode; }
    public void setOrderTypeCode(String orderTypeCode) { this.orderTypeCode = orderTypeCode; }
    public String getPaymentMethodCode() { return paymentMethodCode; }
    public void setPaymentMethodCode(String paymentMethodCode) { this.paymentMethodCode = paymentMethodCode; }
    public String getPaymentVoucherKeysJson() { return paymentVoucherKeysJson; }
    public void setPaymentVoucherKeysJson(String paymentVoucherKeysJson) { this.paymentVoucherKeysJson = paymentVoucherKeysJson; }
    public String getPaymentStatusCode() { return paymentStatusCode; }
    public void setPaymentStatusCode(String paymentStatusCode) { this.paymentStatusCode = paymentStatusCode; }
    public String getOutboundStatusCode() { return outboundStatusCode; }
    public void setOutboundStatusCode(String outboundStatusCode) { this.outboundStatusCode = outboundStatusCode; }
    public BigDecimal getTotalQuantity() { return totalQuantity; }
    public void setTotalQuantity(BigDecimal totalQuantity) { this.totalQuantity = totalQuantity; }
    public BigDecimal getOriginalAmount() { return originalAmount; }
    public void setOriginalAmount(BigDecimal originalAmount) { this.originalAmount = originalAmount; }
    public BigDecimal getDiscountRate() { return discountRate; }
    public void setDiscountRate(BigDecimal discountRate) { this.discountRate = discountRate; }
    public BigDecimal getDiscountAmount() { return discountAmount; }
    public void setDiscountAmount(BigDecimal discountAmount) { this.discountAmount = discountAmount; }
    public BigDecimal getPayableAmount() { return payableAmount; }
    public void setPayableAmount(BigDecimal payableAmount) { this.payableAmount = payableAmount; }
    public BigDecimal getPaidAmount() { return paidAmount; }
    public void setPaidAmount(BigDecimal paidAmount) { this.paidAmount = paidAmount; }
    public BigDecimal getUnpaidAmount() { return unpaidAmount; }
    public void setUnpaidAmount(BigDecimal unpaidAmount) { this.unpaidAmount = unpaidAmount; }
    public BigDecimal getSourceUnpaidAmount() { return sourceUnpaidAmount; }
    public void setSourceUnpaidAmount(BigDecimal sourceUnpaidAmount) { this.sourceUnpaidAmount = sourceUnpaidAmount; }
    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }
    public Integer getRevision() { return revision; }
    public void setRevision(Integer revision) { this.revision = revision; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedTime() { return createdTime; }
    public void setCreatedTime(LocalDateTime createdTime) { this.createdTime = createdTime; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getUpdatedTime() { return updatedTime; }
    public void setUpdatedTime(LocalDateTime updatedTime) { this.updatedTime = updatedTime; }
    public String getSyncedBy() { return syncedBy; }
    public void setSyncedBy(String syncedBy) { this.syncedBy = syncedBy; }
    public LocalDateTime getSyncedAt() { return syncedAt; }
    public void setSyncedAt(LocalDateTime syncedAt) { this.syncedAt = syncedAt; }
    public Integer getDeleted() { return deleted; }
    public void setDeleted(Integer deleted) { this.deleted = deleted; }
}
