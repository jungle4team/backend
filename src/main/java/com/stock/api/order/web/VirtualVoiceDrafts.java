package com.stock.api.order.web;

import com.stock.api.order.application.OrderDraft.Terms;

/** The voice interpreter may prepare a preview only. Final approval requires a separate user action. */
@FunctionalInterface
public interface VirtualVoiceDrafts {
    VirtualOrderController.View draft(Terms terms);
}
