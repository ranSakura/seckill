-- Seckill System - Day 1–Day 3 初始化脚本
-- 适用：MySQL 8.0+（CHECK 约束需要 8.0.16+；本脚本可重复执行，且不会删除已有数据）
-- 表：用户、活动、优惠券、订单、用户券；Day 3 新增 t_user_coupon。
-- 默认管理员账号：admin / Admin@123456（仅用于本地开发，请勿用于生产）

SET NAMES utf8mb4;

CREATE DATABASE IF NOT EXISTS seckill
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_unicode_ci;

USE seckill;

CREATE TABLE IF NOT EXISTS t_user
(
    id         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '用户ID',
    username   VARCHAR(32)  NOT NULL COMMENT '登录用户名',
    password   VARCHAR(100) NOT NULL COMMENT 'BCrypt 哈希',
    phone      VARCHAR(20)  DEFAULT NULL COMMENT '手机号',
    role       VARCHAR(16)  NOT NULL DEFAULT 'USER' COMMENT '角色：USER / ADMIN',
    status     TINYINT      NOT NULL DEFAULT 1 COMMENT '1 正常，0 禁用',
    created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_username (username)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '用户表';

CREATE TABLE IF NOT EXISTS t_activity
(
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '活动ID',
    title       VARCHAR(100) NOT NULL COMMENT '活动标题',
    description VARCHAR(500) DEFAULT NULL COMMENT '活动描述',
    start_time  DATETIME     NOT NULL COMMENT '活动开始时间',
    end_time    DATETIME     NOT NULL COMMENT '活动结束时间',
    status      TINYINT      NOT NULL DEFAULT 0 COMMENT '0 草稿，1 已发布，2 已结束',
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_activity_status_start (status, start_time)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '秒杀活动表';

CREATE TABLE IF NOT EXISTS t_seckill_coupon
(
    id              BIGINT         NOT NULL AUTO_INCREMENT COMMENT '优惠券ID',
    activity_id     BIGINT         NOT NULL COMMENT '所属活动ID',
    name            VARCHAR(100)   NOT NULL COMMENT '优惠券名称',
    face_value      DECIMAL(10, 2) NOT NULL COMMENT '面额（元）',
    price           DECIMAL(10, 2) NOT NULL DEFAULT 0.00 COMMENT '抢购价（元）',
    total_stock     INT            NOT NULL COMMENT '总库存',
    available_stock INT            NOT NULL COMMENT '可用库存（数据库兜底扣减字段）',
    created_at      DATETIME       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      DATETIME       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_coupon_activity (activity_id),
    CONSTRAINT chk_coupon_stock CHECK (total_stock >= 0 AND available_stock >= 0 AND available_stock <= total_stock)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '秒杀优惠券表';

CREATE TABLE IF NOT EXISTS t_order
(
    id          BIGINT         NOT NULL AUTO_INCREMENT COMMENT '订单ID',
    order_no    VARCHAR(32)    NOT NULL COMMENT '订单号（业务唯一）',
    user_id     BIGINT         NOT NULL COMMENT '用户ID',
    activity_id BIGINT         NOT NULL COMMENT '活动ID',
    coupon_id   BIGINT         NOT NULL COMMENT '优惠券ID',
    amount      DECIMAL(10, 2) NOT NULL COMMENT '抢购价快照（元）',
    status      TINYINT        NOT NULL DEFAULT 0 COMMENT '0 待支付，1 已支付，2 已关闭',
    expire_at   DATETIME(6)    NOT NULL COMMENT '支付截止时间',
    paid_at     DATETIME(6)    DEFAULT NULL COMMENT '支付时间',
    closed_at   DATETIME(6)    DEFAULT NULL COMMENT '关闭时间',
    created_at  DATETIME       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no),
    UNIQUE KEY uk_user_activity (user_id, activity_id),
    KEY idx_order_status_expire (status, expire_at),
    KEY idx_order_user_created (user_id, created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '秒杀订单表（一人一活动的最终兜底约束）';

-- 兼容更早版本初始化的数据库：订单超时时间必须保留微秒精度。
-- 否则 Java 的 LocalDateTime 会被 DATETIME 四舍五入到秒，延迟关单消息可能
-- 在 expire_at 之前几毫秒到达，CAS 关单失败后消息被 ACK，只能等兜底任务补关。
ALTER TABLE t_order
    MODIFY COLUMN expire_at DATETIME(6) NOT NULL COMMENT '支付截止时间',
    MODIFY COLUMN paid_at DATETIME(6) DEFAULT NULL COMMENT '支付时间',
    MODIFY COLUMN closed_at DATETIME(6) DEFAULT NULL COMMENT '关闭时间';

CREATE TABLE IF NOT EXISTS t_user_coupon
(
    id          BIGINT         NOT NULL AUTO_INCREMENT COMMENT '用户券ID',
    user_id     BIGINT         NOT NULL COMMENT '用户ID',
    coupon_id   BIGINT         NOT NULL COMMENT '优惠券ID',
    order_no    VARCHAR(32)    NOT NULL COMMENT '来源订单号',
    face_value  DECIMAL(10, 2) NOT NULL COMMENT '发放时的面额快照（元）',
    status      TINYINT        NOT NULL DEFAULT 0 COMMENT '0 未使用，1 已使用，2 已过期',
    received_at DATETIME       NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发放时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no),
    KEY idx_user (user_id),
    KEY idx_user_received (user_id, received_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci COMMENT = '用户优惠券表（支付成功发放，一单一券）';

-- 种子管理员：admin / Admin@123456
-- INSERT IGNORE：重复执行不会覆盖已经修改过的管理员密码。
INSERT IGNORE INTO t_user (username, password, phone, role, status)
VALUES ('admin', '$2a$10$oI6bWHHjba1qSPPPyBHhGu1UxzojaeKCnNYy9WbUpSbKnT5yc9Yki', '13800000000', 'ADMIN', 1);
