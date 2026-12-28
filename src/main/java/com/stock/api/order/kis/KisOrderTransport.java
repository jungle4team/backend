package com.stock.api.order.kis;

import com.stock.api.order.port.OrderGateway.BrokerAccount;
import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;

/** Bound to one server-selected account. No retries, redirects or fallback. */
public interface KisOrderTransport {
    /** Resolve CANO and ACNT_PRDT_CD privately from account when building the final body. */
    record Request(BrokerAccount account, String path, String trId, Map<String, String> fields) {
        public Request { fields = Map.copyOf(fields); }
    }

    /** rt_cd, msg_cd, output.KRX_FWDG_ORD_ORGNO and output.ODNO. Never retain raw messages. */
    record Response(String resultCode, String messageCode, String branch, String orderNumber) {}

    record Reference(BrokerAccount account, LocalDate tradingDay, String branch, String orderNumber) {
        public Reference {
            Objects.requireNonNull(account);
            Objects.requireNonNull(tradingDay);
            if (!valid(branch, 5) || !valid(orderNumber, 10)) throw new IllegalArgumentException("Invalid KIS reference");
        }

        private static boolean valid(String value, int length) {
            return value != null && value.length() == length && value.matches("[0-9]+") && !value.matches("0+");
        }
    }

    record Available(Reference original, long possibleQuantity) {}

    /** Fresh KRX psbl_qty for exactly this account, day, organization and order. Fail on ambiguity. */
    Available available(Reference original);

    Response send(Request request);
}
