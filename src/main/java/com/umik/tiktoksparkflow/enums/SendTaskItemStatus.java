package com.umik.tiktoksparkflow.enums;

public enum SendTaskItemStatus {
    SELECTED,
    @com.fasterxml.jackson.annotation.JsonAlias("SUBMITTED")
    SENT,
    SENT_RECORD_FAILED,
    FAILED,
    SKIPPED_ALREADY_SENT
}
