package com.stock.api.analysis;

import com.stock.api.order.application.PurchaseReader.Replay;
import com.stock.api.order.application.VirtualOrderService;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("demo & mock-orders & !prod")
@RequestMapping("/api/virtual-orders")
public final class ReplayBuyReasonController extends BuyReasonController {
    private final VirtualOrderService.Access room;

    public ReplayBuyReasonController(BuyReasonService reasons, VirtualOrderService.Access room) {
        super(reasons);
        this.room = room;
    }

    @ModelAttribute(name = "buyer", binding = false)
    Replay buyer() {
        var owner = room.requireOwner();
        return new Replay(owner.userId(), owner.account().id());
    }
}
