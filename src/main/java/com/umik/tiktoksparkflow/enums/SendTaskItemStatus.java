package com.umik.tiktoksparkflow.enums;

public enum SendTaskItemStatus {
    SELECTED,
    @com.fasterxml.jackson.annotation.JsonAlias("SUBMITTED")
    SENT,
    FAILED,
    SKIPPED_ALREADY_SENT
}
