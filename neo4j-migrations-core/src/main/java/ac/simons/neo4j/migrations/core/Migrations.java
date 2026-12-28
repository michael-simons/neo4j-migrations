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

import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.stream.Collectors;

import ac.simons.neo4j.migrations.core.MigrationChain.ChainBuilderMode;
import ac.simons.neo4j.migrations.core.MigrationVersion.StopVersion;
import ac.simons.neo4j.migrations.core.ValidationResult.Outcome;
import ac.simons.neo4j.migrations.core.catalog.Catalog;
import ac.simons.neo4j.migrations.core.catalog.Constraint;
import ac.simons.neo4j.migrations.core.catalog.Index;
import ac.simons.neo4j.migrations.core.catalog.RenderConfig;
import ac.simons.neo4j.migrations.core.catalog.Renderer;
import ac.simons.neo4j.migrations.core.refactorings.Counters;
import ac.simons.neo4j.migrations.core.refactorings.Refactoring;
import org.jspecify.annotations.Nullable;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Query;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.TransactionCallback;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.Values;
import org.neo4j.driver.exceptions.NoSuchRecordException;
import org.neo4j.driver.exceptions.ServiceUnavailableException;
import org.neo4j.driver.summary.SummaryCounters;
import org.neo4j.driver.types.Node;

/**
 * Main entry to Neo4j Migrations.
 *
 * @author Michael J. Simons
 * @since 0.0.1
 */
public final class Migrations {

	static final Logger LOGGER = Logger.getLogger(Migrations.class.getName());

	// Separate logger, so that it can be configured on its own
	@SuppressWarnings("squid:S9436")
	static final Logger STARTUP_LOGGER = Logger.getLogger(Migrations.class.getName() + ".Startup");

	static final String PROPERTY_MIGRATION_VERSION = "version";
	static final String PROPERTY_MIGRATION_TARGET = "migrationTarget";
	static final String PROPERTY_MIGRATION_DESCRIPTION = "description";
	static final String PROPERTY_MIGRATION_SKIPPED = "skipped";

	static final Constraint UNIQUE_VERSION = Constraint.forNode("__Neo4jMigration")
		.named("unique_version___Neo4jMigration")
		.unique(PROPERTY_MIGRATION_VERSION, PROPERTY_MIGRATION_TARGET);

	static final Index REPEATED_AT = Index.forRelationship("REPEATED")
		.named("repeated_at__Neo4jMigration")
		.onProperties("at");

	// Used when rewiring relationships during out-of-order migrations
	private static final String OLD_REL_ID = "oldRelId";

	private static final String INSERTED_ID = "insertedId";

	private final MigrationsConfig config;

	private final Driver driver;

	private final MigrationContext context;

	private final DiscoveryService discoveryService;

	private final ChainBuilder chainBuilder;

	private final AtomicBoolean beforeFirstUseHasBeenCalled = new AtomicBoolean(false);

	@SuppressWarnings("squid:S3077")
	private volatile @Nullable List<ResolvedMigration> resolvedMigrations;

	@SuppressWarnings("squid:S3077")
	private volatile @Nullable Map<LifecyclePhase, List<Callback>> resolvedCallbacks;

	/**
	 * Creates a {@link Migrations migrations instance} ready to used with the given
	 * configuration over the connection defined by the {@link Driver driver}.
	 * @param config the configuration to use
	 * @param driver the connection
	 */
	public Migrations(MigrationsConfig config, Driver driver) {

		this.config = config;
		this.driver = driver;

		this.discoveryService = new DiscoveryService(this.config.getMigrationClassesDiscoverer(),
				this.config.getResourceScanner());
		this.chainBuilder = new ChainBuilder();

		this.context = MigrationContext.of(this.config, this.driver);
	}

	/**
	 * Returns the user agent for Neo4j-Migrations (given in the form
	 * {@literal name/version}).
	 * @return the user agent for Neo4j-Migrations (given in the form
	 * {@literal name/version})
	 * @since 1.2.1
	 */
	public static String getUserAgent() {
		return "neo4j-migrations/" + ProductVersion.getValue();
	}

	static Supplier<String> logMessageSupplier(Callback callback, LifecyclePhase phase) {

		return () -> String.format("Invoked %s.", toString(callback, phase));
	}

	static String toString(Callback callback, LifecyclePhase phase) {
		Optional<String> optionalDescription = callback.getOptionalDescription();
		return optionalDescription.map(d -> String.format("\"%s\" %s", d, phase.readable()))
			.orElseGet(() -> String.format("%s callback", phase.toCamelCase()));
	}

	static void ensureConstraints(MigrationContext context) {

		// Composite unique constraints are not supported here
		if (!HBD.is44OrHigher(context.getConnectionDetails())) {
			return;
		}

		ConnectionDetails cd = context.getConnectionDetails();
		try (Session session = context.getSchemaSession()) {
			RenderConfig createConfig = RenderConfig.create()
				.ifNotExists()
				.forVersionAndEdition(cd.getServerVersion(), cd.getServerEdition());

			var stmt = Renderer.get(Renderer.Format.CYPHER, Constraint.class).render(UNIQUE_VERSION, createConfig);
			HBD.silentCreateConstraintOrIndex(context.getConnectionDetails(), session, stmt, null,
					() -> "Could not create unique constraint for targeted migrations.");

			stmt = Renderer.get(Renderer.Format.CYPHER, Index.class).render(REPEATED_AT, createConfig);
			HBD.silentCreateConstraintOrIndex(context.getConnectionDetails(), session, stmt, null,
					() -> "Could not create index constraint for repeated migrations.");
		}
	}

