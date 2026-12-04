package io.seatengine.persistence;

import java.util.Collection;
import java.util.UUID;

/** Turns id lists into SQL array parameters. */
final class SqlArrays {

	private SqlArrays() {
	}

	/**
	 * UUIDs as a {@code String[]}, which the JDBC driver binds as {@code text[]}. Use with an
	 * explicit cast in SQL: {@code id = ANY(?::uuid[])}.
	 */
	static String[] uuids(Collection<UUID> ids) {
		return ids.stream().map(UUID::toString).toArray(String[]::new);
	}
}
