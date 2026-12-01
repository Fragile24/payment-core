package com.paymentcore.reconciliation;

import java.util.List;

public record ReconciliationRunDetail(ReconciliationRunView run, List<ReconciliationFindingView> findings) {
}
