package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.config.LimiterProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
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
        seckillRateLimiter = new SeckillRateLimiter(redisLuaScripts, properties);
    }

    @Test
    void luaResultOneAllowsRequest() {
        when(redisLuaScripts.executeRateLimit(eq(2L), anyLong(), eq(5), eq(2L))).thenReturn(1L);

        assertTrue(seckillRateLimiter.tryAcquire(2L));
    }

    @Test
    void luaResultZeroRejectsRequest() {
        when(redisLuaScripts.executeRateLimit(eq(2L), anyLong(), anyInt(), anyLong())).thenReturn(0L);

        assertFalse(seckillRateLimiter.tryAcquire(2L));
    }

    @Test
    void luaFailureFailsClosed() {
        when(redisLuaScripts.executeRateLimit(eq(2L), anyLong(), anyInt(), anyLong())).thenReturn(-1L);

        BizException exception = assertThrows(BizException.class, () -> seckillRateLimiter.tryAcquire(2L));

        assertEquals(ErrorCode.SYSTEM_ERROR, exception.getErrorCode());
    }
}
