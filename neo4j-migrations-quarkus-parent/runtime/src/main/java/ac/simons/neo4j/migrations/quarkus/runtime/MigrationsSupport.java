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
package ac.simons.neo4j.migrations.quarkus.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ac.simons.neo4j.migrations.core.ClasspathResourceScanner;
import ac.simons.neo4j.migrations.core.Discoverer;
import ac.simons.neo4j.migrations.core.JavaBasedMigration;
import ac.simons.neo4j.migrations.core.Location;
import ac.simons.neo4j.migrations.core.Migrations;
import ac.simons.neo4j.migrations.core.MigrationsConfig;
import org.jboss.logging.Logger;
import org.neo4j.driver.exceptions.ServiceUnavailableException;

/**
 * Runtime support for creating the {@link MigrationsConfig migration config} and applying
 * the {@link Migrations migrations}. The static methods in here are invoked from the
 * services registered by the deployment processor.
 *
 * @author Michael J. Simons
 * @since 1.2.2
 */
public final class MigrationsSupport {

	private static final Logger LOG = Logger.getLogger("ac.simons.neo4j.migrations.quarkus.runtime");

	private MigrationsSupport() {
	}

	/**
	 * Creates the configuration from the build-time and runtime properties and the
	 * migrations discovered during build time.
	 * @param buildTimeProperties build-time properties
	 * @param runtimeProperties runtime properties
	 * @param migrationClasses the Java based migrations discovered during build time
	 * @param resources the resource based migrations discovered during build time, a map
	 * of their urls to their paths
	 * @return the configuration
	 */
	public static MigrationsConfig buildConfig(MigrationsBuildTimeProperties buildTimeProperties,
			MigrationsProperties runtimeProperties, Set<Class<? extends JavaBasedMigration>> migrationClasses,
			Map<String, String> resources) {

		var discoverer = StaticJavaBasedMigrationDiscoverer.of(migrationClasses);
		var resourceScanner = StaticClasspathResourceScanner.of(resources.entrySet().stream().map(entry -> {
			var resource = new ResourceWrapper();
			resource.setUrl(entry.getKey());
			resource.setPath(entry.getValue());
			return resource;
		}).toList());
		return buildConfig(buildTimeProperties, runtimeProperties, discoverer, resourceScanner);
	}

	/**
	 * Creates the configuration.
	 * @param buildTimeProperties build-time properties
	 * @param runtimeProperties runtime properties
	 * @param discoverer the (static) discoverer configured during build time
	 * @param resourceScanner the (static) scanner configured during build time
	 * @return the configuration
	 */
	static MigrationsConfig buildConfig(MigrationsBuildTimeProperties buildTimeProperties,
			MigrationsProperties runtimeProperties, Discoverer<JavaBasedMigration> discoverer,
			ClasspathResourceScanner resourceScanner) {

		var allLocationsToScan = new ArrayList<String>(buildTimeProperties.locationsToScan().size()
				+ runtimeProperties.externalLocations().map(List::size).orElse(0));
		allLocationsToScan.addAll(buildTimeProperties.locationsToScan());
		runtimeProperties.externalLocations().ifPresent(locations -> locations.stream().filter(l -> {
			var isFileSystem = Location.of(l).getType() == Location.LocationType.FILESYSTEM;
			if (!isFileSystem) {
				LOG.warnv("External locations only support filesystem locations, ignoring `{0}`", l);
			}
			return isFileSystem;
		}).forEach(allLocationsToScan::add));

		return MigrationsConfig.builder()
			.withLocationsToScan(allLocationsToScan.toArray(new String[0]))
			.withPackagesToScan(buildTimeProperties.packagesToScan().map(v -> v.toArray(String[]::new)).orElse(null))
			.withTransactionMode(runtimeProperties.transactionMode())
			.withTransactionTimeout(runtimeProperties.transactionTimeout().orElse(null))
			.withDatabase(runtimeProperties.database().orElse(null))
			.withSchemaDatabase(runtimeProperties.schemaDatabase().orElse(null))
			.withImpersonatedUser(runtimeProperties.impersonatedUser().orElse(null))
			.withInstalledBy(runtimeProperties.installedBy().orElse(null))
			.withValidateOnMigrate(runtimeProperties.validateOnMigrate())
			.withAutocrlf(runtimeProperties.autocrlf())
			.withMigrationClassesDiscoverer(discoverer)
			.withResourceScanner(resourceScanner)
			.withDelayBetweenMigrations(runtimeProperties.delayBetweenMigrations().orElse(null))
			.withVersionSortOrder(runtimeProperties.versionSortOrder())
			.withOutOfOrderAllowed(runtimeProperties.outOfOrder())
			.withFlywayCompatibleChecksums(runtimeProperties.useFlywayCompatibleChecksums())
			.withTarget(runtimeProperties.target().orElse(null))
			.withCypherVersion(runtimeProperties.cypherVersion())
			.withPlaceholders(runtimeProperties.placeholders())
			.build();
	}

	/**
	 * Applies the migrations if {@link MigrationsProperties#enabled} is {@literal true}.
	 * @param runtimeProperties the runtime properties
	 * @param migrations the migrations instance
	 */
	public static void applyMigrations(MigrationsProperties runtimeProperties, Migrations migrations) {
		if (!runtimeProperties.enabled()) {
			return;
		}
		try {
			migrations.apply(true);
		}
		catch (ServiceUnavailableException ex) {
			LOG.error("Cannot apply Neo4j migrations, driver instance cannot reach any database.");
			throw ex;
		}
	}

}
