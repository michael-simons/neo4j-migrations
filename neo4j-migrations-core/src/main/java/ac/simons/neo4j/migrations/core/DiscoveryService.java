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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;

/**
 * Orchestrates {@link Discoverer discoverers}.
 *
 * @author Michael J. Simons
 * @since 0.0.3
 */
final class DiscoveryService {

	private final List<Discoverer<? extends Migration>> migrationDiscoverers;

	private final List<Discoverer<Callback>> callbackDiscoverers;

	DiscoveryService() {
		this(new JavaBasedMigrationDiscoverer(), new DefaultClasspathResourceScanner());
	}

	DiscoveryService(Discoverer<? extends Migration> migrationClassesDiscoverer,
			ClasspathResourceScanner resourceScanner) {

		this.migrationDiscoverers = List.of(migrationClassesDiscoverer,
				ResourceDiscoverer.forMigrations(resourceScanner));
		this.callbackDiscoverers = List.of(ResourceDiscoverer.forCallbacks(resourceScanner));
	}

	/**
	 * Finds all migrations in this context, including those with unmet assumptions.
	 * @param context the context in which the migrations run
	 * @return an unmodifiable list of migrations sorted by version, containing each
	 * version exactly once
	 */
	List<ResolvedMigration> findMigrations(MigrationContext context) {

		List<Migration> migrations = new ArrayList<>();
		try {
			for (Discoverer<? extends Migration> discoverer : this.migrationDiscoverers) {
				migrations.addAll(discoverer.discover(context));
			}
		}
		catch (Exception ex) {
			throw new MigrationsException("Unexpected error while scanning for migrations", ex);
		}

		List<MigrationWithPreconditions> cypherBasedMigrations = migrations.stream()
			.filter(MigrationWithPreconditions.class::isInstance)
			.map(MigrationWithPreconditions.class::cast)
			.toList();
		Map<Migration, List<Precondition>> migrationsAndPreconditions = new HashMap<>();
		computeAlternativeChecksums(cypherBasedMigrations, migrationsAndPreconditions);

		// Sorting by source, too, so that the variant representing a skipped version is
		// stable
		migrations.sort(Comparator.comparing(Migration::getVersion, context.getConfig().getVersionComparator())
			.thenComparing(Migration::getSource));
		Map<Boolean, List<Migration>> partitions = migrations.stream()
			.collect(Collectors
				.partitioningBy(migration -> hasUnmetPreconditions(migrationsAndPreconditions, migration, context)));
		Map<MigrationVersion, List<Migration>> active = groupByVersion(partitions.getOrDefault(false, List.of()));
		Map<MigrationVersion, List<Migration>> unmet = groupByVersion(partitions.getOrDefault(true, List.of()));

		active.forEach((version, variants) -> {
			if (variants.size() > 1) {
				throw new DuplicateMigrationsException(version,
						variants.stream().map(Migration::getSource).sorted().toList());
			}
		});

		return migrations.stream()
			.map(Migration::getVersion)
			.distinct()
			.map(version -> new ResolvedMigration(
					active.getOrDefault(version, List.of()).stream().findFirst().orElse(null),
					unmet.getOrDefault(version, List.of())))
			.toList();
	}

	private static Map<MigrationVersion, List<Migration>> groupByVersion(List<Migration> migrations) {
		return migrations.stream()
			.collect(Collectors.groupingBy(Migration::getVersion, LinkedHashMap::new, Collectors.toList()));
	}

