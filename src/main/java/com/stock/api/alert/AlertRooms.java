package com.stock.api.alert;

import com.stock.api.market.stream.MarketEvent;
import com.stock.api.order.port.OrderGateway.Receipt;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.*;

@Service
public final class AlertRooms {
    private final Map<Long, AlertRoom> users = new HashMap<>();
    private final Map<Long, AlertRoom> scopes = new HashMap<>();

    /** Server bootstrap only. One replay room per user, with a distinct feed scope and virtual account. */
    public synchronized void bind(long userId, AlertRoom room) {
        if (userId <= 0 || users.containsKey(userId) || scopes.containsKey(room.scope())
                || users.values().stream().anyMatch(r -> r.account().equals(room.account())))
            throw new IllegalArgumentException("Duplicate or invalid alert binding");
        users.put(userId, room);
        scopes.put(room.scope(), room);
    }

    /** Supply a stable server-owned room ID for one recording. Restore before publishing the binding. */
    public void bind(long userId, AlertRoom room, DataSource database, UUID roomId) {
        if (userId <= 0) throw new IllegalArgumentException("Invalid user");
        // Never take the feed monitor while holding the registry lock. Playback calls us under that monitor.
        room.restore(userId, database, roomId);
        try {
            bind(userId, room);
        } catch (RuntimeException failure) {
            room.close();
            throw failure;
        }
    }

    public void unbind(long userId) {
        AlertRoom room;
        synchronized (this) {
            room = users.remove(userId);
            if (room == null) return;
            scopes.remove(room.scope());
        }
        room.close();
    }

    synchronized AlertRoom forUser(long userId) {
        if (userId <= 0) throw new ResponseStatusException(UNAUTHORIZED);
        var room = users.get(userId);
        if (room == null) throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        return room;
    }

    @EventListener
    public void market(MarketEvent event) {
        AlertRoom room;
        synchronized (this) { room = scopes.get(event.key().accountId()); }
        if (room != null) room.onMarket(event);
    }

    @EventListener
    public void order(Receipt receipt) {
        AlertRoom room;
        synchronized (this) {
            room = users.values().stream().filter(r -> r.account().equals(receipt.order().key().account()))
                    .findFirst().orElse(null);
        }
        if (room != null) room.receipt(receipt);
    }
}