	private static Map<String, Object> toProperties(Migration migration, boolean skipped) {

		Map<String, Object> properties = new HashMap<>();

		properties.put(PROPERTY_MIGRATION_VERSION, migration.getVersion().getValue());
		migration.getOptionalDescription().ifPresent(v -> properties.put(PROPERTY_MIGRATION_DESCRIPTION, v));
		properties.put("type", getMigrationType(migration).name());
		properties.put("repeatable", migration.isRepeatable());
		properties.put("source", migration.getSource());
		migration.getChecksum().ifPresent(v -> properties.put("checksum", v));
		if (skipped) {
			properties.put(PROPERTY_MIGRATION_SKIPPED, true);
		}

		return Collections.unmodifiableMap(properties);
	}

	/**
	 * Returns the type of the migration in question. It's not part of the API so that it
	 * is not possible to be overwritten by classes implementing
	 * {@link JavaBasedMigration}.
	 * @param migration the migration whose type should be computed
	 * @return the type of the migration.
	 */
	static MigrationType getMigrationType(Migration migration) {

		MigrationType type;
		if (migration instanceof JavaBasedMigration) {
			type = MigrationType.JAVA;
		}
		else if (migration instanceof AbstractCypherBasedMigration) {
			type = MigrationType.CYPHER;
		}
		else if (migration instanceof CatalogBasedMigration) {
			type = MigrationType.CATALOG;
		}
		else {
			throw new MigrationsException("Unknown migration type: " + migration.getClass());
		}
		return type;
	}

	static String toString(Migration migration) {

		return migration.getVersion().getValue()
				+ migration.getOptionalDescription().map(d -> String.format(" (\"%s\")", d)).orElse("");
	}

	private List<ResolvedMigration> getMigrations() {

		List<ResolvedMigration> availableMigrations = this.resolvedMigrations;
		if (availableMigrations == null) {
			synchronized (this) {
				availableMigrations = this.resolvedMigrations;
				if (availableMigrations == null) {
					availableMigrations = this.discoveryService.findMigrations(this.context);
					this.discoveryService.populateCatalog(this.context, availableMigrations, () -> this.chainBuilder
						.buildChain(this.context, List.of(), false, ChainBuilderMode.REMOTE));
					this.resolvedMigrations = availableMigrations;
				}
			}
		}
		return availableMigrations;
	}

	private Map<LifecyclePhase, List<Callback>> getCallbacks() {

		Map<LifecyclePhase, List<Callback>> availableCallbacks = this.resolvedCallbacks;
		if (availableCallbacks == null) {
			synchronized (this) {
				availableCallbacks = this.resolvedCallbacks;
				if (availableCallbacks == null) {
					this.resolvedCallbacks = this.discoveryService.findCallbacks(this.context);
					availableCallbacks = this.resolvedCallbacks;
				}
			}
		}
		return availableCallbacks;
	}

	/**
	 * Clears the internal cache (discovered migrations and callbacks) which can be useful
	 * in certain testing scenarios.
	 * @since 2.2.0
	 */
	public void clearCache() {

		if (this.resolvedMigrations != null || this.resolvedCallbacks != null) {
			synchronized (this) {
				this.resolvedMigrations = null;
				this.resolvedCallbacks = null;
			}
		}
	}

	/**
	 * Returns information about the connection when migrations are applied, validated and
	 * so on.
	 * @return information about the connection when migrations are applied, validated and
	 * so on
	 * @since 1.4.0
	 * @see MigrationContext#getConnectionDetails()
	 */
	public ConnectionDetails getConnectionDetails() {
		return this.context.getConnectionDetails();
	}

	/**
	 * Returns information about the context, the database, all applied and all pending
	 * applications.
	 * @return the chain of migrations.
	 * @throws ServiceUnavailableException in case the driver is not connected
	 * @throws MigrationsException for everything caused by failing migrations
	 * @since 0.0.4
	 * @see #info(ChainBuilderMode)
	 */
	public MigrationChain info() {

		return info(true);
	}

	/**
	 * This is an overload for {@link #info()} that allows skipping the locking mechanism.
	 * Use with care.
	 * @param doLock use {@literal false} to skip the locking mechanism
	 * @return the chain of migrations.
	 * @since 2.16.0
	 * @see #info()
	 */
	public MigrationChain info(boolean doLock) {

		return executeWithinLock(() -> this.chainBuilder.buildChain(this.context, this.getMigrations()),
				LifecyclePhase.BEFORE_INFO, LifecyclePhase.AFTER_INFO, doLock);
	}

	/**
	 * Returns information about the context, the database, all applied and all pending
	 * applications.
	 * @param mode specify how the chain should be computed
	 * @return the chain of migrations.
	 * @throws ServiceUnavailableException in case the driver is not connected
	 * @throws MigrationsException for everything caused by failing migrations
	 * @since 1.4.0
	 */
	public MigrationChain info(ChainBuilderMode mode) {

		return executeWithinLock(() -> this.chainBuilder.buildChain(this.context, this.getMigrations(), false, mode),
				LifecyclePhase.BEFORE_INFO, LifecyclePhase.AFTER_INFO, true);
	}

	/**
	 * Applies all discovered Neo4j migrations. Migrations can either be classes
	 * implementing {@link JavaBasedMigration} or Cypher script migrations that are on the
	 * classpath or filesystem.
	 * <p>
	 * Migrations with unmet assumptions are not applied but recorded as skipped. They
	 * won't be applied later on, unless they are repeatable.
	 * @return the last applied migration (if any), not including skipped ones
	 * @throws ServiceUnavailableException in case the driver is not connected
	 * @throws MigrationsException for everything caused by failing migrations
	 * @see #apply(boolean)
	 */
	public Optional<MigrationVersion> apply() {

		return apply(false);
	}

