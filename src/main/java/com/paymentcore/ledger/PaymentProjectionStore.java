package com.paymentcore.ledger;

import com.paymentcore.common.api.PageResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PaymentProjectionStore {

	private static final String CLAIM_AND_APPLY_SQL = """
			WITH claimed AS (
			    INSERT INTO processed_events (event_id, consumer, processed_at)
			    VALUES (?, ?, now())
			    ON CONFLICT DO NOTHING
			    RETURNING 1
			),
			upserted AS (
			    INSERT INTO payment_projection (payment_id, status, amount, currency, version, updated_at)
			    SELECT ?::uuid, ?::varchar, ?::numeric, ?::varchar, ?::bigint, now()
			    FROM claimed
			    ON CONFLICT (payment_id) DO UPDATE SET
			        status = excluded.status,
			        amount = excluded.amount,
			        currency = excluded.currency,
			        version = excluded.version,
			        updated_at = now()
			    WHERE payment_projection.version < excluded.version
			)
			SELECT EXISTS (SELECT 1 FROM claimed)
			""";

	private static final String BATCH_UPSERT_SQL = """
			INSERT INTO payment_projection (payment_id, status, amount, currency, version, updated_at)
			SELECT u.payment_id, u.status, u.amount, u.currency, u.version, now()
			FROM unnest(?::uuid[], ?::varchar[], ?::numeric[], ?::varchar[], ?::bigint[])
			    AS u(payment_id, status, amount, currency, version)
			ON CONFLICT (payment_id) DO UPDATE SET
			    status = excluded.status,
			    amount = excluded.amount,
			    currency = excluded.currency,
			    version = excluded.version,
			    updated_at = now()
			WHERE payment_projection.status IS DISTINCT FROM excluded.status
			   OR payment_projection.amount IS DISTINCT FROM excluded.amount
			   OR payment_projection.currency IS DISTINCT FROM excluded.currency
			   OR payment_projection.version IS DISTINCT FROM excluded.version
			""";

	private static final String SELECT_PROJECTION_COLUMNS = """
			SELECT payment_id, status, amount, currency, version, updated_at
			FROM payment_projection
			""";

	private static final RowMapper<View> VIEW_ROW_MAPPER = (rs, rowNum) -> new View(
			rs.getObject("payment_id", UUID.class), rs.getString("status"), rs.getBigDecimal("amount"),
			rs.getString("currency"), rs.getLong("version"), rs.getTimestamp("updated_at").toInstant());

	private final JdbcTemplate jdbc;

	public PaymentProjectionStore(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public boolean claimAndApply(UUID eventId, String consumer, ProjectionRow row) {
		return Boolean.TRUE.equals(jdbc.queryForObject(CLAIM_AND_APPLY_SQL, Boolean.class, eventId, consumer,
				row.paymentId(), row.status(), row.amount(), row.currency(), row.version()));
	}

	public int overwriteAll(List<ProjectionRow> rows) {
		if (rows.isEmpty()) {
			return 0;
		}
		ProjectionColumns columns = ProjectionColumns.from(rows);
		return jdbc.update((Connection conn) -> {
			PreparedStatement ps = conn.prepareStatement(BATCH_UPSERT_SQL);
			ps.setArray(1, conn.createArrayOf("uuid", columns.paymentIds()));
			ps.setArray(2, conn.createArrayOf("varchar", columns.statuses()));
			ps.setArray(3, conn.createArrayOf("numeric", columns.amounts()));
			ps.setArray(4, conn.createArrayOf("varchar", columns.currencies()));
			ps.setArray(5, conn.createArrayOf("int8", columns.versions()));
			return ps;
		});
	}

	public Optional<View> findById(UUID paymentId) {
		return jdbc.query(SELECT_PROJECTION_COLUMNS + " WHERE payment_id = ?", VIEW_ROW_MAPPER, paymentId)
			.stream()
			.findFirst();
	}

	public PageResponse<View> search(PaymentProjectionFilter filter, int page, int size) {
		WhereClause where = buildWhereClause(filter);
		long offset = (long) page * size;
		List<View> rows = jdbc.query(
				SELECT_PROJECTION_COLUMNS + where.sql() + " ORDER BY updated_at DESC, payment_id DESC LIMIT ? OFFSET ?",
				VIEW_ROW_MAPPER, where.paramsWithPagination(size, offset));
		return PageResponse.fromSlice(rows, page, size, () -> countMatching(where));
	}

	private long countMatching(WhereClause where) {
		return Objects.requireNonNullElse(
				jdbc.queryForObject("SELECT count(*) FROM payment_projection" + where.sql(), Long.class,
						where.paramsArray()),
				0L);
	}

	private static WhereClause buildWhereClause(PaymentProjectionFilter filter) {
		List<String> predicates = new ArrayList<>();
		List<Object> params = new ArrayList<>();
		addPredicateIfPresent(predicates, params, "status = ?", filter.status());
		addPredicateIfPresent(predicates, params, "currency = ?", filter.currency());
		addPredicateIfPresent(predicates, params, "amount >= ?", filter.minAmount());
		addPredicateIfPresent(predicates, params, "amount <= ?", filter.maxAmount());
		addPredicateIfPresent(predicates, params, "updated_at >= ?", toTimestamp(filter.updatedAfter()));
		addPredicateIfPresent(predicates, params, "updated_at <= ?", toTimestamp(filter.updatedBefore()));
		String sql = predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates);
		return new WhereClause(sql, params);
	}

	private static void addPredicateIfPresent(List<String> predicates, List<Object> params, String predicate,
			Object value) {
		if (value != null) {
			predicates.add(predicate);
			params.add(value);
		}
	}

	private static Timestamp toTimestamp(Instant instant) {
		return instant != null ? Timestamp.from(instant) : null;
	}

	public record View(UUID paymentId, String status, BigDecimal amount, String currency, long version,
			Instant updatedAt) {
	}

	private record WhereClause(String sql, List<Object> params) {

		Object[] paramsArray() {
			return params.toArray();
		}

		Object[] paramsWithPagination(int size, long offset) {
			List<Object> pageParams = new ArrayList<>(params.size() + 2);
			pageParams.addAll(params);
			pageParams.add(size);
			pageParams.add(offset);
			return pageParams.toArray();
		}

	}

	private record ProjectionColumns(UUID[] paymentIds, String[] statuses, BigDecimal[] amounts, String[] currencies,
			Long[] versions) {

		static ProjectionColumns from(List<ProjectionRow> rows) {
			int count = rows.size();
			UUID[] paymentIds = new UUID[count];
			String[] statuses = new String[count];
			BigDecimal[] amounts = new BigDecimal[count];
			String[] currencies = new String[count];
			Long[] versions = new Long[count];
			for (int i = 0; i < count; i++) {
				ProjectionRow row = rows.get(i);
				paymentIds[i] = row.paymentId();
				statuses[i] = row.status();
				amounts[i] = row.amount();
				currencies[i] = row.currency();
				versions[i] = row.version();
			}
			return new ProjectionColumns(paymentIds, statuses, amounts, currencies, versions);
		}

	}

}
