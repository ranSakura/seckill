-- Day 4 数据一致性核对脚本（MySQL 8.0+，只读查询，不修改任何数据）
--
-- 使用方式（在仓库根目录执行）：
--   Linux/macOS:
--     docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4 \
--       --table seckill < scripts/consistency-check.sql
--   Windows PowerShell（PowerShell 不支持 < 重定向，请借助 cmd）:
--     cmd /c "docker compose exec -T mysql mysql -uroot -proot123 --default-character-set=utf8mb4 --table seckill < scripts\consistency-check.sql"
--   也可以把脚本里的 SELECT 语句逐条复制到 MySQL 客户端执行。
--
-- 说明：
-- 1. “库存恒等式”为 total_stock = available_stock + pending_count + paid_count。
--    关闭订单时数据库库存已经回补，所以 closed_count 不计入恒等式右侧。
-- 2. SQL 读不到 Redis。Redis 库存是否一致请使用
--    GET /api/v1/admin/activities/{id}/stats 中的 redisStock、dbStock、redisStockConsistent 字段，
--    或直接执行 GET seckill:stock:{activityId} 与数据库 available_stock 对比。
-- 3. 所有“异常”查询正常应返回 0 行。

-- 1. 每个活动的库存/订单总览
SELECT a.id                                                   AS activity_id,
       a.title                                                AS title,
       a.status                                               AS activity_status,
       c.total_stock                                          AS total_stock,
       c.available_stock                                      AS available_stock,
       COALESCE(o.order_count, 0)                             AS order_count,
       COALESCE(o.pending_count, 0)                           AS pending_count,
       COALESCE(o.paid_count, 0)                              AS paid_count,
       COALESCE(o.closed_count, 0)                            AS closed_count,
       CASE
           WHEN c.available_stock + COALESCE(o.pending_count, 0) + COALESCE(o.paid_count, 0) = c.total_stock
               THEN 'OK'
           ELSE 'MISMATCH'
           END                                                AS stock_identity,
       CASE
           WHEN c.available_stock BETWEEN 0 AND c.total_stock THEN 'OK'
           ELSE 'FAIL'
           END                                                AS stock_range
FROM t_activity a
         JOIN t_seckill_coupon c ON c.activity_id = a.id
         LEFT JOIN (
    SELECT activity_id,
           COUNT(*)                                             AS order_count,
           SUM(CASE WHEN status = 0 THEN 1 ELSE 0 END)          AS pending_count,
           SUM(CASE WHEN status = 1 THEN 1 ELSE 0 END)          AS paid_count,
           SUM(CASE WHEN status = 2 THEN 1 ELSE 0 END)          AS closed_count
    FROM t_order
    GROUP BY activity_id
) o ON o.activity_id = a.id
ORDER BY a.id;

-- 2. 库存恒等式或范围不成立的活动（正常 0 行）
SELECT a.id                                                   AS activity_id,
       c.total_stock,
       c.available_stock,
       COALESCE(o.pending_count, 0)                           AS pending_count,
       COALESCE(o.paid_count, 0)                              AS paid_count,
       c.available_stock + COALESCE(o.pending_count, 0) + COALESCE(o.paid_count, 0) AS calculated_stock
FROM t_activity a
         JOIN t_seckill_coupon c ON c.activity_id = a.id
         LEFT JOIN (
    SELECT activity_id,
           SUM(CASE WHEN status = 0 THEN 1 ELSE 0 END) AS pending_count,
           SUM(CASE WHEN status = 1 THEN 1 ELSE 0 END) AS paid_count
    FROM t_order
    GROUP BY activity_id
) o ON o.activity_id = a.id
WHERE c.available_stock < 0
   OR c.available_stock > c.total_stock
   OR c.available_stock + COALESCE(o.pending_count, 0) + COALESCE(o.paid_count, 0) <> c.total_stock;

-- 3. 缺少活动或优惠券的孤立数据（正常 0 行）
SELECT 'order_without_activity'                              AS anomaly_type,
       COUNT(*)                                               AS anomaly_count
FROM t_order o
         LEFT JOIN t_activity a ON a.id = o.activity_id
WHERE a.id IS NULL
UNION ALL
SELECT 'order_without_coupon',
       COUNT(*)
FROM t_order o
         LEFT JOIN t_seckill_coupon c ON c.id = o.coupon_id AND c.activity_id = o.activity_id
WHERE c.id IS NULL
UNION ALL
SELECT 'user_coupon_without_order',
       COUNT(*)
FROM t_user_coupon uc
         LEFT JOIN t_order o ON o.order_no = uc.order_no
WHERE o.id IS NULL
UNION ALL
SELECT 'activity_without_coupon',
       COUNT(*)
FROM t_activity a
         LEFT JOIN t_seckill_coupon c ON c.activity_id = a.id
WHERE c.id IS NULL;

-- 4. 同一用户在同一活动存在多笔有效订单（正常 0 行；数据库已有唯一索引兜底）
SELECT user_id, activity_id, COUNT(*) AS active_order_count
FROM t_order
WHERE status IN (0, 1)
GROUP BY user_id, activity_id
HAVING COUNT(*) > 1;

-- 5. 用户券重复发放（正常 0 行；uk_order_no 保证一单一券）
SELECT order_no, COUNT(*) AS coupon_count
FROM t_user_coupon
GROUP BY order_no
HAVING COUNT(*) > 1;
