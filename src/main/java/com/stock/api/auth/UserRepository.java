package com.stock.api.auth;

import java.util.Optional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

interface UserRepository extends Repository<User, Long> {
    Optional<User> findByProviderAndProviderUserId(String provider, String providerUserId);

    @Modifying
    @Query(value = """
            INSERT INTO users (provider, provider_user_id)
            VALUES (:provider, :providerUserId)
            ON CONFLICT (provider, provider_user_id) DO NOTHING
            """, nativeQuery = true)
    void insertIfAbsent(@Param("provider") String provider, @Param("providerUserId") String providerUserId);
}
