package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderNoGeneratorTest {

    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;

    private OrderNoGenerator orderNoGenerator;

    @BeforeEach
    void setUp() {
        orderNoGenerator = new OrderNoGenerator(redisTemplate);
    }

    @Test
    void generatesTimestampAndPaddedDailySequence() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(5L);

        String orderNo = orderNoGenerator.nextOrderNo();

        assertTrue(orderNo.matches("S\\d{22}"));
        assertTrue(orderNo.endsWith("00000005"));
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOperations).increment(keyCaptor.capture());
        assertTrue(keyCaptor.getValue().matches("seckill:seq:order:\\d{8}"));
        verify(redisTemplate, never()).expire(anyString(), eq(Duration.ofDays(2)));
    }

    @Test
    void firstSequenceOfDaySetsExpiry() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L);

        orderNoGenerator.nextOrderNo();

        verify(redisTemplate).expire(anyString(), eq(Duration.ofDays(2)));
    }

    @Test
    void nullIncrementResultIsSystemError() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(null);

        BizException exception = assertThrows(BizException.class, () -> orderNoGenerator.nextOrderNo());

        assertEquals(ErrorCode.SYSTEM_ERROR, exception.getErrorCode());
    }
}
