package com.stock.api.analysis;

import com.stock.api.auth.AccountSession;
import com.stock.api.kis.KisProfiles;
import com.stock.api.order.application.PurchaseReader.Personal;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(KisProfiles.PERSONAL_PURCHASES)
@RequestMapping("/api/accounts/{accountId}")
@Tag(name = "매수 이유")
class PersonalBuyReasonController extends BuyReasonController {
    PersonalBuyReasonController(BuyReasonService reasons) {
        super(reasons);
    }

    @ModelAttribute(name = "buyer", binding = false)
    Personal buyer(@RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session, @PathVariable long accountId) {
        return new Personal(session.userId(), accountId);
    }
}
