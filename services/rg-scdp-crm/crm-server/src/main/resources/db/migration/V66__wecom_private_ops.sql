-- 二期企微私域能力：客户删除/流失感知字段 + 批量私发消息批次/任务/明细表 + 一键拉群任务表
ALTER TABLE crm_wecom_relation
    ADD COLUMN lost_reason VARCHAR(32) NULL,
    ADD COLUMN lost_at DATETIME(6) NULL,
    ADD KEY idx_wecom_relation_lost (tenant_id, active, lost_at);

CREATE TABLE crm_wecom_broadcast_batch (
    id BIGINT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    title VARCHAR(128) NOT NULL,
    text_content TEXT NULL,
    image_media_id VARCHAR(255) NULL,
    image_filename VARCHAR(128) NULL,
    link_title VARCHAR(128) NULL,
    link_desc VARCHAR(512) NULL,
    link_url VARCHAR(512) NULL,
    link_pic_url VARCHAR(512) NULL,
    target_mode VARCHAR(32) NOT NULL,
    total_customers INT NOT NULL,
    total_senders INT NOT NULL,
    accepted_senders INT NOT NULL,
    failed_senders INT NOT NULL,
    operator_user_id VARCHAR(64) NOT NULL,
    operator_name VARCHAR(128) NULL,
    created_at DATETIME(6) NOT NULL,
    KEY idx_wecom_broadcast_batch_tenant (tenant_id, created_at DESC, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_broadcast_task (
    id BIGINT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    batch_id BIGINT NOT NULL,
    sender_employee_id VARCHAR(64) NULL,
    sender_userid VARCHAR(128) NOT NULL,
    sender_name VARCHAR(128) NULL,
    sender_department_name VARCHAR(128) NULL,
    msgid VARCHAR(128) NULL,
    customer_count INT NOT NULL,
    submit_errcode INT NOT NULL DEFAULT 0,
    submit_errmsg VARCHAR(255) NULL,
    send_status VARCHAR(32) NOT NULL,
    sent_time DATETIME(6) NULL,
    delivered_count INT NOT NULL DEFAULT 0,
    undelivered_count INT NOT NULL DEFAULT 0,
    deleted_count INT NOT NULL DEFAULT 0,
    limit_count INT NOT NULL DEFAULT 0,
    remind_count INT NOT NULL DEFAULT 0,
    last_reminded_at DATETIME(6) NULL,
    last_synced_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL,
    KEY idx_wecom_broadcast_task_batch (tenant_id, batch_id, id),
    CONSTRAINT fk_wecom_broadcast_task_batch FOREIGN KEY (batch_id) REFERENCES crm_wecom_broadcast_batch (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_broadcast_recipient (
    id BIGINT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    batch_id BIGINT NOT NULL,
    task_id BIGINT NOT NULL,
    identity_id BIGINT NOT NULL,
    external_userid VARCHAR(192) NOT NULL,
    customer_name VARCHAR(128) NULL,
    display_id VARCHAR(64) NULL,
    sender_userid VARCHAR(128) NOT NULL,
    delivery_status VARCHAR(32) NOT NULL,
    send_time DATETIME(6) NULL,
    last_synced_at DATETIME(6) NULL,
    KEY idx_wecom_broadcast_rec_batch (tenant_id, batch_id, task_id, id),
    KEY idx_wecom_broadcast_rec_task_ext (tenant_id, task_id, external_userid),
    CONSTRAINT fk_wecom_broadcast_rec_task FOREIGN KEY (task_id) REFERENCES crm_wecom_broadcast_task (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE crm_wecom_group_invite (
    id BIGINT PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    launch_token VARCHAR(64) NOT NULL,
    group_name VARCHAR(128) NOT NULL,
    sales_employee_id VARCHAR(64) NULL,
    sales_userid VARCHAR(128) NOT NULL,
    sales_name VARCHAR(128) NULL,
    sales_department_name VARCHAR(128) NULL,
    creator_user_id VARCHAR(64) NOT NULL,
    creator_name VARCHAR(128) NULL,
    creator_userid VARCHAR(128) NULL,
    member_userids_json TEXT NOT NULL,
    member_names_json TEXT NOT NULL,
    external_userids_json TEXT NOT NULL,
    customer_summaries_json TEXT NOT NULL,
    customer_count INT NOT NULL,
    status VARCHAR(32) NOT NULL,
    notify_errcode INT NOT NULL DEFAULT 0,
    notify_errmsg VARCHAR(255) NULL,
    chat_id VARCHAR(128) NULL,
    created_at DATETIME(6) NOT NULL,
    completed_at DATETIME(6) NULL,
    UNIQUE KEY uk_wecom_group_invite_token (launch_token),
    KEY idx_wecom_group_invite_tenant (tenant_id, created_at DESC, id DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
