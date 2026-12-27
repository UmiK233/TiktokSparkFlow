package com.umik.tiktoksparkflow.service;

import com.umik.tiktoksparkflow.dto.BulkSendCommand;
import com.umik.tiktoksparkflow.vo.SendTaskVO;
import com.umik.tiktoksparkflow.vo.SendTaskPage;

import java.util.List;

public interface SendTaskService {
    SendTaskVO create(BulkSendCommand command);
    SendTaskVO get(String taskId);
    List<SendTaskVO> list();
    SendTaskPage page(int page, int size);
    boolean hasActiveTask();
    SendTaskVO cancel(String taskId);
    SendTaskVO retryFailed(String taskId);
}
