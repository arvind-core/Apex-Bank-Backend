package com.apexbank.modules.notification.application;

import com.apexbank.modules.notification.infrastructure.persistence.NotificationDeliveryStore;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.email.EmailDeliveryException;
import java.time.Clock;
import jakarta.annotation.PreDestroy;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(propagation = Propagation.NEVER)
public class NotificationDelivery {
    private final NotificationDeliveryStore store;
    private final EmailSender email;
    private final ObjectProvider<NotificationTelegramSender> telegram;
    private final Clock clock;
    private final ThreadPoolExecutor emailCalls = providerPool();
    private final ThreadPoolExecutor telegramCalls = providerPool();

    public NotificationDelivery(NotificationDeliveryStore store, EmailSender email,
                                ObjectProvider<NotificationTelegramSender> telegram, Clock clock) {
        this.store = store;
        this.email = email;
        this.telegram = telegram;
        this.clock = clock;
    }

    public enum Channel { EMAIL, TELEGRAM }

    /** Queue-safe payload. Lease ownership changes whenever a delivery is republished or claimed. */
    public record Receipt(UUID deliveryId, UUID leaseOwner) {}

    public Optional<Receipt> reservePublication(Channel channel) {
        store.expireExhausted(channel, true);
        return store.claim(channel, true);
    }

    public void completePublication(Channel channel, Receipt receipt, boolean accepted) {
        store.completePublication(channel, receipt, accepted);
    }

    public boolean sendLocal(Channel channel) {
        if (!available(channel)) {
            return false;
        }
        store.expireExhausted(channel, false);
        var claim = store.claim(channel, false);
        return claim.isPresent() && send(channel, claim.get());
    }

    public boolean receive(Channel channel, Receipt receipt) {
        if (!available(channel)) {
            return false;
        }
        return store.claimReceipt(channel, receipt).filter(claim -> send(channel, claim)).isPresent();
    }

    /** A stale or duplicate receipt is complete. An unavailable sender must leave the receipt unacknowledged. */
    public boolean acknowledgeQueued(Channel channel, Receipt receipt) {
        if (!available(channel)) {
            return false;
        }
        store.claimReceipt(channel, receipt).ifPresent(claim -> send(channel, claim));
        return true;
    }

    private boolean available(Channel channel) {
        return channel == Channel.EMAIL || telegram.getIfAvailable() != null;
    }

    private boolean send(Channel channel, Receipt claim) {
        Outcome outcome;
        long retryAfterSeconds = 0;
        try {
            var executor = channel == Channel.EMAIL ? emailCalls : telegramCalls;
            var call = executor.submit(() -> invoke(channel, claim));
            try {
                outcome = call.get(12, TimeUnit.SECONDS);
            } catch (TimeoutException timeout) {
                call.cancel(true);
                outcome = Outcome.UNKNOWN;
            } catch (InterruptedException interrupted) {
                call.cancel(true);
                Thread.currentThread().interrupt();
                outcome = Outcome.UNKNOWN;
            } catch (ExecutionException failure) {
                outcome = Outcome.UNKNOWN;
                if (failure.getCause() instanceof EmailDeliveryException smtp) {
                    outcome = switch (smtp.acceptance()) {
                        case UNKNOWN -> Outcome.UNKNOWN;
                        case RETRYABLE_REFUSAL -> Outcome.RETRYABLE_REFUSAL;
                        case REFUSED -> Outcome.REJECTED;
                    };
                } else if (failure.getCause() instanceof TelegramDeliveryFailure telegramFailure) {
                    retryAfterSeconds = telegramFailure.retryAfterSeconds();
                    if (telegramFailure.rejected()) {
                        outcome = Outcome.REJECTED;
                    } else if (retryAfterSeconds > 0) {
                        outcome = Outcome.THROTTLED;
                    }
                }
            }
        } catch (RejectedExecutionException busy) {
            outcome = Outcome.BUSY;
        }
        store.completeSend(channel, claim, outcome, retryAfterSeconds);
        return true;
    }

    private Outcome invoke(Channel channel, Receipt claim) {
        var target = store.beginSubmission(channel, claim);
        if (target.isEmpty()) {
            return Outcome.SUPPRESSED;
        }
        var message = target.get();
        if (Thread.currentThread().isInterrupted() || !clock.instant().isBefore(message.validUntil())) {
            return Outcome.SUPPRESSED;
        }
        if (channel == Channel.EMAIL) {
            email.send(message.email(), message.title(), message.message());
        } else {
            telegram.getObject().send(message.chatId(), "Apex Bank: Your Telegram connection was confirmed.");
        }
        return Outcome.SENT;
    }

    public enum Outcome { SENT, UNKNOWN, BUSY, SUPPRESSED, REJECTED, RETRYABLE_REFUSAL, THROTTLED }

    @PreDestroy
    void shutdown() {
        emailCalls.shutdownNow();
        telegramCalls.shutdownNow();
    }

    private static ThreadPoolExecutor providerPool() {
        return new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
                Thread.ofVirtual().factory());
    }
}
