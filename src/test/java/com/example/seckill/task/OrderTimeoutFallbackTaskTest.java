package com.example.seckill.task;

import com.example.seckill.config.OrderProperties;
import com.example.seckill.entity.Order;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.service.OrderCloseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderTimeoutFallbackTaskTest {

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private OrderCloseService orderCloseService;

    private OrderProperties orderProperties;
    private OrderTimeoutFallbackTask task;

    @BeforeEach
    void setUp() {
        orderProperties = new OrderProperties();
        orderProperties.setCloseScanGrace(java.time.Duration.ofSeconds(5));
        orderProperties.setCloseScanBatchSize(100);
        task = new OrderTimeoutFallbackTask(orderMapper, orderCloseService, orderProperties);
    }

    @Test
    void scanClosesCandidatesFoundByQuery() {
        when(orderMapper.selectExpiredPending(any(LocalDateTime.class), eq(100)))
                .thenReturn(List.of(order("S1"), order("S2")));
        when(orderCloseService.closeOrder(eq("S1"), any(LocalDateTime.class))).thenReturn(new Order());
        when(orderCloseService.closeOrder(eq("S2"), any(LocalDateTime.class))).thenReturn(null);

        task.scanExpiredOrders();

        ArgumentCaptor<LocalDateTime> deadlineCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(orderMapper).selectExpiredPending(deadlineCaptor.capture(), eq(100));
        assertFalse(deadlineCaptor.getValue().isAfter(LocalDateTime.now().minusSeconds(4)));
        verify(orderCloseService).closeOrder(eq("S1"), any(LocalDateTime.class));
        verify(orderCloseService).closeOrder(eq("S2"), any(LocalDateTime.class));
    }

    @Test
    void emptyScanSkipsCloseService() {
        when(orderMapper.selectExpiredPending(any(LocalDateTime.class), eq(100))).thenReturn(List.of());

        task.scanExpiredOrders();

        verifyNoInteractions(orderCloseService);
    }

    @Test
    void singleOrderFailureDoesNotStopBatch() {
        when(orderMapper.selectExpiredPending(any(LocalDateTime.class), eq(100)))
                .thenReturn(List.of(order("S1"), order("S2")));
        doThrow(new RuntimeException("db down"))
                .when(orderCloseService).closeOrder(eq("S1"), any(LocalDateTime.class));
        when(orderCloseService.closeOrder(eq("S2"), any(LocalDateTime.class))).thenReturn(new Order());

        assertDoesNotThrow(task::scanExpiredOrders);

        verify(orderCloseService).closeOrder(eq("S2"), any(LocalDateTime.class));
    }

    @Test
    void configuredBatchSizeIsPassedToQuery() {
        orderProperties.setCloseScanBatchSize(7);
        when(orderMapper.selectExpiredPending(any(LocalDateTime.class), eq(7))).thenReturn(List.of());

        task.scanExpiredOrders();

        verify(orderMapper).selectExpiredPending(any(LocalDateTime.class), eq(7));
    }

    private Order order(String orderNo) {
        Order order = new Order();
        order.setOrderNo(orderNo);
        return order;
    }
}
