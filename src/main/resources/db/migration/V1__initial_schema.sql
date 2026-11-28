CREATE TABLE pv_user (
 id BIGINT AUTO_INCREMENT PRIMARY KEY, openid VARCHAR(128) NOT NULL UNIQUE,
 status VARCHAR(16) NOT NULL DEFAULT 'active', balance_cent BIGINT NOT NULL DEFAULT 0,
 credits INT NOT NULL DEFAULT 0, reserved INT NOT NULL DEFAULT 0,
 last_dispatched TIMESTAMP NULL, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 last_login_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 CHECK(balance_cent >= 0), CHECK(credits >= reserved), CHECK(reserved >= 0)
);
CREATE TABLE pv_order (
 order_id VARCHAR(40) PRIMARY KEY, user_id BIGINT NOT NULL, request_id VARCHAR(80) NOT NULL,
 package_id VARCHAR(40) NOT NULL, package_name VARCHAR(60) NOT NULL, credits INT NOT NULL,
 total_fee BIGINT NOT NULL, payment_mode VARCHAR(16) NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'pending',
 transaction_id VARCHAR(80) UNIQUE, payload TEXT NULL,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, paid_at TIMESTAMP NULL,
 UNIQUE(user_id,request_id), FOREIGN KEY(user_id) REFERENCES pv_user(id)
);
CREATE TABLE pv_credit_lot (
 order_id VARCHAR(40) PRIMARY KEY, user_id BIGINT NOT NULL, remaining_uses INT NOT NULL,
 remaining_cent BIGINT NOT NULL, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 FOREIGN KEY(user_id) REFERENCES pv_user(id), CHECK(remaining_uses >= 0), CHECK(remaining_cent >= 0)
);
CREATE TABLE pv_job (
 id VARCHAR(32) PRIMARY KEY, user_id BIGINT NOT NULL, request_id VARCHAR(80) NOT NULL,
 input_hash VARCHAR(64) NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'queued',
 progress INT NOT NULL DEFAULT 0, completed_panels VARCHAR(32) NOT NULL DEFAULT '', stage VARCHAR(160) NOT NULL DEFAULT '排队中', error VARCHAR(240) NULL,
 category VARCHAR(40) NULL, subcategory VARCHAR(80) NULL, product_name VARCHAR(100) NULL,
 charge_status VARCHAR(16) NOT NULL DEFAULT 'reserved', amount_cent BIGINT NOT NULL DEFAULT 0,
 lot_id VARCHAR(40) NULL, resume_count INT NOT NULL DEFAULT 0, worker_id VARCHAR(40) NULL,
 heartbeat TIMESTAMP NULL, started_at TIMESTAMP NULL,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 UNIQUE(user_id,request_id), FOREIGN KEY(user_id) REFERENCES pv_user(id)
);
CREATE INDEX idx_job_dispatch ON pv_job(status,created_at);
CREATE INDEX idx_job_user ON pv_job(user_id,created_at);
CREATE INDEX idx_order_user ON pv_order(user_id,created_at);
CREATE INDEX idx_lot_user ON pv_credit_lot(user_id,created_at);
CREATE TABLE pv_admission (id INT PRIMARY KEY);
INSERT INTO pv_admission(id) VALUES(1);