	/**
	 * Applies all discovered Neo4j migrations. Migrations can either be classes
	 * implementing {@link JavaBasedMigration} or Cypher script migrations that are on the
	 * classpath or filesystem.
	 * <p>
	 * The startup will be logged to
	 * {@code ac.simons.neo4j.migrations.core.Migrations.Startup} and can be individually
	 * disabled through that logger.
	 * @param log set to {@literal true} to log connection details prior to applying the
	 * migrations
	 * @return the last applied migration (if any)
	 * @throws ServiceUnavailableException in case the driver is not connected
	 * @throws MigrationsException for everything caused by failing migrations
	 * @since 1.12.0
	 */
	public Optional<MigrationVersion> apply(boolean log) {

		if (this.config.getCypherVersion() != MigrationsConfig.CypherVersion.DATABASE_DEFAULT) {
			LOGGER.log(Level.INFO, "All statements in all Cypher based migrations will be prefixed with {0}",
					this.config.getCypherVersion().getPrefix());
		}

		return executeWithinLock(() -> {
			if (log && STARTUP_LOGGER.isLoggable(Level.INFO)) {
				STARTUP_LOGGER.info(() -> Messages.INSTANCE.format("startup_log", getUserAgent(),
						ConnectionDetailsFormatter.INSTANCE.format(this.getConnectionDetails())));
			}
			applyAll(this.getMigrations());
			return getLastAppliedVersion();
		}, LifecyclePhase.BEFORE_MIGRATE, LifecyclePhase.AFTER_MIGRATE, true);
	}

	/**
	 * Applies one or more refactorings to the target (not the schema) database without
	 * recording any metadata and also without acquiring the lock.
	 * @param refactorings the refactorings to apply
	 * @return summarized counters
	 * @since 1.13.0
	 */
	public Counters apply(Refactoring... refactorings) {

		if (refactorings == null || refactorings.length == 0) {
			return Counters.empty();
		}

		Neo4jVersion neo4jVersion = Neo4jVersion.of(this.context.getConnectionDetails().getServerVersion());
		Neo4jEdition neo4jEdition = Neo4jEdition.of(this.context.getConnectionDetails().getServerEdition());

		CatalogBasedMigration.OperationContext operationContext = new CatalogBasedMigration.OperationContext(
				neo4jVersion, neo4jEdition, (VersionedCatalog) this.context.getCatalog(), this.config,
				this.context::getSession);

		return Arrays.stream(refactorings)
			.filter(Objects::nonNull)
			.sequential()
			.map(CatalogBasedMigration.Operation::refactorWith)
			.map(op -> op.execute(operationContext))
			.reduce(Counters.empty(), Counters::add);
	}

	/**
	 * Applies one or more migrations to the target (not the schema) database without
	 * recording any metadata and also without acquiring the lock.
	 * @param resources one or more resources pointing to parsable migration data
	 * @return the number of migrations applied
	 * @since 1.13.0
	 */
	public int apply(URL... resources) {

		int cnt = 0;
		if (resources == null || resources.length == 0) {
			return cnt;
		}

		Map<String, ResourceBasedMigrationProvider> providers = ResourceBasedMigrationProvider.unique()
			.stream()
			.collect(Collectors.toMap(ResourceBasedMigrationProvider::getExtension, Function.identity()));

		List<Migration> migrations = new ArrayList<>();
		for (URL resource : resources) {
			if (resource == null) {
				continue;
			}

			String path = resource.getPath();
			Matcher matcher = MigrationVersion.VERSION_PATTERN.matcher(path);
			if (!matcher.find()) {
				throw new IllegalArgumentException(Messages.INSTANCE.format("errors.invalid_resource_name", path));
			}
			String ext = matcher.group("ext");
			if (!providers.containsKey(ext)) {
				throw new IllegalArgumentException(Messages.INSTANCE.format("errors.unsupported_extension", ext));
			}
			ResourceBasedMigrationProvider provider = providers.get(ext);
			migrations.addAll(provider.handle(ResourceContext.of(resource, this.config)));
		}

		for (Migration migration : IterableMigrations.of(this.config, migrations)) {
			migration.apply(this.context);
			LOGGER.info(() -> "Applied " + toString(migration));
			++cnt;
		}

		return cnt;
	}

