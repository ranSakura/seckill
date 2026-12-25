package com.example.seckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.seckill.entity.Activity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 活动 Mapper。
 */
public interface ActivityMapper extends BaseMapper<Activity> {

    /**
     * 发布活动：仅当当前状态为草稿 (0) 时更新为已发布 (1)。
     *
     * @return 受影响行数，0 表示状态已被其他请求改变
     */
    @Update("UPDATE t_activity SET status = 1 WHERE id = #{id} AND status = 0")
    int publish(@Param("id") Long id);

    /**
     * 发布失败补偿：仅当当前状态为已发布 (1) 时回滚为草稿 (0)。
     */
    @Update("UPDATE t_activity SET status = 0 WHERE id = #{id} AND status = 1")
    int revertPublish(@Param("id") Long id);

    /**
     * 管理端更新活动基础信息：只写白名单字段，并带上状态条件防止与并发发布竞争。
     * 不更新库存、状态等字段。
     */
    @Update("UPDATE t_activity SET title = #{title}, description = #{description}, " +
            "start_time = #{startTime}, end_time = #{endTime}, updated_at = #{updatedAt} " +
            "WHERE id = #{id} AND status = #{status}")
    int updateEditableFields(Activity activity);
}
