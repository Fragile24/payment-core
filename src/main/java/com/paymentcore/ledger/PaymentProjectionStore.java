package com.paymentcore.ledger;

import com.paymentcore.common.api.PageResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * SQL writes and reads for the {@code payment_projection} read model.
 *
 * <p>The upsert is a single statement, not "select then insert or update". That
 * matters for two reasons: concurrent consumer instances cannot interleave
 * between the read and the write, and the {@code WHERE} clause implements the
 * ordering rule atomically — a delivery whose aggregate version is not newer
 * than the stored one is ignored, no matter how many times it arrives or in
 * which order.</p>
 */
@Repository
public class PaymentProjectionStore {

	private static final String UPSERT = """
			INSERT INTO payment_projection (payment_id, status, amount, currency, version, updated_at)
			VALUES (?, ?, ?, ?, ?, now())
			ON CONFLICT (payment_id) DO UPDATE SET
			    status = excluded.status,
			    amount = excluded.amount,
			    currency = excluded.currency,
			    version = excluded.version,
			    updated_at = now()
			""";

	/**
	 * The consumer path: a delivery never moves the projection backwards.
	 */
	private static final String APPLY = UPSERT + "WHERE payment_projection.version < excluded.version";

	/**
	 * The repair path: the source of truth wins, even if the projection was
	 * corrupted with a bogus version. The version is reset to the source version,
	 * so stale event deliveries are ignored again afterwards.
	 */
	private static final String OVERWRITE = UPSERT;

	private static final RowMapper<PaymentProjectionView> VIEW_ROW_MAPPER = (rs,
			rowNum) -> new PaymentProjectionView(rs.getObject("payment_id", UUID.class), rs.getString("status"),
					rs.getBigDecimal("amount"), rs.getString("currency"), rs.getLong("version"),
					rs.getTimestamp("updated_at").toInstant());

	private final JdbcTemplate jdbc;

	public PaymentProjectionStore(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public void apply(ProjectionRow row) {
		jdbc.update(APPLY, row.paymentId(), row.status(), row.amount(), row.currency(), row.version());
	}

	/**
	 * Rebuilds one projection row from the source of truth, ignoring the version
	 * guard.
	 */
	public void overwrite(ProjectionRow row) {
		jdbc.update(OVERWRITE, row.paymentId(), row.status(), row.amount(), row.currency(), row.version());
	}

	public Optional<PaymentProjectionView> findById(UUID paymentId) {
		List<PaymentProjectionView> rows = jdbc.query("""
				SELECT payment_id, status, amount, currency, version, updated_at
				FROM payment_projection
				WHERE payment_id = ?
				""", VIEW_ROW_MAPPER, paymentId);
		return rows.stream().findFirst();
	}

	public PageResponse<PaymentProjectionView> search(PaymentProjectionFilter filter, int page, int size) {
		List<String> predicates = new ArrayList<>();
		List<Object> params = new ArrayList<>();
		if (filter.status() != null) {
			predicates.add("status = ?");
			params.add(filter.status());
		}
		if (filter.currency() != null) {
			predicates.add("currency = ?");
			params.add(filter.currency());
		}
		if (filter.minAmount() != null) {
			predicates.add("amount >= ?");
			params.add(filter.minAmount());
		}
		if (filter.maxAmount() != null) {
			predicates.add("amount <= ?");
			params.add(filter.maxAmount());
		}
		if (filter.updatedAfter() != null) {
			predicates.add("updated_at >= ?");
			params.add(Timestamp.from(filter.updatedAfter()));
		}
		if (filter.updatedBefore() != null) {
			predicates.add("updated_at <= ?");
			params.add(Timestamp.from(filter.updatedBefore()));
		}

		String whereClause = predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates);
		long total = Objects.requireNonNullElse(
				jdbc.queryForObject("SELECT count(*) FROM payment_projection" + whereClause, Long.class,
						params.toArray()),
				0L);

		List<Object> pageParams = new ArrayList<>(params);
		pageParams.add(size);
		pageParams.add((long) page * size);
		List<PaymentProjectionView> rows = jdbc.query("""
				SELECT payment_id, status, amount, currency, version, updated_at
				FROM payment_projection
				""" + whereClause + " ORDER BY updated_at DESC, payment_id DESC LIMIT ? OFFSET ?", VIEW_ROW_MAPPER,
				pageParams.toArray());
		return PageResponse.of(rows, page, size, total);
	}

}
