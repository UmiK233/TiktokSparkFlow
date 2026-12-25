package com.umik.tiktoksparkflow.service;

import com.umik.tiktoksparkflow.browser.BrowserRuntime;
import com.umik.tiktoksparkflow.browser.SingleUserProfileGuard;
import com.umik.tiktoksparkflow.config.TiktokSenderConfiguration;
import com.umik.tiktoksparkflow.service.impl.LoginServiceImpl;
import com.umik.tiktoksparkflow.utils.SendReceiptParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoginPollingTest {
    @Test
    void overlappingRefreshAndQrShareStatusWithoutCachingLaterChecks(@TempDir Path profile) throws Exception {
        var config = new TiktokSenderConfiguration();
        config.setProfileDir(profile.toString());
        var runtime = mock(BrowserRuntime.class);
        var service = new LoginServiceImpl(config, new SendReceiptParser(), new SingleUserProfileGuard(),
                runtime, mock(LoginExpiryEmailNotifier.class));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(runtime.execute(any())).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return true;
        }).thenReturn(false);
        var pool = Executors.newFixedThreadPool(3);
        try {
            var first = pool.submit(service::status);
            assertTrue(started.await(3, TimeUnit.SECONDS));
            var refresh = pool.submit(service::status);
            var qr = pool.submit(service::qr);
            assertThrows(TimeoutException.class, () -> refresh.get(200, TimeUnit.MILLISECONDS));
            assertThrows(TimeoutException.class, () -> qr.get(200, TimeUnit.MILLISECONDS));
            release.countDown();
            assertTrue(first.get(3, TimeUnit.SECONDS).loggedIn());
            assertTrue(refresh.get(3, TimeUnit.SECONDS).loggedIn());
            assertTrue(qr.get(3, TimeUnit.SECONDS).loggedIn());
            verify(runtime, never()).executeForLogin(any());
            assertFalse(service.status().loggedIn());
            verify(runtime, times(2)).execute(any());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }
}