	/**
	 * Adds the content of all catalog-based migrations that have been or will be applied
	 * to the catalog of the given context. Migrations that have been recorded as skipped
	 * never contributed to the database and must not be added.
	 * @param context the context holding the catalog
	 * @param migrations the resolved migrations
	 * @param recordedChain supplier for the chain stored in the database, only used if
	 * there are catalog-based migrations with preconditions
	 */
	void populateCatalog(MigrationContext context, List<ResolvedMigration> migrations,
			Supplier<MigrationChain> recordedChain) {

		if (!(context.getCatalog() instanceof WriteableCatalog writeableCatalog)) {
			return;
		}

		boolean dependsOnRecordedState = migrations.stream()
			.flatMap(ResolvedMigration::variants)
			.anyMatch(m -> m instanceof CatalogBasedMigration c && !c.getPreconditions().isEmpty());
		Map<String, MigrationChain.Element> recordedElements = dependsOnRecordedState ? recordedChain.get()
			.getElements()
			.stream()
			.collect(Collectors.toMap(MigrationChain.Element::getVersion, Function.identity())) : Map.of();

		for (ResolvedMigration migration : migrations) {
			if (selectForCatalog(migration,
					recordedElements.get(migration.getVersion().getValue())) instanceof CatalogBasedMigration m) {
				writeableCatalog.addAll(m.getVersion(), m.getCatalog(), m.isResetCatalog());
			}
		}
	}

	private static @Nullable Migration selectForCatalog(ResolvedMigration migration,
			MigrationChain.@Nullable Element recordedElement) {

		Migration active = migration.active();
		if (recordedElement == null || (active != null && active.isRepeatable())) {
			return active;
		}
		if (recordedElement.getState() == MigrationState.SKIPPED) {
			return null;
		}
		return migration.findVariant(recordedElement.getChecksum()).orElseGet(migration::representative);
	}

	private void computeAlternativeChecksums(List<MigrationWithPreconditions> migrations,
			Map<Migration, List<Precondition>> migrationsAndPreconditions) {
		migrations.forEach(m -> {
			List<Precondition> preconditions = m.getPreconditions();
			migrationsAndPreconditions.put(m, preconditions);
		});

		migrations.forEach(m -> {
			if (!migrationsAndPreconditions.containsKey(m) || migrationsAndPreconditions.get(m).isEmpty()) {
				return;
			}
			List<String> alternativeChecksums = migrations.stream()
				.filter(o -> o != m && o.getSource().equals(m.getSource()) && migrationsAndPreconditions.containsKey(o)
						&& !migrationsAndPreconditions.get(o).isEmpty())
				.flatMap(o -> {
					Stream<String> checksum = o.getChecksum().stream();
					return Stream.concat(checksum, o.getAlternativeChecksums().stream()).distinct();
				})
				.toList();
			m.setAlternativeChecksums(alternativeChecksums);
		});
	}

	boolean hasUnmetPreconditions(Map<Migration, List<Precondition>> migrationsAndPreconditions, Migration migration,
			MigrationContext context) {

		if (!(migration instanceof MigrationWithPreconditions && migrationsAndPreconditions.containsKey(migration))) {
			return false;
		}

		Map<Precondition.Type, List<Precondition>> preconditions = migrationsAndPreconditions.get(migration)
			.stream()
			.collect(Collectors.groupingBy(Precondition::getType));

		if (preconditions.isEmpty()) {
			return false;
		}

		for (Precondition assertion : preconditions.getOrDefault(Precondition.Type.ASSERTION, List.of())) {
			if (!assertion.isMet(context)) {
				throw new MigrationsException("Could not satisfy `" + assertion + "`.");
			}
		}

		List<Precondition> unmet = preconditions.getOrDefault(Precondition.Type.ASSUMPTION, List.of())
			.stream()
			.filter(precondition -> !precondition.isMet(context))
			.toList();

		if (unmet.isEmpty()) {
			return false;
		}

		Migrations.LOGGER.log(Level.INFO, () -> String.format("Skipping %s due to unmet preconditions:%n%s",
				Migrations.toString(migration),
				unmet.stream().map(Precondition::toString).collect(Collectors.joining(System.lineSeparator()))));

		return true;
	}

	Map<LifecyclePhase, List<Callback>> findCallbacks(MigrationContext context) {

		return this.callbackDiscoverers.stream()
			.flatMap(d -> d.discover(context).stream())
			.collect(Collectors.collectingAndThen(
					Collectors.groupingBy(Callback::getPhase, Collectors.collectingAndThen(Collectors.toList(), l -> {
						l.sort(Comparator.comparing(c -> c.getOptionalDescription().orElse("")));
						return List.copyOf(l);
					})), Map::copyOf));
	}

}
