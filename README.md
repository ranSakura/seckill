# Seckill System · 秒杀系统

一个面向校招/实习后端岗位的完整秒杀项目：单体分层架构，聚焦高并发场景下的库存一致性、幂等与可靠性设计。

> 当前处于 **Day 1：工程骨架与基础模块** 开发中，完成后本文件会更新为完整的启动与验收指南。

## 规划模块

- 用户注册 / 登录 / JWT 鉴权
- 活动列表与详情（Cache Aside + 空值缓存）
- 管理端创建活动、发布预热 Redis 库存
- Day 2–7：秒杀主链路（Redis + Lua 原子预扣、一人一单）、异步抢购资格、派单与支付、结束核对与离线压测

## 技术栈

Java 17 · Spring Boot 3.2.5 · MyBatis-Plus 3.5.5 · MySQL 8+ · Redis 6+ · RabbitMQ 3.x · JWT (jjwt 0.11.5) · Knife4j 4.5.0 · Maven

设计依据见 [seckill-system-plan.md](../seckill-system-plan.md)（项目计划，不随仓库提交）。