	/**
	 * Cleans the {@link MigrationsConfig#getOptionalSchemaDatabase() selected schema
	 * database}. If there is no schema database selected, the operation uses the
	 * {@link MigrationsConfig#getOptionalDatabase() target database.} If this isn't
	 * configured as either, the users home database will be used. Items te be removed
	 * include:
	 * <ol>
	 * <li>Migration chains (those are the nodes containing information about the applied
	 * migrations</li>
	 * <li>Any log from this tool</li>
	 * <li>Any constraints created by this tool</li>
	 * </ol>
	 * and will delete and drop them in that order. This is a <strong>destructive</strong>
	 * operation, so make sure not to apply it to your production database without
	 * thinking at least twice. It cannot be undone via Neo4j-Migrations.
	 * @param all set to {@literal true} to remove all constructs created by
	 * Neo4j-Migrations, set to {@literal false} to remove all the migration chain for the
	 * selected or automatically determined target database.
	 * @return the result of cleaning the database.
	 * @throws ServiceUnavailableException in case the driver is not connected
	 * @throws MigrationsException for everything caused due to schema objects not
	 * deletable
	 * @since 1.1.0
	 */
	public CleanResult clean(boolean all) {

		Optional<String> optionalMigrationTarget = this.config.getMigrationTargetIn(this.context);
		DeletedChainsWithCounters deletedChainsWithCounters = executeWithinLock(
				() -> clean0(optionalMigrationTarget, all), LifecyclePhase.BEFORE_CLEAN, LifecyclePhase.AFTER_CLEAN,
				true);

		long nodesDeleted = deletedChainsWithCounters.counter.nodesDeleted();
		long relationshipsDeleted = deletedChainsWithCounters.counter.relationshipsDeleted();
		long constraintsRemoved = deletedChainsWithCounters.counter.constraintsRemoved()
				+ deletedChainsWithCounters.additionalConstraintsRemoved;
		long indexesRemoved = 0;
		if (all) {
			SummaryCounters additionalCounters = new MigrationsLock(this.context).clean();
			nodesDeleted += additionalCounters.nodesDeleted();
			relationshipsDeleted += additionalCounters.relationshipsDeleted();
			constraintsRemoved += additionalCounters.constraintsRemoved();
			indexesRemoved += additionalCounters.indexesRemoved();
		}

		return new CleanResult(this.config.getOptionalSchemaDatabase(), deletedChainsWithCounters.chainsDeleted,
				nodesDeleted, relationshipsDeleted, constraintsRemoved, indexesRemoved);
	}

	private DeletedChainsWithCounters clean0(
			@SuppressWarnings("OptionalUsedAsFieldOrParameterType") Optional<String> migrationTarget, boolean all) {

		String query = """
				MATCH (n:__Neo4jMigration)
				WITH n, coalesce(n.migrationTarget, '<default>') as migrationTarget
				WHERE (migrationTarget = coalesce($migrationTarget,'<default>') OR $all)
				DETACH DELETE n
				RETURN DISTINCT migrationTarget
				ORDER BY migrationTarget ASC
				""";

		try (Session session = this.context.getSchemaSession()) {
			DeletedChainsWithCounters deletedChainsWithCounters = session.executeWrite(tx -> {
				Result result = tx.run(query,
						Values.parameters(PROPERTY_MIGRATION_TARGET, migrationTarget.orElse(null), "all", all));
				return new DeletedChainsWithCounters(result.list(r -> r.get(PROPERTY_MIGRATION_TARGET).asString()),
						result.consume().counters());
			});
			ConnectionDetails cd = this.context.getConnectionDetails();
			if (all && HBD.is44OrHigher(cd)) {

				Renderer<Constraint> renderer = Renderer.get(Renderer.Format.CYPHER, Constraint.class);
				RenderConfig dropConfig = RenderConfig.drop()
					.ifExists()
					.forVersionAndEdition(cd.getServerVersion(), cd.getServerEdition());

				return new DeletedChainsWithCounters(deletedChainsWithCounters,
						session.run(renderer.render(UNIQUE_VERSION, dropConfig))
							.consume()
							.counters()
							.constraintsRemoved());
			}

			return deletedChainsWithCounters;
		}
	}

	/**
	 * Deletes the specific version from
	 * {@link MigrationsConfig#getOptionalSchemaDatabase() selected schema database}. If
	 * there is no schema database selected, the operation uses the
	 * {@link MigrationsConfig#getOptionalDatabase() target database.}. If this isn't
	 * configured as either, the users home database will be used. The migration will be
	 * removed from the migration chain without being prior resolved from the filesystem
	 * or classpath. This operation is useful for all scenarios in which you would like to
	 * delete specific migrations from your scripts which would otherwise lead to a
	 * {@link MigrationsException} indicating that more migrations have been applied than
	 * locally resolved.
	 * @param version the version that should be deleted, must not be null.
	 * @return the result of the operation
	 * @since 2.2.0
	 */
	public DeleteResult delete(MigrationVersion version) {

		if (version == null) {
			throw new IllegalArgumentException(Messages.INSTANCE.get("errors.version_required"));
		}

		return executeWithinLock(() -> {
			try (Session session = this.context.getSchemaSession()) {
				return session.executeWrite(tx -> {
					var result = tx.run(ChainTool.generateMigrationDeletionQuery(
							this.config.getMigrationTargetIn(this.context).orElse(null), version));
					MigrationVersion deletedVersion = null;
					if (result.hasNext()) {
						var properties = result.single().get("p");
						deletedVersion = MigrationVersion.parse(properties.get("source").asString());
					}
					var counters = result.consume().counters();
					return new DeleteResult(this.config.getOptionalSchemaDatabase().orElse(null),
							counters.nodesDeleted(), counters.nodesCreated(), counters.relationshipsDeleted(),
							counters.relationshipsCreated(), counters.propertiesSet(), deletedVersion);
				});
			}
		}, null, null, true);
	}

