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
package ac.simons.neo4j.migrations.quarkus.deployment;

import java.util.Set;
import java.util.stream.Collectors;

import ac.simons.neo4j.migrations.core.Migrations;
import ac.simons.neo4j.migrations.core.MigrationsConfig;
import ac.simons.neo4j.migrations.quarkus.runtime.MigrationsBuildTimeProperties;
import ac.simons.neo4j.migrations.quarkus.runtime.MigrationsProperties;
import ac.simons.neo4j.migrations.quarkus.runtime.MigrationsSupport;
import ac.simons.neo4j.migrations.quarkus.runtime.ResourceWrapper;
import io.quarkus.arc.deployment.SyntheticBeanBuildItem;
import io.quarkus.core.Phase;
import io.quarkus.core.deployment.service.ServiceRegistrar;
import io.quarkus.deployment.annotations.BuildProducer;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.builditem.ServiceStartBuildItem;
import jakarta.inject.Singleton;
import org.neo4j.driver.Driver;

/**
 * This processor registers the services creating the {@link MigrationsConfig} and the
 * {@link Migrations} plus the synthetic beans for both of them. It also registers a
 * service applying all migrations (in case they are actually enabled) and produces a
 * {@link ServiceStartBuildItem}.
 * <p>
 * The bodies of the service lambdas in this class are copied into generated code by
 * Quarkus, therefore this class must not be instrumented by JaCoCo (the probes would end
 * up as calls to a private method of this class in the generated code).
 *
 * @author Michael J. Simons
 * @since 4.4.0
 */
public class MigrationsServicesProcessor {

	@BuildStep
	@SuppressWarnings("unused")
	ServiceStartBuildItem createAndApplyMigrations(ServiceRegistrar reg,
			MigrationsBuildTimeProperties buildTimeProperties, DiscovererBuildItem discovererBuildItem,
			ClasspathResourceScannerBuildItem classpathResourceScannerBuildItem,
			BuildProducer<SyntheticBeanBuildItem> syntheticBeans) {

		// Only immutable values can be captured by the service lambdas
		var migrationClasses = Set.copyOf(discovererBuildItem.getDiscoverer().getMigrationClasses());
		var resources = classpathResourceScannerBuildItem.getScanner()
			.getResources()
			.stream()
			.collect(Collectors.toUnmodifiableMap(ResourceWrapper::getUrl, ResourceWrapper::getPath));

		// Don't use method references in the service lambdas: their bodies are copied
		// into generated code.
		reg.forService(MigrationsConfig.class)
			.atPhase(Phase.DATA)
			.require(MigrationsProperties.class)
			.onStart((ctx, runtimeProperties) -> MigrationsSupport.buildConfig(buildTimeProperties, runtimeProperties,
					migrationClasses, resources));

		// The migrations are a client to the database, so they belong to the same phase
		// as the driver
		reg.forService(Migrations.class)
			.atPhase(Phase.DATA)
			.require(MigrationsConfig.class)
			.require(Driver.class)
			.onStart((ctx, config, driver) -> new Migrations(config, driver));

		// Service values are handed out exactly once, so the beans must not be
		// dependent-scoped
		syntheticBeans.produce(SyntheticBeanBuildItem.configure(MigrationsConfig.class)
			.scope(Singleton.class)
			.serviceValue(MigrationsConfig.class)
			.setRuntimeInit()
			.done());
		syntheticBeans.produce(SyntheticBeanBuildItem.configure(Migrations.class)
			.scope(Singleton.class)
			.serviceValue(Migrations.class)
			.setRuntimeInit()
			.done());

		// Applying migrations is a one-time initialization task
		reg.forService("ac.simons.neo4j.migrations.apply")
			.atPhase(Phase.DATA)
			.require(MigrationsProperties.class)
			.require(Migrations.class)
			.onStart((ctx, runtimeProperties, migrations) -> MigrationsSupport.applyMigrations(runtimeProperties,
					migrations));

		return new ServiceStartBuildItem(MigrationsProcessor.FEATURE_NAME);
	}

}
