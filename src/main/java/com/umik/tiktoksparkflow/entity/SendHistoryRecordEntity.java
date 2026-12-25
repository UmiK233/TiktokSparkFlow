package com.umik.tiktoksparkflow.entity;

@com.fasterxml.jackson.annotation.JsonIgnoreProperties("bubbleConfirmed")
public record SendHistoryRecordEntity(
        String taskId,
        String targetNickname,
        String message,
        String sentAt
) {
}
