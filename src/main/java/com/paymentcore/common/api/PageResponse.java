package com.paymentcore.common.api;

import org.springframework.data.domain.Page;

import java.util.List;
import java.util.function.LongSupplier;

public record PageResponse<T>(List<T> content, int page, int size, long totalElements, int totalPages) {

	public static <T> PageResponse<T> from(Page<T> page) {
		return new PageResponse<>(page.getContent(), page.getNumber(), page.getSize(), page.getTotalElements(),
				page.getTotalPages());
	}

	public static <T> PageResponse<T> of(List<T> content, int page, int size, long totalElements) {
		int totalPages = totalElements == 0 ? 0 : (int) Math.ceil((double) totalElements / size);
		return new PageResponse<>(content, page, size, totalElements, totalPages);
	}

	public static <T> PageResponse<T> fromSlice(List<T> rows, int page, int size, LongSupplier totalCountQuery) {
		long offset = (long) page * size;
		long total = canInferTotalWithoutCountQuery(rows, page, size) ? offset + rows.size()
				: totalCountQuery.getAsLong();
		return of(rows, page, size, total);
	}

	private static boolean canInferTotalWithoutCountQuery(List<?> rows, int page, int size) {
		boolean isPartialPage = rows.size() < size;
		boolean isFirstPageOrNonEmpty = page == 0 || !rows.isEmpty();
		return isPartialPage && isFirstPageOrNonEmpty;
	}

}
