package com.umik.tiktoksparkflow.vo;

public record SendResultVO(
        boolean success,
        boolean sent,
        String targetNickname,
        String detail,
        SendReceiptVO receipt
) {
    public static SendResultVO selected(String targetNickname) {
        return new SendResultVO(true, false, targetNickname,
                "已核对目标会话和输入框，未发送消息", null);
    }

    public static SendResultVO confirmed(String targetNickname, SendReceiptVO receipt) {
        return new SendResultVO(true, true, targetNickname, "抖音已接受发送请求，已记入发送历史", receipt);
    }

    public static SendResultVO failed(String targetNickname, String detail) {
        return new SendResultVO(false, false, targetNickname, detail, null);
    }

    public static SendResultVO skippedAlreadySent(String targetNickname) {
        return new SendResultVO(true, false, targetNickname,
                "今日已有成功发送记录，本次自动跳过", null);
    }
}
