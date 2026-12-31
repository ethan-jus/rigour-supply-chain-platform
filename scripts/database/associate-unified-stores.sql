-- 仅由已授权发布人执行。先发含 outbox 隔离的版本、备份并检查版本，再提供 @tenant、@batch、@operator 和本会话核实清单。
-- 清单仅含 customer_id,customer_revision,binding_hex,binding_revision,store_id,store_revision,order_count,proof。
-- 逐批执行，不使用 mysql --force。脚本无 COMMIT，执行器在同一连接核验后提交，失败或断线自动回滚。
USE rigour_crm;
SET SESSION innodb_lock_wait_timeout=5;
-- 老库为 0900，空库基线为 general。变量直接继承原客户及订单所在库的列排序规则，索引列不转型。
SET @t=(SELECT tenant_id FROM rigour_crm.crm_customer WHERE tenant_id=CONVERT(@tenant USING ascii) LIMIT 1);
SET @ot=(SELECT tenant_id FROM rigour_order.order_sales_order WHERE tenant_id=CONVERT(@tenant USING ascii) LIMIT 1);
SET @ot=IFNULL(@ot,CONVERT(@tenant USING ascii));
SET @m=CONVERT(@tenant USING utf8mb4) COLLATE utf8mb4_general_ci;
SET @b=UUID_TO_BIN(@tenant);
SET @batch=CONVERT(@batch USING utf8mb4) COLLATE utf8mb4_general_ci;
CREATE TEMPORARY TABLE checks_passed (
    stage VARCHAR(64) PRIMARY KEY, ok TINYINT NOT NULL CHECK (ok=1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
CREATE TEMPORARY TABLE approved (
    customer_id BIGINT PRIMARY KEY, customer_revision BIGINT NOT NULL, binding_hex CHAR(32) UNIQUE NOT NULL,
    binding_revision BIGINT NOT NULL, store_id BIGINT UNIQUE NOT NULL, store_revision BIGINT NOT NULL,
    order_count INT NOT NULL, proof VARCHAR(160) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
-- 默认禁止使用已有归店关系的门店。同一实体的其他独立订货账号须逐一复核并显式列出全部原关联。
CREATE TEMPORARY TABLE reviewed_same_store (
    store_id BIGINT NOT NULL, customer_id BIGINT PRIMARY KEY, link_id CHAR(36) UNIQUE NOT NULL,
    binding_hex CHAR(32) UNIQUE NOT NULL, link_revision BIGINT NOT NULL,
    KEY ix_reviewed_store(store_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
-- 同一旧客户下的其他订货宝客户 ID 逐条列明，未列全、被转绑或状态有变均拒绝。
CREATE TEMPORARY TABLE reviewed_bindings (
    customer_id BIGINT NOT NULL, binding_hex CHAR(32) PRIMARY KEY,
    binding_revision BIGINT NOT NULL, KEY ix_reviewed_customer(customer_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
-- APPROVED_ROWS
-- REVIEWED_BINDINGS
-- REVIEWED_SAME_STORE_ROWS
SET @n=(SELECT COUNT(*) FROM approved);
SET @extra=(SELECT COUNT(*) FROM reviewed_bindings);
SET @orders=(SELECT SUM(order_count) FROM approved);
INSERT INTO checks_passed VALUES ('input',@n BETWEEN 1 AND 100 AND IS_UUID(@tenant)
    AND IS_UUID(@batch) AND CHAR_LENGTH(@operator) BETWEEN 1 AND 36);
START TRANSACTION;
-- 与生命周期和删除同序，先按主键锁定本批门店，随后才锁既有来源和订单投影。
SELECT COUNT(*) INTO @locked_stores FROM approved a
STRAIGHT_JOIN crm_store_master s FORCE INDEX(PRIMARY)
 ON s.id=a.store_id AND s.tenant_id=@m AND s.revision=a.store_revision AND s.record_status='ACTIVE'
FOR UPDATE;
INSERT INTO checks_passed VALUES ('locked stores',@locked_stores=@n);
-- 只接受同一实体下已确认的旧关联。复核 CRM、订货宝原始 ID、订单投影及版本，不能补写、替换或恢复旧关联。
SELECT COUNT(*) INTO @reviewed FROM reviewed_same_store r
JOIN approved a ON a.store_id=r.store_id AND a.customer_id<>r.customer_id AND a.binding_hex<>r.binding_hex
JOIN crm_source_store_link l ON l.tenant_id=@m AND l.id=r.link_id AND l.store_id=r.store_id
    AND l.customer_id=r.customer_id AND l.binding_id=UNHEX(r.binding_hex) AND l.revision=r.link_revision
    AND l.status='ACTIVE' AND l.match_source_id IS NULL AND l.source_system='DINGHUOBAO'
    AND l.effective_from<=UNIX_TIMESTAMP(NOW(3))*1000 AND l.effective_to>UNIX_TIMESTAMP(NOW(3))*1000
JOIN rigour_order.order_customer_store_link k ON k.tenant_id=l.tenant_id AND k.link_id=l.id
    AND k.customer_id=l.customer_id AND k.store_id=l.store_id AND k.batch_id=l.run_id AND k.status='ACTIVE'
    AND k.effective_from=l.effective_from AND k.effective_to=l.effective_to
JOIN crm_customer c ON c.tenant_id=@t AND c.id=l.customer_id AND c.deleted=0 AND c.status_code='ACTIVE'
    AND BINARY c.customer_code=BINARY l.customer_code
JOIN crm_source_binding b ON b.tenant_id=@b AND b.id=l.binding_id AND b.connector_id=l.connector_id
    AND b.source_object_type='CUSTOMER' AND b.source_system='DINGHUOBAO' AND b.target_type='PARTY'
    AND b.target_id=c.party_id AND b.deleted=0 AND b.binding_status='RESOLVED'
    AND b.source_status IN ('A','T') AND b.source_presence='PRESENT'
    AND BINARY b.source_object_id=BINARY l.source_object_id AND BINARY b.source_code=BINARY l.source_code
    AND BINARY b.source_object_id=BINARY COALESCE(b.source_fields_json->>'$.clientGUID',b.source_fields_json->>'$.clientGuid')
WHERE CHAR_LENGTH(TRIM(a.proof))>=12
    AND NOT EXISTS (SELECT 1 FROM crm_source_store_link x WHERE x.tenant_id=@m AND x.status='ACTIVE'
        AND x.id<>l.id AND (x.binding_id=l.binding_id OR x.customer_id=l.customer_id))
FOR UPDATE;
INSERT INTO checks_passed SELECT 'reviewed accounts',COUNT(*)=@reviewed FROM reviewed_same_store;
-- 两端既有同店关联的条数也必须相等。上面已按客户键锁定清单内投影，此处仅核对数量，避免锁住其他店。
SELECT COUNT(*) INTO @prior_orders FROM approved a JOIN rigour_order.order_customer_store_link k
  ON k.tenant_id=@m AND k.store_id=a.store_id AND k.status='ACTIVE';
INSERT INTO checks_passed VALUES ('reviewed projections',@prior_orders=@reviewed);
-- 在同一事务内锁定主体的全量客户绑定，避免漏掉后加的账号。
SELECT COUNT(*) INTO @all_bindings FROM approved a
STRAIGHT_JOIN crm_customer c ON c.tenant_id=@t AND c.id=a.customer_id
STRAIGHT_JOIN crm_source_binding b FORCE INDEX(idx_crm_source_binding_target)
 ON b.tenant_id=@b AND b.target_id=c.party_id AND b.target_type='PARTY'
 AND b.source_system='DINGHUOBAO' AND b.source_object_type='CUSTOMER' AND b.deleted=0
FOR UPDATE;
INSERT INTO checks_passed VALUES ('locked customer bindings',@all_bindings=@n+@extra);
SELECT COUNT(*) INTO @extra_matched FROM reviewed_bindings x
JOIN approved a ON a.customer_id=x.customer_id AND a.binding_hex<>x.binding_hex
JOIN crm_customer c ON c.tenant_id=@t AND c.id=x.customer_id
JOIN crm_source_binding p ON p.tenant_id=@b AND p.id=UNHEX(a.binding_hex) AND p.primary_customer_source_id IS NULL
JOIN crm_source_binding b ON b.tenant_id=@b AND b.id=UNHEX(x.binding_hex) AND b.target_id=c.party_id
    AND b.connector_id=p.connector_id AND BINARY b.primary_customer_source_id=BINARY p.source_object_id
    AND b.deleted=0 AND b.revision=x.binding_revision AND b.target_type='PARTY'
    AND b.source_object_type='CUSTOMER' AND b.source_system='DINGHUOBAO' AND b.source_status IN ('A','T')
    AND b.binding_status='RESOLVED' AND b.source_presence='PRESENT' AND CHAR_LENGTH(TRIM(b.source_code))>0
    AND CHAR_LENGTH(TRIM(b.source_object_id))>0
    AND BINARY b.source_object_id=BINARY COALESCE(b.source_fields_json->>'$.clientGUID',b.source_fields_json->>'$.clientGuid')
WHERE CHAR_LENGTH(TRIM(a.proof))>=12
    AND NOT EXISTS (SELECT 1 FROM crm_source_store_link l WHERE l.tenant_id=@m AND l.binding_id=b.id AND l.status='ACTIVE')
FOR UPDATE;
INSERT INTO checks_passed VALUES ('verified additional bindings',@extra_matched=@extra);
-- 新增的来源、客户、门店在本批中均只能出现一次。任何清单以外的存量映射都阻止写入。

SELECT COUNT(*) INTO @matched FROM approved a
JOIN crm_customer c ON c.tenant_id=@t AND c.id=a.customer_id AND c.deleted=0 AND c.status_code='ACTIVE' AND c.revision=a.customer_revision
JOIN crm_source_binding b ON b.tenant_id=@b AND b.id=UNHEX(a.binding_hex) AND b.target_id=c.party_id
    AND b.primary_customer_source_id IS NULL AND b.deleted=0 AND b.revision=a.binding_revision AND b.target_type='PARTY'
    AND b.source_object_type='CUSTOMER' AND b.source_system='DINGHUOBAO' AND b.source_status IN ('A','T')
    AND b.binding_status='RESOLVED' AND b.source_presence='PRESENT' AND CHAR_LENGTH(TRIM(b.source_code))>0
    AND CHAR_LENGTH(TRIM(b.source_object_id))>0
    AND BINARY b.source_object_id=BINARY COALESCE(b.source_fields_json->>'$.clientGUID',b.source_fields_json->>'$.clientGuid')
JOIN crm_store_master s ON s.tenant_id=@m AND s.id=a.store_id AND s.record_status='ACTIVE'
    AND s.business_status IN ('OPEN','UNKNOWN') AND s.revision=a.store_revision AND s.merged_into_store_id IS NULL
JOIN crm_store_summary q ON q.tenant_id=s.tenant_id AND q.store_id=s.id AND q.record_status='ACTIVE'
    AND q.business_status=s.business_status AND q.admin_area_code=s.admin_area_code AND q.admin_area_version=s.admin_area_version
LEFT JOIN crm_store_ownership z ON z.tenant_id=s.tenant_id AND z.store_id=s.id AND z.id=q.current_ownership_id
WHERE ((q.pool_type='PUBLIC' AND q.owner_employee_id IS NULL AND q.current_ownership_id IS NULL)
    OR (q.pool_type='PRIVATE' AND z.owner_employee_id=q.owner_employee_id AND z.hold_reason IS NULL AND z.ended_at IS NULL
        AND z.started_at<=UTC_TIMESTAMP(6) AND z.deadline_at>UTC_TIMESTAMP(6) AND q.deadline_at>UTC_TIMESTAMP(6)))
    AND (SELECT COUNT(*) FROM crm_source_binding x WHERE x.tenant_id=@b AND x.target_id=c.party_id
        AND x.deleted=0 AND x.source_system='DINGHUOBAO' AND x.source_object_type='CUSTOMER')
        =1+(SELECT COUNT(*) FROM reviewed_bindings d WHERE d.customer_id=c.id)
    AND (SELECT COUNT(*) FROM crm_customer x WHERE x.tenant_id=@t AND x.party_id=c.party_id AND x.deleted=0)=1
    AND NOT EXISTS (SELECT 1 FROM crm_source_store_link l WHERE l.tenant_id=@m AND l.status='ACTIVE'
        AND (l.binding_id=b.id OR l.customer_id=c.id
             OR (l.store_id=s.id AND NOT EXISTS (SELECT 1 FROM reviewed_same_store r
                 WHERE r.store_id=l.store_id AND r.customer_id=l.customer_id AND r.link_id=l.id
                   AND r.binding_hex=HEX(l.binding_id) AND r.link_revision=l.revision))))
    AND NOT EXISTS (SELECT 1 FROM rigour_order.order_customer_store_link k WHERE k.tenant_id=@m AND k.customer_id=c.id)
FOR UPDATE;
INSERT INTO checks_passed VALUES ('verified identities',@matched=@n);
INSERT INTO checks_passed SELECT 'batch unused',COUNT(*)=0 FROM crm_source_store_link WHERE tenant_id=@m AND run_id=@batch;
SELECT COUNT(*) INTO @found FROM approved a STRAIGHT_JOIN rigour_order.order_sales_order o FORCE INDEX (idx_order_sales_customer) ON a.customer_id=o.customer_id
 WHERE o.tenant_id=@ot FOR UPDATE;
INSERT INTO checks_passed VALUES ('number of orders',@found=@orders);
INSERT INTO checks_passed SELECT 'customer order counts',COUNT(*)=0 FROM approved a WHERE
 (SELECT COUNT(*) FROM rigour_order.order_sales_order o WHERE o.tenant_id=@ot AND o.customer_id=a.customer_id)<>a.order_count;
INSERT INTO checks_passed SELECT 'unlinked orders',COUNT(*)=0 FROM approved a STRAIGHT_JOIN rigour_order.order_sales_order o FORCE INDEX (idx_order_sales_customer)
 ON a.customer_id=o.customer_id WHERE o.tenant_id=@ot
 AND (o.store_id IS NOT NULL OR o.store_link_id IS NOT NULL OR o.store_name_snapshot IS NOT NULL
 OR o.store_submission_status IS NOT NULL OR o.store_request_id IS NOT NULL OR o.ownership_id IS NOT NULL
 OR o.store_effective_at IS NOT NULL OR o.crm_fact_revision<>0);
INSERT INTO crm_source_store_link(tenant_id,id,connector_id,source_system,binding_id,source_object_id,source_code,
    customer_id,customer_code,historical_codes,store_id,branch_key,run_id,match_source_id,evidence_version,
    effective_from,effective_to,status,revision,approved_by,approved_at,approval_reason)
SELECT @m,UUID(),b.connector_id,b.source_system,b.id,b.source_object_id,b.source_code,c.id,c.customer_code,
    COALESCE((SELECT JSON_KEYS(JSON_OBJECTAGG(o.customer_code_snapshot,1)) FROM rigour_order.order_sales_order o
        WHERE o.tenant_id=@ot AND o.customer_id=c.id AND o.customer_code_snapshot IS NOT NULL
          AND BINARY o.customer_code_snapshot<>BINARY c.customer_code), JSON_ARRAY()),
    a.store_id,'',@batch,NULL,SHA2(CONCAT_WS('/',@tenant,@batch,c.id,c.revision,a.binding_hex,b.revision,a.store_id,a.store_revision,a.proof),256),
    0,253402300799999,'ACTIVE',1,@operator,UTC_TIMESTAMP(6),a.proof
FROM approved a JOIN crm_customer c ON c.tenant_id=@t AND c.id=a.customer_id
JOIN crm_source_binding b ON b.tenant_id=@b AND b.id=UNHEX(a.binding_hex);
SET @inserted=ROW_COUNT();
INSERT INTO checks_passed VALUES ('source links',@inserted=@n);
INSERT INTO crm_source_store_change(tenant_id,link_id,revision,before_value,after_value,actor_id,reason,occurred_at)
SELECT @m,l.id,1,JSON_OBJECT('orders',COALESCE((SELECT JSON_ARRAYAGG(JSON_OBJECT(
    'id',o.id,'revision',o.revision,'updated',DATE_FORMAT(o.updated_time,'%Y-%m-%d %H:%i:%s.%f'),
    'status',o.order_status_code,'deleted',o.deleted,'payable',o.payable_amount,'paid',o.paid_amount,
    'unpaid',o.unpaid_amount,'code',o.customer_code_snapshot,'owner',o.owner_employee_code,'region',o.region_code,
    'department',o.register_department_id,'store',o.store_id)) FROM rigour_order.order_sales_order o
    WHERE o.tenant_id=@ot AND o.customer_id=l.customer_id),JSON_ARRAY())),
    JSON_OBJECT('store',l.store_id,'batch',@batch,'customer',l.customer_id,'binding',HEX(l.binding_id),'source',l.source_object_id,
      'accounts',COALESCE((SELECT JSON_ARRAYAGG(JSON_OBJECT('binding',HEX(u.id),'source',u.source_object_id,
          'code',u.source_code,'revision',u.revision)) FROM reviewed_bindings x
          JOIN crm_source_binding u ON u.tenant_id=@b AND u.id=UNHEX(x.binding_hex)
          WHERE x.customer_id=l.customer_id),JSON_ARRAY())),
    @operator,l.approval_reason,UTC_TIMESTAMP(6)
FROM crm_source_store_link l WHERE tenant_id=@m AND run_id=@batch;
INSERT INTO checks_passed SELECT 'additional id audit',SUM(JSON_LENGTH(z.after_value,'$.accounts'))=@extra
 FROM crm_source_store_link l JOIN crm_source_store_change z ON z.tenant_id=l.tenant_id AND z.link_id=l.id AND z.revision=1
 WHERE l.tenant_id=@m AND l.run_id=@batch;
INSERT INTO rigour_order.order_customer_store_link(tenant_id,customer_id,link_id,batch_id,store_id,store_name,
    effective_from,effective_to,status)
SELECT @m,l.customer_id,l.id,l.run_id,l.store_id,s.name,l.effective_from,l.effective_to,l.status
FROM crm_source_store_link l JOIN crm_store_master s ON s.tenant_id=l.tenant_id AND s.id=l.store_id
WHERE l.tenant_id=@m AND l.run_id=@batch;
SET @projected=ROW_COUNT();
INSERT INTO checks_passed VALUES ('order projection',@projected=@n);
UPDATE rigour_order.order_customer_store_link l FORCE INDEX (ix_order_store_batch)
    STRAIGHT_JOIN rigour_order.order_sales_order o FORCE INDEX (idx_order_sales_customer)
    ON l.tenant_id=@m AND l.customer_id=o.customer_id AND l.batch_id=@batch AND l.status='ACTIVE'
SET o.store_id=l.store_id,o.store_link_id=l.link_id,o.store_name_snapshot=l.store_name,o.updated_time=o.updated_time
WHERE o.tenant_id=@ot AND o.store_id IS NULL AND o.store_link_id IS NULL AND o.ownership_id IS NULL
 AND o.store_submission_status IS NULL AND o.store_request_id IS NULL AND o.store_effective_at IS NULL AND o.crm_fact_revision=0;
SET @changed=ROW_COUNT();
INSERT INTO checks_passed VALUES ('changed only expected orders',@changed=@orders);
INSERT INTO checks_passed SELECT 'linked order identity',COUNT(*)=@orders
 FROM rigour_order.order_sales_order o JOIN rigour_order.order_customer_store_link k ON k.tenant_id=@m
 AND k.customer_id=o.customer_id AND k.store_id=o.store_id AND k.link_id=o.store_link_id
 JOIN crm_source_store_link l ON l.tenant_id=k.tenant_id AND l.id=k.link_id AND l.store_id=o.store_id
 WHERE o.tenant_id=@ot AND k.batch_id=@batch AND l.run_id=@batch AND l.status='ACTIVE' AND k.status='ACTIVE';
SELECT JSON_ARRAY('checked',@batch,@inserted,@changed,(SELECT COUNT(*) FROM checks_passed));
