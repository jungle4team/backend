package com.stock.api.account;

import java.math.BigDecimal;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** 주문 Mock Server 초기화용 가상 잔고. 실계좌 조회나 주문 실행 경로에 연결하지 않는다. */
@Service
@Profile("local & order-mock & !prod")
public final class MockOrderAccount {
    public record Snapshot(String environment, String symbol, BigDecimal depositKrw, long heldQuantity,
                           BigDecimal buyableAmountKrw, long buyableQuantity, long sellableQuantity) {}

    public Snapshot initialSnapshot(String symbol, long priceKrw) {
        if (symbol == null || !symbol.matches("[0-9A-Z]{6}") || priceKrw <= 0) {
            throw new IllegalArgumentException("가상 잔고 조회 조건을 확인하세요.");
        }
        // 미체결 주문으로 20만 원과 2주가 묶인 상황을 재현한다.
        long held = "005930".equals(symbol) ? 10 : 0;
        long available = 800_000;
        return new Snapshot("MOCK", symbol, BigDecimal.valueOf(1_000_000), held,
                BigDecimal.valueOf(available), available / priceKrw, held == 0 ? 0 : held - 2);
    }
}
