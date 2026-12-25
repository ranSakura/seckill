package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.config.LimiterProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillRateLimiterTest {

    @Mock
    private RedisLuaScripts redisLuaScripts;

    private SeckillRateLimiter seckillRateLimiter;

    @BeforeEach
    void setUp() {
        LimiterProperties properties = new LimiterProperties();
        properties.setUserPerSecond(5);
        properties.setWindow(Duration.ofSeconds(1));
        seckillRateLimiter = new SeckillRateLimiter(redisLuaScripts, properties);
    }

    @Test
    void luaResultOneAllowsRequest() {
        when(redisLuaScripts.executeRateLimit(eq(2L), eq(5), eq(1000L), anyString(), eq(2000L)))
                .thenReturn(1L);

        assertTrue(seckillRateLimiter.tryAcquire(2L));
    }

    @Test
    void luaResultZeroRejectsRequest() {
        when(redisLuaScripts.executeRateLimit(eq(2L), eq(5), eq(1000L), anyString(), eq(2000L)))
                .thenReturn(0L);

        assertFalse(seckillRateLimiter.tryAcquire(2L));
    }

    @Test
    void luaFailureFailsClosed() {
        when(redisLuaScripts.executeRateLimit(eq(2L), eq(5), eq(1000L), anyString(), eq(2000L)))
                .thenReturn(-1L);

        BizException exception = assertThrows(BizException.class, () -> seckillRateLimiter.tryAcquire(2L));

        assertEquals(ErrorCode.SYSTEM_ERROR, exception.getErrorCode());
    }

    @Test
    void invalidWindowFailsClosedBeforeCallingRedis() {
        LimiterProperties properties = new LimiterProperties();
        properties.setWindow(Duration.ZERO);
        SeckillRateLimiter limiter = new SeckillRateLimiter(redisLuaScripts, properties);

        BizException exception = assertThrows(BizException.class, () -> limiter.tryAcquire(2L));

        assertEquals(ErrorCode.SYSTEM_ERROR, exception.getErrorCode());
        verifyNoInteractions(redisLuaScripts);
    }

    @Test
    void usesUniqueRequestMemberForEveryAttempt() {
        when(redisLuaScripts.executeRateLimit(eq(2L), eq(5), eq(1000L), anyString(), eq(2000L)))
                .thenReturn(1L);

        seckillRateLimiter.tryAcquire(2L);
        seckillRateLimiter.tryAcquire(2L);

        org.mockito.Mockito.verify(redisLuaScripts, org.mockito.Mockito.times(2))
                .executeRateLimit(eq(2L), eq(5), eq(1000L),
                        argThat((String member) -> member != null && !member.isBlank()), eq(2000L));
    }
}