	/**
	 * This command repairs databases containing Neo4j-Migration chains. Those schema
	 * databases need to be repaired if the locally discovered migrations have diverged
	 * from the ones applied to the database. This can have several reasons: Local Cypher
	 * scripts have been edited after they have been recorded with this tool, thus their
	 * checksum doesn't match anymore, local scripts or classes have been deleted or
	 * scripts or classes have been inserted.
	 * <p>
	 * The repairment will take the locally discovered set of migrations (both Cypher
	 * files and classes) as truth and proceed as follows:
	 *
	 * <ol>
	 * <li>Check all the checksums (pairwise by migration version) and fix the recorded
	 * chain if necessary</li>
	 * <li>Check for missing local migrations and delete the missing ones in the
	 * database</li>
	 * <li>Check for inserted local migrations and create new chain entries with current
	 * time stamp</li>
	 * </ol>
	 *
	 * The process does never run migrations, as there is no proper way of telling any
	 * newly found script has been manually run or not.
	 * <p>
	 * This command will throw a {@link MigrationsException} if no local scripts or
	 * classes are discovered at all as that would lead to the deletion of all applied
	 * migrations. In case that is the desired outcome, please use {@link #clean(boolean)}
	 * and optionally specify whether Neo4j-Migration required infrastructure (read
	 * constraints etc.).
	 * @return the result of the repair process, containing detailed information about the
	 * outcome and the changed database content
	 * @since 2.2.0
	 */
	public RepairmentResult repair() {

		return executeWithinLock(() -> {

			var affectedDatabase = this.config.getOptionalSchemaDatabase().orElse(null);

			List<ResolvedMigration> migrations = this.getMigrations();
			if (migrations.isEmpty()) {
				throw new MigrationsException(
						"Zero migrations have been discovered and repairing the database would lead to the deletion of all migrations recorded; if you want that, use the clean operation");
			}

			var validationResult = validate0();
			if (validationResult.isValid() || validationResult.getOutcome() == Outcome.INCOMPLETE_DATABASE) {
				return RepairmentResult.unnecessary(affectedDatabase);
			}

			var nonVerifyingChainBuilder = new ChainBuilder(false);
			MigrationChain remoteChain = nonVerifyingChainBuilder.buildChain(this.context, migrations, true,
					ChainBuilderMode.REMOTE);
			MigrationChain localChain = nonVerifyingChainBuilder.buildChain(this.context, migrations, true,
					ChainBuilderMode.LOCAL);

			var chainTool = new ChainTool(this.config.getVersionComparator(), migrations, localChain, remoteChain);
			var nodesDeleted = 0L;
			var nodesCreated = 0L;
			var relationshipsDeleted = 0L;
			var relationshipsCreated = 0L;
			var propertiesSet = 0L;
			try (var session = this.context.getSchemaSession();
					var tx = session.beginTransaction(TransactionConfig.builder().build())) {
				for (Query query : chainTool.repair(this.config, this.context)) {
					var counters = tx.run(query).consume().counters();
					nodesDeleted += counters.nodesDeleted();
					nodesCreated += counters.nodesCreated();
					relationshipsDeleted += counters.relationshipsDeleted();
					relationshipsCreated += counters.relationshipsCreated();
					propertiesSet += counters.propertiesSet();
				}
				tx.commit();
			}

			return RepairmentResult.repaired(affectedDatabase, nodesDeleted, nodesCreated, relationshipsDeleted,
					relationshipsCreated, propertiesSet);
		}, null, null, true);
	}

	/**
	 * Validates the database against the resolved migrations. A database is considered to
	 * be in a valid state when all resolved migrations have been applied (there are no
	 * more pending migrations). If a database is not yet fully migrated, it won't
	 * identify as {@link ValidationResult.Outcome#VALID} but it will indicate via
	 * {@link ValidationResult#needsRepair()} that it doesn't need repair. Applying the
	 * pending migrations via {@link #apply()} will bring the database into a valid state.
	 * Most other outcomes not valid need to be manually fix. One radical fix is calling
	 * {@link Migrations#clean(boolean)} with the same configuration.
	 * @return a validation result, with an outcome, a possible list of warnings and
	 * indicators if the database is in a valid state
	 * @since 1.2.0
	 */
	public ValidationResult validate() {

		return validate(true);
	}

	/**
	 * This is an overload for {@link #validate()} that allows skipping the locking
	 * mechanism. Use with care.
	 * @param doLock use {@literal false} to skip the locking mechanism
	 * @return a validation result, with an outcome, a possible list of warnings and
	 * indicators if the database is in a valid state
	 * @since 2.16.0
	 * @see #validate()
	 */
	public ValidationResult validate(boolean doLock) {

		return executeWithinLock(this::validate0, LifecyclePhase.BEFORE_VALIDATE, LifecyclePhase.AFTER_VALIDATE,
				doLock);
	}

	private ValidationResult validate0() {

		Optional<String> targetDatabase = this.config.getOptionalSchemaDatabase();
		try {
			List<ResolvedMigration> migrations = this.getMigrations();
			MigrationChain migrationChain = new ChainBuilder(true).buildChain(this.context, migrations, true,
					ChainBuilderMode.COMPARE);
			int numberOfRecordedMigrations = (int) migrationChain.getElements()
				.stream()
				.filter(Migrations::isRecorded)
				.count();
			// Unmet migrations that have not been recorded don't make a database
			// incomplete
			int numberOfExpectedMigrations = migrations.size() - (int) migrationChain.getElements()
				.stream()
				.filter(m -> m.getState() == MigrationState.SKIPPED && !isRecorded(m))
				.count();
			if (numberOfExpectedMigrations == numberOfRecordedMigrations) {
				return new ValidationResult(targetDatabase, Outcome.VALID, (numberOfRecordedMigrations == 0)
						? Collections.singletonList("No migrations resolved.") : Collections.emptyList());
			}
			else if (numberOfExpectedMigrations > numberOfRecordedMigrations) {
				return new ValidationResult(targetDatabase, Outcome.INCOMPLETE_DATABASE, Collections.emptyList());
			}
			return new ValidationResult(targetDatabase, Outcome.UNDEFINED, Collections.emptyList());
		}
		catch (DuplicateMigrationsException ex) {
			return new ValidationResult(targetDatabase, Outcome.DUPLICATE_VERSION, List.of(ex.getMessage()));
		}
		catch (MigrationsException ex) {
			List<String> warnings = List.of(ex.getMessage());
			if (ex.getCause() instanceof IndexOutOfBoundsException) {
				return new ValidationResult(targetDatabase, Outcome.INCOMPLETE_MIGRATIONS, warnings);
			}
			return new ValidationResult(targetDatabase, Outcome.DIFFERENT_CONTENT, warnings);
		}
	}

