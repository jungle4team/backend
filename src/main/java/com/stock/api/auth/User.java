package com.stock.api.auth;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "users")
class User {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    enum Status { PENDING, ACTIVE, WITHDRAWN }

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status = Status.PENDING;

    @Column(name = "kis_connected_at")
    private Instant kisConnectedAt;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    protected User() {}

    Status status() { return status; }
    boolean kisConnected() { return kisConnectedAt != null; }

    Long getId() {
        return id;
    }
}
