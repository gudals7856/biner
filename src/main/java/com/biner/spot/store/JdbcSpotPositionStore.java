package com.biner.spot.store;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

@Repository
@Profile("spot")
@RequiredArgsConstructor
public class JdbcSpotPositionStore implements SpotPositionStore {

    private final JdbcTemplate jdbc;

    @Override
    public Optional<State> find(String symbol) {
        List<State> rows = jdbc.query(
                "SELECT symbol, quantity, entry_price, pending_client_order_id, pending_side, updated_at "
                        + "FROM spot_trend_positions WHERE symbol = ?",
                (rs, i) -> new State(rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3),
                        rs.getString(4), rs.getString(5), rs.getTimestamp(6).toInstant()),
                symbol);
        return rows.stream().findFirst();
    }

    @Override
    public void save(State s) {
        jdbc.update("INSERT INTO spot_trend_positions (symbol, quantity, entry_price, pending_client_order_id, pending_side, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (symbol) DO UPDATE SET quantity = EXCLUDED.quantity, entry_price = EXCLUDED.entry_price, "
                        + "pending_client_order_id = EXCLUDED.pending_client_order_id, pending_side = EXCLUDED.pending_side, "
                        + "updated_at = EXCLUDED.updated_at",
                s.symbol(), s.quantity(), s.entryPrice(), s.pendingClientOrderId(), s.pendingSide(),
                Timestamp.from(s.updatedAt()));
    }
}
