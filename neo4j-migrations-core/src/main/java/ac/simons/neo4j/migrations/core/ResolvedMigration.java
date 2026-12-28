/*
 * Copyright 2020-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ac.simons.neo4j.migrations.core;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;

/**
 * All variants of a migration sharing the same version. At most one of them is active,
 * that is: It has either no assumptions at all or all of them are met. If there is no
 * active variant, the version as a whole will be skipped (and recorded as such).
 *
 * @param active the variant that can be applied, {@literal null} if there is none
 * @param unmet all variants with unmet assumptions
 * @author Michael J. Simons
 * @since 4.5.0
 */
record ResolvedMigration(@Nullable Migration active, List<Migration> unmet) {

	ResolvedMigration {
		if (active == null && unmet.isEmpty()) {
			throw new IllegalArgumentException("At least one variant of a migration is required");
		}
		unmet = List.copyOf(unmet);
	}

	/**
	 * {@return the active variant or the first one with unmet assumptions}
	 */
	Migration representative() {
		return (this.active != null) ? this.active : this.unmet.get(0);
	}

	MigrationVersion getVersion() {
		return representative().getVersion();
	}

	boolean hasUnmetAssumptions() {
		return this.active == null;
	}

	Stream<Migration> variants() {
		return Stream.concat(Stream.ofNullable(this.active), this.unmet.stream());
	}

	/**
	 * Checks if any variant matches the recorded checksum, including the alternative
	 * checksums of each variant.
	 * @param recordedChecksum the checksum stored in the database
	 * @return {@literal true} if there is a matching variant
	 */
	boolean matches(Optional<String> recordedChecksum) {
		return variants().anyMatch(m -> ChainBuilder.matches(recordedChecksum, m));
	}

	/**
	 * Finds the variant that has exactly the given checksum, not taking any alternative
	 * checksums into account.
	 * @param recordedChecksum the checksum stored in the database
	 * @return the variant that has been recorded
	 */
	Optional<Migration> findVariant(Optional<String> recordedChecksum) {
		return variants().filter(m -> recordedChecksum.isPresent() && recordedChecksum.equals(m.getChecksum()))
			.findFirst();
	}

}
