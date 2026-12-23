package com.example.seckill.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 用户信息响应（不包含密码）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "用户信息")
public class UserVO {

    @Schema(description = "用户ID", example = "1")
    private Long id;

    @Schema(description = "用户名", example = "alice_01")
    private String username;

    @Schema(description = "手机号", example = "13800000001")
    private String phone;

    @Schema(description = "角色", example = "USER")
    private String role;

    @Schema(description = "注册时间", example = "2026-12-23 10:00:00")
    private LocalDateTime createdAt;
}
