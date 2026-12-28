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

/**
 * State of a migration.
 *
 * @author Michael J. Simons
 * @since 0.0.4
 */
public enum MigrationState {

	/**
	 * A pending migration (available as Java or Cypher-based migration).
	 */
	PENDING,
	/**
	 * A migration already applied.
	 */
	APPLIED,
	/**
	 * A migration that has not been applied due to unmet assumptions. If the element has
	 * an installation date, the migration has been recorded as skipped and won't be
	 * applied anymore, even if the assumptions are met later on, unless it is a
	 * repeatable migration.
	 * @since 4.5.0
	 */
	SKIPPED

}
