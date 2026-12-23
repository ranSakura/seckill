-- Seckill System - Day 1 初始化脚本
-- 适用：MySQL 8.0+（CHECK 约束需要 8.0.16+；本脚本可重复执行，且不会删除已有数据）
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

-- 种子管理员：admin / Admin@123456
-- INSERT IGNORE：重复执行不会覆盖已经修改过的管理员密码。
INSERT IGNORE INTO t_user (username, password, phone, role, status)
VALUES ('admin', '$2a$10$oI6bWHHjba1qSPPPyBHhGu1UxzojaeKCnNYy9WbUpSbKnT5yc9Yki', '13800000000', 'ADMIN', 1);