	/**
	 * Retrieves the local catalog, containing constraints and indexes.
	 * @return the local catalog
	 * @since 1.7.0
	 */
	public Catalog getLocalCatalog() {

		// Retrieving the migrations will initialize the local catalog
		if (getMigrations().isEmpty()) {
			return Catalog.empty();
		}
		return this.context.getCatalog();
	}

	/**
	 * Retrieves the database catalog.
	 * @return the database catalog
	 * @since 1.7.0
	 */
	public Catalog getDatabaseCatalog() {

		return executeWithinLock(() -> {
			try (Session session = this.context.getSession()) {
				Neo4jVersion neo4jVersion = Neo4jVersion.of(this.context.getConnectionDetails().getServerVersion());
				return DatabaseCatalog.of(neo4jVersion, session, true);
			}
		}, null, null, true);
	}

	private <T> T executeWithinLock(Supplier<T> executable, @Nullable LifecyclePhase before,
			@Nullable LifecyclePhase after, boolean doLock) {

		this.driver.verifyConnectivity();

		MigrationsLock lock = new MigrationsLock(this.context);
		try {
			if (doLock) {
				lock.lock();
			}
			if (this.beforeFirstUseHasBeenCalled.compareAndSet(false, true)) {
				invokeCallbacks(LifecyclePhase.BEFORE_FIRST_USE);
			}
			try {
				invokeCallbacks(before);
				return executable.get();
			}
			finally {
				invokeCallbacks(after);
			}
		}
		finally {
			try {
				if (lock.isLocked()) {
					lock.unlock();
				}
			}
			catch (Exception ex) {
				LOGGER.log(Level.SEVERE,
						"Could not unlock… Please check for residues (Nodes labeled `__Neo4jMigrationsLock`).");
			}
		}
	}

	/**
	 * Invokes callbacks.
	 * @param phase can be {@literal null}, no callback will be involved then
	 */
	private void invokeCallbacks(@Nullable LifecyclePhase phase) {

		if (phase == null) {
			return;
		}

		LifecycleEvent event = new DefaultLifecycleEvent(phase, this.context);
		this.getCallbacks().getOrDefault(phase, Collections.emptyList()).forEach(callback -> {
			try {
				callback.on(event);
			}
			catch (Exception ex) {
				throw new MigrationsException("Could not invoke " + toString(callback, phase) + ".", ex);
			}
			LOGGER.log(Level.INFO, logMessageSupplier(callback, phase));
		});
	}

	/**
	 * {@return the last version in the chain that has actually been applied}
	 */
	private Optional<MigrationVersion> getLastAppliedVersion() {

		return findVersion("""
				MATCH (t:__Neo4jMigration)
				WHERE coalesce(t.migrationTarget,'<default>') = coalesce($migrationTarget,'<default>')
				  AND NOT (t)-[:MIGRATED_TO]->(:__Neo4jMigration)
				MATCH p=(l:__Neo4jMigration)-[:MIGRATED_TO*0..]->(t)
				WHERE NOT coalesce(l.skipped, false)
				  AND all(n IN tail(nodes(p)) WHERE coalesce(n.skipped, false))
				  AND NOT (l.version = 'BASELINE' AND length(p) > 0)
				RETURN l
				""");
	}

	/**
	 * {@return the last version in the chain, regardless whether it has been applied or
	 * skipped}
	 */
	private Optional<MigrationVersion> getLastRecordedVersion() {

		return findVersion(
				"MATCH (l:__Neo4jMigration) WHERE coalesce(l.migrationTarget,'<default>') = coalesce($migrationTarget,'<default>') AND NOT (l)-[:MIGRATED_TO]->(:__Neo4jMigration) RETURN l");
	}

	private Optional<MigrationVersion> findVersion(String query) {

		try (Session session = this.context.getSchemaSession()) {
			Node lastMigration = session
				.executeRead(tx -> tx
					.run(query,
							Collections.singletonMap(PROPERTY_MIGRATION_TARGET,
									this.config.getMigrationTargetIn(this.context).orElse(null)))
					.single()
					.get(0)
					.asNode());

			String version = lastMigration.get(PROPERTY_MIGRATION_VERSION).asString();
			String description = lastMigration.get(PROPERTY_MIGRATION_DESCRIPTION).asString();

			return Optional.of(MigrationVersion.withValueAndDescription(version, description,
					lastMigration.get("repeatable").asBoolean(false)));
		}
		catch (NoSuchRecordException ex) {
			return Optional.empty();
		}
	}

	boolean checksumOfRepeatableChanged(MigrationChain currentChain, Migration migration) {

		if (!migration.isRepeatable()) {
			return false;
		}

		Optional<String> appliedChecksum = currentChain.getElements()
			.stream()
			.filter(e -> e.getVersion().equals(migration.getVersion().getValue()))
			.findFirst()
			.flatMap(MigrationChain.Element::getChecksum);
		return !ChainBuilder.matches(appliedChecksum, migration);
	}

	/**
	 * Checks if an element is stored in the database, either as applied or as skipped.
	 * @param element the element to check
	 * @return {@literal true} if the element is stored in the database
	 */
	private static boolean isRecorded(MigrationChain.Element element) {
		return element.getInstalledOn().isPresent();
	}

