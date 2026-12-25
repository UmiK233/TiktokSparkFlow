package com.umik.tiktoksparkflow.mapper;

import com.umik.tiktoksparkflow.config.TiktokSenderConfiguration;
import com.umik.tiktoksparkflow.entity.SendHistoryRecordEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SendHistoryMapperTest {
    @TempDir
    Path tempDir;

    @Test
    void 兼容包含旧气泡字段的历史记录() {
        var record = new ObjectMapper().readValue("""
                {"taskId":"direct","targetNickname":"测试","message":"第一条",
                 "sentAt":"2026-12-25 00:32:06","bubbleConfirmed":false}
                """, SendHistoryRecordEntity.class);
        assertEquals("第一条", record.message());
    }

    @Test
    void 重复发送成功时分别记录() {
        TiktokSenderConfiguration configuration = new TiktokSenderConfiguration();
        configuration.setSendHistoryDir(tempDir.resolve("history").toString());
        SendHistoryMapper mapper = new SendHistoryMapper(configuration, new ObjectMapper());
        String sentAt = OffsetDateTime.now(ZoneId.of(configuration.getTimeZone())).toString();

        mapper.record(new SendHistoryRecordEntity("task-1", "测试好友甲", "第一次", sentAt));
        mapper.record(new SendHistoryRecordEntity("task-2", "测试好友甲", "第二次", sentAt));

        assertTrue(mapper.wasSentToday("测试好友甲"));
        assertEquals(2, mapper.records(mapper.today()).size());
        assertEquals("第一次", mapper.records(mapper.today()).get(0).message());
        assertEquals("第二次", mapper.records(mapper.today()).get(1).message());
    }
}
