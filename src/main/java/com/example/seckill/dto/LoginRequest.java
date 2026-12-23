package com.example.seckill.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 用户登录请求。
 */
@Data
@Schema(description = "用户登录请求")
public class LoginRequest {

    @NotBlank(message = "用户名不能为空")
    @Schema(description = "用户名", example = "alice_01")
    private String username;

    @NotBlank(message = "密码不能为空")
    @Schema(description = "密码", example = "Passw0rd!")
    private String password;
}
