package com.paymentcore.payment.outbox;

import java.util.List;
import java.util.UUID;

public record OutboxBatchReplayResponse(int replayedCount, List<UUID> replayedIds) {
}
