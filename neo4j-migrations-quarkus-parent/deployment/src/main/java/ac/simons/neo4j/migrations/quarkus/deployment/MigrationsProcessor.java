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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import ac.simons.neo4j.migrations.core.JavaBasedMigration;
import ac.simons.neo4j.migrations.core.Location;
import ac.simons.neo4j.migrations.core.ResourceBasedMigrationProvider;
import ac.simons.neo4j.migrations.quarkus.runtime.MigrationsBuildTimeProperties;
import ac.simons.neo4j.migrations.quarkus.runtime.ResourceWrapper;
import ac.simons.neo4j.migrations.quarkus.runtime.StaticClasspathResourceScanner;
import ac.simons.neo4j.migrations.quarkus.runtime.StaticJavaBasedMigrationDiscoverer;
import io.quarkus.deployment.annotations.BuildStep;
import io.quarkus.deployment.builditem.CombinedIndexBuildItem;
import io.quarkus.deployment.builditem.FeatureBuildItem;
import io.quarkus.deployment.builditem.HotDeploymentWatchedFileBuildItem;
import io.quarkus.deployment.builditem.nativeimage.NativeImageResourceBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ReflectiveClassBuildItem;
import io.quarkus.deployment.builditem.nativeimage.ServiceProviderBuildItem;
import io.quarkus.runtime.util.ClassPathUtils;
import org.jboss.jandex.DotName;
import org.jboss.jandex.IndexView;

/**
 * This processor discovers all migrations during build time and prepares them for native
 * image. The services and beans for the migrations themselves are registered by the
 * {@link MigrationsServicesProcessor}.
 *
 * @author Michael J. Simons
 * @since 1.2.2
 */
public class MigrationsProcessor {

	static final String FEATURE_NAME = "neo4j-migrations";

	static Set<Class<? extends JavaBasedMigration>> findClassBasedMigrations(Collection<String> packagesToScan,
			IndexView indexView) {

		if (packagesToScan.isEmpty()) {
			return Set.of();
		}

		var classesFoundAndLoaded = new HashSet<Class<? extends JavaBasedMigration>>();
		indexView.getAllKnownImplementations(DotName.createSimple(JavaBasedMigration.class.getName())).forEach(cf -> {
			if (!packagesToScan.contains(cf.name().packagePrefix())) {
				return;
			}
			try {
				classesFoundAndLoaded.add(Thread.currentThread()
					.getContextClassLoader()
					.loadClass(cf.name().toString())
					.asSubclass(JavaBasedMigration.class));
			}
			catch (ClassNotFoundException ex) {
				// We silently ignore this (same behaviour as the Core-API does)
			}
		});
		return classesFoundAndLoaded;
	}

	static Set<ResourceWrapper> findResourceBasedMigrations(Collection<ResourceBasedMigrationProvider> providers,
			Collection<String> locationsToScan) throws IOException {

		if (locationsToScan.isEmpty()) {
			return Set.of();
		}

		var resourcesFound = new HashSet<ResourceWrapper>();
		var hasSupportedExtension = hasSupportedExtension(providers);
		Predicate<Path> isSupportedFile = path -> Files.isRegularFile(path)
				&& hasSupportedExtension.test(path.getFileName().toString());

		// This piece is deliberately not using the streams due to the heckmeck with
		// catching IOExceptions
		// and to avoid allocations of several sets.
		for (var name : getClasspathLocations(locationsToScan)) {
			var rootPath = Path.of(name);
			ClassPathUtils.consumeAsPaths(name, rootResource -> {
				try (var paths = Files.walk(rootResource)) {
					paths.filter(isSupportedFile)
						// Resolving the string and not the path object is done on
						// purpose, as otherwise
						// a provider mismatch can occur.
						.map(it -> rootPath.resolve(rootResource.relativize(it).normalize().toString()))
						.map(r -> {
							var resource = new ResourceWrapper();
							resource.setUrl(r.toUri().toString());
							resource.setPath(r.toString().replace('\\', '/'));
							return resource;
						})
						.forEach(resourcesFound::add);
				}
				catch (IOException ex) {
					throw new UncheckedIOException(ex);
				}
			});
		}

		return resourcesFound;
	}

