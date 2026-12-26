package com.umik.tiktoksparkflow.service.impl;

import com.umik.tiktoksparkflow.browser.BrowserRuntime;
import com.umik.tiktoksparkflow.browser.TiktokCreatorClient;
import com.umik.tiktoksparkflow.browser.SingleUserProfileGuard;
import com.umik.tiktoksparkflow.config.TiktokSenderConfiguration;
import com.umik.tiktoksparkflow.dto.BulkSendCommand;
import com.umik.tiktoksparkflow.dto.SendCommand;
import com.umik.tiktoksparkflow.entity.SendHistoryRecordEntity;
import com.umik.tiktoksparkflow.mapper.FriendSelectionMapper;
import com.umik.tiktoksparkflow.mapper.FriendListMapper;
import com.umik.tiktoksparkflow.mapper.SendHistoryMapper;
import com.umik.tiktoksparkflow.service.SendService;
import com.umik.tiktoksparkflow.service.RuntimeSettingsService;
import com.umik.tiktoksparkflow.utils.Gmt8Time;
import com.umik.tiktoksparkflow.utils.SendReceiptParser;
import com.umik.tiktoksparkflow.vo.BulkSendVO;
import com.umik.tiktoksparkflow.vo.SendResultVO;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

@Service
public class SendServiceImpl implements SendService {
    private final TiktokSenderConfiguration configuration;
    private final SendReceiptParser receiptParser;
    private final SingleUserProfileGuard profileGuard;
    private final BrowserRuntime browserRuntime;
    private final FriendSelectionMapper selectionMapper;
    private final FriendListMapper friendListMapper;
    private final SendHistoryMapper historyMapper;
    private final RuntimeSettingsService runtimeSettingsService;

    public SendServiceImpl(
            TiktokSenderConfiguration configuration,
            SendReceiptParser receiptParser,
            SingleUserProfileGuard profileGuard,
            BrowserRuntime browserRuntime,
            FriendSelectionMapper selectionMapper,
            FriendListMapper friendListMapper,
            SendHistoryMapper historyMapper,
            RuntimeSettingsService runtimeSettingsService
    ) {
        this.configuration = configuration;
        this.receiptParser = receiptParser;
        this.profileGuard = profileGuard;
        this.browserRuntime = browserRuntime;
        this.selectionMapper = selectionMapper;
        this.friendListMapper = friendListMapper;
        this.historyMapper = historyMapper;
        this.runtimeSettingsService = runtimeSettingsService;
    }

    @Override
    public SendResultVO send(SendCommand command) {
        if (command.sendMessage()
                && !runtimeSettingsService.get().allowRepeatedSend()
                && historyMapper.wasSentToday(command.targetNickname())) {
            return SendResultVO.skippedAlreadySent(command.targetNickname());
        }
        try (SingleUserProfileGuard.Lease ignored = profileGuard.acquire()) {
            return browserRuntime.execute(page -> {
                var cached = friendListMapper.load();
                TiktokCreatorClient creator = new TiktokCreatorClient(
                        page, configuration, receiptParser, cached.friends());
                creator.requireAuthentication();
                var type = cached.conversationTypes().get(command.targetNickname());
                if (type == null) creator.selectFriend(command.targetNickname());
                else creator.selectFriend(command.targetNickname(), type);

                if (!command.sendMessage()) {
                    return checkOnly(creator, command.targetNickname(), command.message());
                }
                return submitAndRecord(creator, command.targetNickname(), command.message());
            });
        }
    }

    @Override
    public BulkSendVO sendSelected(BulkSendCommand command) {
        List<String> targets = selectionMapper.load().selectedFriends();
        if (targets.isEmpty()) {
            throw new IllegalArgumentException("尚未配置需要群发的好友");
        }

        try (SingleUserProfileGuard.Lease ignored = profileGuard.acquire()) {
            return browserRuntime.execute(page -> {
                var cached = friendListMapper.load();
                TiktokCreatorClient creator = new TiktokCreatorClient(
                        page, configuration, receiptParser, cached.friends());
                creator.requireAuthentication();
                List<SendResultVO> results = new ArrayList<>();

                for (int index = 0; index < targets.size(); index++) {
                    String target = targets.get(index);
                    try {
                        if (command.sendMessage()
                                && !runtimeSettingsService.get().allowRepeatedSend()
                                && historyMapper.wasSentToday(target)) {
                            results.add(SendResultVO.skippedAlreadySent(target));
                            continue;
                        }
                        var type = cached.conversationTypes().get(target);
                        if (type == null) creator.selectFriend(target);
                        else creator.selectFriend(target, type);
                        if (command.sendMessage()) {
                            results.add(submitAndRecord(creator, target, command.message()));
                        } else {
                            results.add(checkOnly(creator, target, command.message()));
                        }
                    } catch (RuntimeException error) {
                        String detail = error.getMessage() == null || error.getMessage().isBlank()
                                ? "发送失败，未返回具体原因"
                                : error.getMessage();
                        results.add(SendResultVO.failed(target, detail));
                    }

                    if (index < targets.size() - 1) {
                        page.waitForTimeout(configuration.getBulkSendInterval().toMillis());
                    }
                }
                return BulkSendVO.from(results);
            });
        }
    }

    private SendResultVO checkOnly(TiktokCreatorClient creator, String target, String message) {
        if (TiktokCreatorClient.NATIVE_SPARK.equals(message)) {
            creator.checkSparkPicker();
            return new SendResultVO(true, false, target, "已核对会话并找到原生大火花，未发送", null);
        }
        creator.checkSelectedConversation();
        return SendResultVO.selected(target);
    }

    private SendResultVO submitAndRecord(TiktokCreatorClient creator, String target, String message) {
        var receipt = creator.sendAndConfirm(message);
        historyMapper.record(new SendHistoryRecordEntity(
                "direct",
                target,
                message,
                Gmt8Time.now()));
        return SendResultVO.confirmed(target, receipt);
    }

}
