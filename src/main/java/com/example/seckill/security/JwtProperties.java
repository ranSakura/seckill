package com.example.seckill.security;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * JWT 配置（seckill.jwt.*）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "seckill.jwt")
public class JwtProperties {

    /** HS256 签名密钥，至少 32 字节。 */
    private String secret;

    /** 令牌有效期。 */
    private Duration expire = Duration.ofHours(24);

    /** 签发者。 */
    private String issuer = "seckill-system";
}
