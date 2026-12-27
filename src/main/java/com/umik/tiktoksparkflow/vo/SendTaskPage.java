package com.umik.tiktoksparkflow.vo;

import com.umik.tiktoksparkflow.enums.SendTaskItemStatus;
import com.umik.tiktoksparkflow.enums.SendTaskStatus;
import java.util.List;

public record SendTaskPage(List<Summary> items, int total, boolean hasActive, String verificationTaskId) {
    public record Summary(String taskId, SendTaskStatus status, String message, boolean sendMessage,
                          int total, int completed, int succeeded, int failed, int skipped,
                          String currentTarget, String createdAt, String startedAt, String finishedAt,
                          String detail, long historyWarnings) {
        public static Summary from(SendTaskVO task) {
            long warnings = task.results().stream()
                    .filter(item -> item.status() == SendTaskItemStatus.SENT_RECORD_FAILED).count();
            return new Summary(task.taskId(), task.status(), task.message(), task.sendMessage(),
                    task.total(), task.completed(), task.succeeded(), task.failed(), task.skipped(),
                    task.currentTarget(), task.createdAt(), task.startedAt(), task.finishedAt(),
                    task.detail(), warnings);
        }
    }
}
