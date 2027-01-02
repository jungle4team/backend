package com.stock.api.kis;

/** 서버가 확인한 회원 ID와 내부 계좌 ID로만 호출한다. 인증 정보는 kis 밖에 전달하지 않는다. */
public interface KisAuthenticatedClient {
    <T> T executeRead(long userId, long accountId, KisReadRequest<T> request);
}
