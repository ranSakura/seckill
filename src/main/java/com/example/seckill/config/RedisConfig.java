package com.example.seckill.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Redis 序列化与 Lua 脚本 Bean 配置。
 *
 * <p>脚本在启动时从 classpath 读取并缓存为单例，业务侧通过 {@code RedisLuaScripts} 执行。
 * 各脚本的返回类型都是 Long，避免客户端序列化产生意外类型。</p>
 */
@Configuration
public class RedisConfig {

    /**
     * 显式声明 StringRedisTemplate，Key/Value/Hash 统一使用字符串序列化，
     * 保证 Redis 中可直接用 redis-cli 查看库存、用户集合和订单映射。
     */
    @Bean
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connectionFactory) {
        StringRedisTemplate template = new StringRedisTemplate();
        template.setConnectionFactory(connectionFactory);
        StringRedisSerializer serializer = new StringRedisSerializer();
        template.setKeySerializer(serializer);
        template.setValueSerializer(serializer);
        template.setHashKeySerializer(serializer);
        template.setHashValueSerializer(serializer);
        template.afterPropertiesSet();
        return template;
    }

    @Bean
    public DefaultRedisScript<Long> seckillScript() {
        return loadScript("lua/seckill.lua");
    }

    @Bean
    public DefaultRedisScript<Long> rollbackScript() {
        return loadScript("lua/rollback.lua");
    }

    @Bean
    public DefaultRedisScript<Long> rateLimitScript() {
        return loadScript("lua/rate_limit.lua");
    }

    @Bean
    public DefaultRedisScript<Long> restoreStockScript() {
        return loadScript("lua/restore_stock.lua");
    }

    private DefaultRedisScript<Long> loadScript(String path) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        try (InputStream input = new ClassPathResource(path).getInputStream()) {
            script.setScriptText(StreamUtils.copyToString(input, StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new IllegalStateException("加载 Redis Lua 脚本失败: " + path, ex);
        }
        script.setResultType(Long.class);
        return script;
    }
}
