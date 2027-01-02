package com.stock.api.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("google & !demo")
class SignupService {
    private static final List<String> TERMS = List.of("svc", "risk", "views", "acts", "asks");
    private static final Set<String> INTERESTS = Set.of("반도체", "AI", "바이오", "이차전지", "자동차", "금융", "소비재", "콘텐츠");
    private final JdbcTemplate db;
    private final SignupTerms terms;

    SignupService(JdbcTemplate db, SignupTerms terms) {
        this.db = db;
        this.terms = terms;
    }

    record Signup(@Schema(description = "사용자에게 제시한 /api/auth/me의 termsVersion", maxLength = 32)
                  String termsVersion,
                  @Schema(example = "{\"svc\":true,\"risk\":true,\"views\":false,\"acts\":false,\"asks\":false}")
                  Map<String, Object> agreed, String nickname,
                  @Schema(allowableValues = {"단타", "스윙", "장투"}) String style, List<String> interests) {
        void validate(String currentVersion) {
            // 동의는 JSON boolean만 인정한다. 문자열 "true"나 숫자 1은 허용하지 않는다.
            if (!currentVersion.equals(termsVersion) || agreed == null
                    || !Boolean.TRUE.equals(agreed.get("svc")) || !Boolean.TRUE.equals(agreed.get("risk"))
                    || !TERMS.containsAll(agreed.keySet()) || agreed.values().stream().anyMatch(v -> !(v instanceof Boolean))
                    || nickname == null || nickname.isBlank() || nickname.strip().length() > 12
                    || nickname.chars().anyMatch(Character::isISOControl)
                    || style == null || !Set.of("단타", "스윙", "장투").contains(style)
                    || interests == null || interests.size() > INTERESTS.size()
                    || interests.stream().anyMatch(i -> i == null || !INTERESTS.contains(i))
                    || new HashSet<>(interests).size() != interests.size()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
        }
    }

    record MemberProfile(String nickname, String style, List<String> interests) {}

    @Transactional
    public void register(long userId, Signup input) {
        input.validate(terms.version());
        // 조건부 갱신으로 같은 회원의 동시 제출을 직렬화한다. 이후 저장 실패 시 상태도 롤백한다.
        if (db.update("UPDATE users SET status='ACTIVE' WHERE id=? AND status='PENDING'", userId) != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        db.update("""
                INSERT INTO user_profiles(user_id, nickname, investment_style, interests)
                VALUES (?, ?, ?, ?)
                """, userId, input.nickname().strip(), input.style(), input.interests().toArray(String[]::new));
        for (String kind : TERMS) {
            db.update("INSERT INTO user_consents(user_id, version, kind, accepted) VALUES (?, ?, ?, ?)",
                    userId, terms.version(), kind, Boolean.TRUE.equals(input.agreed().get(kind)));
        }
    }

    MemberProfile profile(long userId) {
        return db.query("SELECT nickname, investment_style, interests FROM user_profiles WHERE user_id=?",
                (rs, row) -> new MemberProfile(rs.getString(1), rs.getString(2),
                        List.of((String[]) rs.getArray(3).getArray())), userId).stream().findFirst().orElse(null);
    }
}
