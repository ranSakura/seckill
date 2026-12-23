package com.example.seckill.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RedisPingHealthIndicatorTest {

    private RedisConnectionFactory connectionFactory;
    private RedisConnection connection;
    private RedisPingHealthIndicator indicator;

    @BeforeEach
    void setUp() {
        connectionFactory = mock(RedisConnectionFactory.class);
        connection = mock(RedisConnection.class);
        indicator = new RedisPingHealthIndicator(connectionFactory);
    }

    @Test
    void upWhenPingReturnsPong() {
        when(connectionFactory.getConnection()).thenReturn(connection);
        when(connection.ping()).thenReturn("PONG");

        Health health = indicator.health();

        assertEquals(Status.UP, health.getStatus());
        assertEquals("PONG", health.getDetails().get("ping"));
    }

    @Test
    void downWhenRedisIsUnavailable() {
        when(connectionFactory.getConnection()).thenThrow(new RuntimeException("connection refused"));

        Health health = indicator.health();

        assertEquals(Status.DOWN, health.getStatus());
        assertNotNull(health.getDetails().get("error"));
    }

    @Test
    void downWhenConnectionFailsDuringPing() {
        when(connectionFactory.getConnection()).thenReturn(connection);
        doThrow(new RuntimeException("broken pipe")).when(connection).ping();

        Health health = indicator.health();

        assertEquals(Status.DOWN, health.getStatus());
    }
}
