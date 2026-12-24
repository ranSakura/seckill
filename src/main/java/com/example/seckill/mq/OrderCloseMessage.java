package com.example.seckill.mq;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 延迟关单消息。消息进入延迟队列后由队列级 TTL 控制到期时间，
 * 到期后通过 DLX 路由到关单队列。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OrderCloseMessage {

    private String orderNo;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime expireAt;
}