	/**
	 * Creates a predicate matching all resources that would be found by
	 * {@link #findResourceBasedMigrations(Collection, Collection)}, but based only on
	 * their path, so that it matches resources that don't exist yet, too.
	 * @param providers the providers defining the supported extensions
	 * @param locationsToScan the configured locations, only classpath locations are
	 * considered
	 * @return a predicate for paths relative to a resource root, separated by {@code /}
	 */
	static Predicate<String> isResourceBasedMigration(Collection<ResourceBasedMigrationProvider> providers,
			Collection<String> locationsToScan) {

		var hasSupportedExtension = hasSupportedExtension(providers);
		var prefixes = getClasspathLocations(locationsToScan).stream()
			.map(name -> (name.isEmpty() || name.endsWith("/")) ? name : name + "/")
			.toList();
		return path -> hasSupportedExtension.test(path) && prefixes.stream().anyMatch(path::startsWith);
	}

	private static Predicate<String> hasSupportedExtension(Collection<ResourceBasedMigrationProvider> providers) {

		var allSupportedExtensions = providers.stream()
			.map(ResourceBasedMigrationProvider::getExtension)
			.map(ext -> "." + ext)
			.collect(Collectors.toSet());
		return name -> {
			var lowerCaseName = name.toLowerCase(Locale.ROOT);
			return allSupportedExtensions.stream().anyMatch(lowerCaseName::endsWith);
		};
	}

	/**
	 * Selects and normalizes the classpath locations.
	 * @param locationsToScan the configured locations
	 * @return the names of all classpath locations, without a leading slash
	 */
	private static List<String> getClasspathLocations(Collection<String> locationsToScan) {

		return locationsToScan.stream()
			.map(Location::of)
			.filter(location -> location.getType() == Location.LocationType.CLASSPATH)
			.map(Location::getName)
			.map(name -> name.startsWith("/") ? name.substring(1) : name)
			.toList();
	}

	@BuildStep
	@SuppressWarnings("unused")
	FeatureBuildItem createFeature() {

		return new FeatureBuildItem(FEATURE_NAME);
	}

	@BuildStep
	@SuppressWarnings("unused")
	DiscovererBuildItem createDiscoverer(CombinedIndexBuildItem combinedIndexBuildItem,
			MigrationsBuildTimeProperties buildTimeProperties) {

		var packagesToScan = buildTimeProperties.packagesToScan().orElseGet(List::of);
		var classesFoundDuringBuild = findClassBasedMigrations(packagesToScan, combinedIndexBuildItem.getIndex());
		return new DiscovererBuildItem(StaticJavaBasedMigrationDiscoverer.of(classesFoundDuringBuild));
	}

	@BuildStep
	@SuppressWarnings("unused")
	ReflectiveClassBuildItem registerMigrationsForReflections(DiscovererBuildItem discovererBuildItem) {

		return ReflectiveClassBuildItem
			.builder(discovererBuildItem.getDiscoverer().getMigrationClasses().toArray(new Class<?>[0]))
			.constructors()
			.methods()
			.fields()
			.build();
	}

	@BuildStep
	@SuppressWarnings("unused")
	ServiceProviderBuildItem resourceBasedMigrationProviderServices() {
		return ServiceProviderBuildItem.allProvidersFromClassPath(ResourceBasedMigrationProvider.class.getName());
	}

	@BuildStep
	@SuppressWarnings("unused")
	ClasspathResourceScannerBuildItem createScanner(MigrationsBuildTimeProperties buildTimeProperties)
			throws IOException {

		var providers = ResourceBasedMigrationProvider.unique();
		var resourcesFoundDuringBuild = findResourceBasedMigrations(providers, buildTimeProperties.locationsToScan());
		return new ClasspathResourceScannerBuildItem(StaticClasspathResourceScanner.of(resourcesFoundDuringBuild));
	}

	/**
	 * Restarts the application in dev mode when a migration or callback inside the
	 * classpath locations is added, changed or deleted. A restart is required, as the
	 * resources are discovered during build time.
	 * @param buildTimeProperties needed for the locations to watch
	 * @return the files to watch
	 */
	@BuildStep
	@SuppressWarnings("unused")
	HotDeploymentWatchedFileBuildItem watchMigrations(MigrationsBuildTimeProperties buildTimeProperties) {

		return HotDeploymentWatchedFileBuildItem.builder()
			.setLocationPredicate(isResourceBasedMigration(ResourceBasedMigrationProvider.unique(),
					buildTimeProperties.locationsToScan()))
			.build();
	}

	@BuildStep
	@SuppressWarnings("unused")
	NativeImageResourceBuildItem addCypherResources(

			ClasspathResourceScannerBuildItem classpathResourceScannerBuildItem) {
		return new NativeImageResourceBuildItem(classpathResourceScannerBuildItem.getScanner()
			.getResources()
			.stream()
			.map(ResourceWrapper::getPath)
			.toList());
	}

}