	/**
	 * Decides whether a migration that is already part of the recorded chain must be
	 * applied (again). That is only ever the case for repeatable migrations: Either if
	 * they have been skipped before or if their content changed.
	 * @param chain the current chain
	 * @param element the recorded element
	 * @param active the active variant of the migration if any
	 * @return {@literal true} if the migration must be applied (again)
	 */
	private boolean mustBeRepeated(MigrationChain chain, MigrationChain.Element element, @Nullable Migration active) {

		if (active == null || !active.isRepeatable()) {
			return false;
		}
		return element.getState() == MigrationState.SKIPPED || checksumOfRepeatableChanged(chain, active);
	}

	private static void logNotApplied(MigrationChain.Element element, ResolvedMigration migration) {

		var name = toString(migration.representative());
		if (element.getState() == MigrationState.APPLIED) {
			LOGGER.log(Level.INFO, "Skipping already applied migration {0}", name);
		}
		else if (!migration.hasUnmetAssumptions()) {
			LOGGER.log(Level.INFO,
					"Migration {0} has been recorded as skipped due to unmet assumptions and will not be applied",
					name);
		}
	}

	private void applyAll(List<ResolvedMigration> migrations) {

		ensureConstraints(this.context);

		// Validate and build the chain of migrations
		MigrationChain chain = this.chainBuilder.buildChain(this.context, migrations);
		StopVersion optionalStop = MigrationVersion.findTargetVersion(chain, this.config.getTarget()).orElse(null);

		Map<String, MigrationChain.Element> recordedElements = chain.getElements()
			.stream()
			.filter(Migrations::isRecorded)
			.collect(Collectors.toMap(MigrationChain.Element::getVersion, Function.identity()));

		StopWatch stopWatch = new StopWatch();
		MigrationVersion previousVersion = getLastRecordedVersion().orElseGet(MigrationVersion::baseline);
		Map<MigrationVersion, ResolvedMigration> migrationsByVersion = migrations.stream()
			.collect(Collectors.toMap(ResolvedMigration::getVersion, Function.identity()));
		var representatives = migrations.stream().map(ResolvedMigration::representative).toList();
		for (Migration migration : IterableMigrations.of(this.config, representatives, optionalStop)) {
			var resolvedMigration = Objects.requireNonNull(migrationsByVersion.get(migration.getVersion()));
			var recordedElement = recordedElements.get(migration.getVersion().getValue());
			var mode = RecordingMode.APPLIED;

			if (recordedElement == null
					&& this.config.getVersionComparator().compare(migration.getVersion(), previousVersion) < 0) {
				previousVersion = MigrationVersion.baseline();
			}

			boolean skipApplication = false;
			Supplier<String> logMessage = () -> String.format("Applied migration %s.", toString(migration));
			if (recordedElement != null) {
				if (!mustBeRepeated(chain, recordedElement, resolvedMigration.active())) {
					logNotApplied(recordedElement, resolvedMigration);
					previousVersion = migration.getVersion();
					skipApplication = true;
				}
				else if (recordedElement.getState() == MigrationState.SKIPPED) {
					logMessage = () -> String.format("Applied previously skipped repeatable migration %s.",
							toString(migration));
					mode = RecordingMode.REPEATED_AFTER_SKIP;
				}
				else {
					logMessage = () -> String.format("Reapplied changed repeatable migration %s", toString(migration));
					mode = RecordingMode.REPEATED;
				}
			}
			else if (resolvedMigration.hasUnmetAssumptions()) {
				// The reasons have already been logged during discovery
				previousVersion = recordMigration(chain.getUsername(), previousVersion, migration, 0,
						RecordingMode.SKIPPED);
				skipApplication = true;
			}

			if (skipApplication) {
				continue;
			}
			previousVersion = applyOne(migration, stopWatch, previousVersion, chain, mode, logMessage);
		}
	}

	private MigrationVersion applyOne(Migration migration, StopWatch stopWatch, MigrationVersion previousVersion,
			MigrationChain chain, RecordingMode mode, Supplier<String> logMessage) {
		try {
			stopWatch.start();
			migration.apply(this.context);
			long executionTime = stopWatch.stop();
			previousVersion = recordMigration(chain.getUsername(), previousVersion, migration, executionTime, mode);

			LOGGER.log(Level.INFO, logMessage);
		}
		catch (Exception ex) {
			if (HBD.constraintProbablyRequiredEnterpriseEdition(ex, getConnectionDetails())) {
				throw new MigrationsException(Messages.INSTANCE.format("errors.edition_mismatch", toString(migration),
						getConnectionDetails().getServerEdition()));
			}
			throw MigrationsException.of(ex, () -> "Could not apply migration: " + toString(migration) + ".");
		}
		finally {
			stopWatch.reset();
		}
		return previousVersion;
	}

