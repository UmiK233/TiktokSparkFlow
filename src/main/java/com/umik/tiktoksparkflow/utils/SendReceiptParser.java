package com.umik.tiktoksparkflow.utils;

import com.umik.tiktoksparkflow.vo.SendReceiptVO;
import com.microsoft.playwright.Response;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class SendReceiptParser {
    private static final Pattern DECISION_PATTERN = Pattern.compile(
            "\\\"decision\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"",
            Pattern.CASE_INSENSITIVE);
    private static final Set<String> REJECT_DECISIONS = Set.of(
            "KICK", "REJECT", "REJECTED", "DENY", "DENIED",
            "BLOCK", "BLOCKED", "FAIL", "FAILED");
    private static final Pattern EXPLICIT_ERROR = Pattern.compile(
            "\"success\"\\s*:\\s*false\\b|\"status_code\"\\s*:\\s*\"?(-?[1-9]\\d*)",
            Pattern.CASE_INSENSITIVE);

    public SendReceiptVO parse(Response response) {
        String body;
        try {
            body = new String(response.body(), StandardCharsets.UTF_8);
        } catch (RuntimeException error) {
            throw new IllegalStateException("无法读取抖音发送回执，未写入成功记录", error);
        }
        String decision = "";
        Matcher matcher = DECISION_PATTERN.matcher(body);
        if (matcher.find()) {
            decision = matcher.group(1).trim().toUpperCase(Locale.ROOT);
        }
        boolean transportOk = response.status() >= 200 && response.status() < 300;
        Matcher failure = EXPLICIT_ERROR.matcher(body);
        boolean explicitFailure = failure.find();
        if (explicitFailure && !REJECT_DECISIONS.contains(decision)) {
            decision = failure.group(1) == null ? "success=false" : "status_code=" + failure.group(1);
        }
        boolean accepted = transportOk && !REJECT_DECISIONS.contains(decision) && !explicitFailure;
        return new SendReceiptVO(response.status(), decision, accepted, body.length(),
                response.headerValue("x-tt-logid"));
    }
}