	private MigrationVersion recordMigration(String neo4jUser, MigrationVersion previousVersion,
			Migration appliedMigration, long executionTime, RecordingMode mode) {

		Optional<String> migrationTarget = this.context.getConfig().getMigrationTargetIn(this.context);
		Map<String, Object> parameters = new HashMap<>();
		parameters.put("neo4jUser", neo4jUser);
		parameters.put("previousVersion", previousVersion.getValue());
		parameters.put("appliedMigration", toProperties(appliedMigration, mode == RecordingMode.SKIPPED));
		parameters.put("installedBy", this.config.getOptionalInstalledBy().map(Values::value).orElse(Values.NULL));
		parameters.put("executionTime", executionTime);
		parameters.put(PROPERTY_MIGRATION_TARGET, migrationTarget.orElse(null));

		TransactionCallback<Optional<ReplacedMigration>> uow;
		if (mode == RecordingMode.REPEATED || mode == RecordingMode.REPEATED_AFTER_SKIP) {
			uow = recordRepeatedMigration(mode, parameters);
		}
		else {
			uow = recordStandardMigration(previousVersion, migrationTarget, parameters);
		}

		var rewireQuery = """
				MATCH ()-[oldRel]->(oldEnd)
				WHERE id(oldRel) = $oldRelId
				MATCH (inserted) WHERE id(inserted) = $insertedId
				MERGE (inserted) -[r:MIGRATED_TO]-> (oldEnd)
				SET r = properties(oldRel)
				DELETE (oldRel)
				""";

		try (Session session = this.context.getSchemaSession()) {
			session.executeWriteWithoutResult(t -> {
				Optional<ReplacedMigration> optionalReplacedMigration = uow.execute(t);
				Consumer<ReplacedMigration> rewire = replacedMigration -> {
					var parameter = Map.<String, Object>of(OLD_REL_ID, replacedMigration.oldRelId(), INSERTED_ID,
							replacedMigration.newMigrationNodeId());
					t.run(rewireQuery, parameter).consume();
				};
				optionalReplacedMigration.ifPresent(rewire);
			});
		}

		return appliedMigration.getVersion();
	}

	private static TransactionCallback<Optional<ReplacedMigration>> recordRepeatedMigration(RecordingMode mode,
			Map<String, Object> parameters) {
		return t -> {
			if (mode == RecordingMode.REPEATED_AFTER_SKIP) {
				// Another variant than the one being applied might have been recorded
				t.run("MATCH (l:__Neo4jMigration) WHERE l.version = $appliedMigration['version'] AND coalesce(l.migrationTarget,'<default>') = coalesce($migrationTarget,'<default>') "
						+ "SET l += $appliedMigration REMOVE l.skipped", parameters)
					.consume();
			}
			t.run("MATCH (l:__Neo4jMigration) WHERE l.version = $appliedMigration['version'] AND coalesce(l.migrationTarget,'<default>') = coalesce($migrationTarget,'<default>') WITH l "
					+ "CREATE (l) - [:REPEATED {checksum: $appliedMigration['checksum'], at: datetime({timezone: 'UTC'}), in: duration( {milliseconds: $executionTime} ), by: $installedBy, connectedAs: $neo4jUser}] -> (l)",
					parameters)
				.consume();
			return Optional.empty();
		};
	}

	private static TransactionCallback<Optional<ReplacedMigration>> recordStandardMigration(
			MigrationVersion previousVersion, Optional<String> migrationTarget, Map<String, Object> parameters) {
		return t -> {
			String mergePreviousMigration;
			if (migrationTarget.isPresent()) {
				mergePreviousMigration = "MERGE (p:__Neo4jMigration {version: $previousVersion, migrationTarget: $migrationTarget}) WITH p ";
			}
			else {
				Result result = t.run(
						"MATCH (p:__Neo4jMigration {version: $previousVersion}) WHERE p.migrationTarget IS NULL RETURN id(p) AS id",
						Values.parameters("previousVersion", previousVersion.getValue()));
				if (result.hasNext()) {
					parameters.put("id", result.single().get("id").asLong());
					mergePreviousMigration = "MATCH (p) WHERE id(p) = $id WITH p ";
				}
				else {
					mergePreviousMigration = "CREATE (p:__Neo4jMigration {version: $previousVersion}) WITH p ";
				}
			}

			var createNewMigrationAndPath = """
					OPTIONAL MATCH (p) -[om:MIGRATED_TO]-> (ot)
					CREATE (c:__Neo4jMigration) SET c = $appliedMigration, c.migrationTarget = $migrationTarget
					MERGE (p) - [:MIGRATED_TO {at: datetime({timezone: 'UTC'}), in: duration( {milliseconds: $executionTime} ), by: $installedBy, connectedAs: $neo4jUser}] -> (c)
					RETURN id(c) AS insertedId, id(om) AS oldRelId, properties(om), id(ot) AS oldEndId
					""";

			var result = t.run(mergePreviousMigration + " " + createNewMigrationAndPath, parameters).single();
			if (!result.get(OLD_REL_ID).isNull()) {
				return Optional
					.of(new ReplacedMigration(result.get(OLD_REL_ID).asLong(), result.get(INSERTED_ID).asLong()));
			}
			else {
				return Optional.empty();
			}
		};
	}

	private record ReplacedMigration(long oldRelId, long newMigrationNodeId) {
	}

	/**
	 * Defines how a migration is stored in the chain.
	 */
	private enum RecordingMode {

		/** A new element for an applied migration. */
		APPLIED,
		/** A new element for a migration with unmet assumptions. */
		SKIPPED,
		/** An existing, applied element that has been repeated. */
		REPEATED,
		/** An existing, skipped element that has been applied after all. */
		REPEATED_AFTER_SKIP

	}

	static class DeletedChainsWithCounters {

		final List<String> chainsDeleted;

		final SummaryCounters counter;

		final long additionalConstraintsRemoved;

		DeletedChainsWithCounters(List<String> chainsDeleted, SummaryCounters counter) {
			this.chainsDeleted = chainsDeleted;
			this.counter = counter;
			this.additionalConstraintsRemoved = 0L;
		}

		DeletedChainsWithCounters(DeletedChainsWithCounters source, long additionalConstraintsRemoved) {
			this.chainsDeleted = source.chainsDeleted;
			this.counter = source.counter;
			this.additionalConstraintsRemoved = additionalConstraintsRemoved;
		}

	}

}
