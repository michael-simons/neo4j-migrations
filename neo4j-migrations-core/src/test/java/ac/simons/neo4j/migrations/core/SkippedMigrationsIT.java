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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import ac.simons.neo4j.migrations.core.MigrationChain.ChainBuilderMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatNoException;

/**
 * Tests for recording migrations with unmet assumptions. The assumptions depend on the
 * presence of a node labelled {@code Flag}, so that they can be changed without upgrading
 * a database.
 *
 * @author Michael J. Simons
 */
class SkippedMigrationsIT extends TestBase {

	private static final String IF_FLAG = "// assume q' MATCH (f:Flag) RETURN count(f) = 1\n";

	private static final String IF_NO_FLAG = "// assume q' MATCH (f:Flag) RETURN count(f) = 0\n";

	@TempDir
	Path dir;

	@Test // GH-557
	void skippedMigrationsMustNotBeAppliedWhenAssumptionsAreMetLater() throws IOException {

		script("V1__One.cypher", "CREATE (:One)");
		script("V2__Two.cypher", IF_FLAG + "CREATE (:Two)");
		script("V3__Three.cypher", "CREATE (:Three)");

		assertThat(migrations().apply()).hasValue(MigrationVersion.withValue("3"));
		assertThat(recordedChain()).containsExactly("1", "2 (skipped)", "3");
		assertThat(states(migrations())).containsExactly("1 APPLIED", "2 SKIPPED", "3 APPLIED");

		setFlag();

		assertThat(migrations().validate().isValid()).isTrue();
		assertThat(migrations().apply()).hasValue(MigrationVersion.withValue("3"));
		assertThat(recordedChain()).containsExactly("1", "2 (skipped)", "3");
		assertThat(count("Two")).isZero();
		assertThat(migrations().info().isApplied("2")).isFalse();
	}

	@Test // GH-557
	void appliedMigrationsMustNotFailWhenAssumptionsAreUnmetLater() throws IOException {

		script("V1__One.cypher", "CREATE (:One)");
		script("V2__Two.cypher", IF_NO_FLAG + "CREATE (:Two)");
		script("V3__Three.cypher", "CREATE (:Three)");
		migrations().apply();
		setFlag();

		assertThat(migrations().validate().isValid()).isTrue();
		assertThat(migrations().apply()).hasValue(MigrationVersion.withValue("3"));
		assertThat(states(migrations())).containsExactly("1 APPLIED", "2 APPLIED", "3 APPLIED");
		assertThat(recordedChain()).containsExactly("1", "2", "3");
		assertThat(count("Two")).isOne();
	}

	@ParameterizedTest // GH-557
	@ValueSource(ints = { 1, 2, 3 })
	void chainsWithoutSkippedMigrationsShouldBeBackfilled(int skipped) throws IOException {

		// The chain as created by older versions, not containing the skipped migration
		for (int i = 1; i <= 3; ++i) {
			if (i != skipped) {
				script("V%d__M.cypher".formatted(i), "CREATE (:M%d)".formatted(i));
			}
		}
		migrations().apply();
		script("V%d__M.cypher".formatted(skipped), IF_FLAG + "CREATE (:Skipped)");

		assertThat(migrations().validate().getOutcome()).isEqualTo(ValidationResult.Outcome.VALID);
		assertThat(states(migrations())).contains(skipped + " SKIPPED").hasSize(3);
		assertThat(recordedChain()).hasSize(2);

		var expectedVersion = MigrationVersion.withValue((skipped == 3) ? "2" : "3");
		var expectedChain = List.of("1", "2", "3")
			.stream()
			.map(v -> v.equals(Integer.toString(skipped)) ? v + " (skipped)" : v)
			.toList();
		assertThat(migrations().apply()).hasValue(expectedVersion);
		assertThat(recordedChain()).containsExactlyElementsOf(expectedChain);

		setFlag();
		assertThat(migrations().apply()).hasValue(expectedVersion);
		assertThat(recordedChain()).containsExactlyElementsOf(expectedChain);
		assertThat(count("Skipped")).isZero();

		script("V4__M.cypher", "CREATE (:M4)");
		assertThat(migrations().apply()).hasValue(MigrationVersion.withValue("4"));
		assertThat(recordedChain()).hasSize(4).endsWith("4");
	}

	@Test // GH-557
	void unknownMigrationsWithMetAssumptionsShouldStillFail() throws IOException {

		script("V1__One.cypher", "CREATE (:One)");
		script("V3__Three.cypher", "CREATE (:Three)");
		migrations().apply();
		script("V2__Two.cypher", IF_NO_FLAG + "CREATE (:Two)");

		var migrations = migrations();
		assertThatExceptionOfType(MigrationsException.class).isThrownBy(migrations::apply)
			.withMessage("Unexpected migration at index 1: 2 (\"Two\").");
	}

	@Test // GH-557
	void locallyMissingMigrationsShouldStillBeDetected() throws IOException {

		script("V1__One.cypher", "CREATE (:One)");
		var toBeDeleted = script("V2__Two.cypher", "CREATE (:Two)");
		script("V4__Four.cypher", "CREATE (:Four)");
		migrations().apply();
		Files.delete(toBeDeleted);
		script("V3__Three.cypher", IF_FLAG + "CREATE (:Three)");

		assertThat(migrations().validate().getOutcome()).isEqualTo(ValidationResult.Outcome.INCOMPLETE_MIGRATIONS);
	}

	@Test // GH-557
	void onlySkippedMigrationsShouldNotCountAsApplied() throws IOException {

		script("V1__One.cypher", IF_FLAG + "CREATE (:One)");
		assertThat(migrations().apply()).isEmpty();
		assertThat(recordedChain()).containsExactly("1 (skipped)");
		assertThat(migrations().info().getLastAppliedVersion()).isEmpty();

		script("V2__Two.cypher", "CREATE (:Two)");
		assertThat(migrations().apply()).hasValue(MigrationVersion.withValue("2"));
		assertThat(recordedChain()).containsExactly("1 (skipped)", "2");
	}

	@Test // GH-557
	void versionsAreOnlySkippedIfNoVariantCanBeApplied() throws IOException {

		script("V1__Old.cypher", IF_NO_FLAG + "CREATE (:Old)");
		script("V1__New.cypher", IF_FLAG + "CREATE (:New)");
		migrations().apply();
		assertThat(recordedChain()).containsExactly("1");

		setFlag();
		assertThatNoException().isThrownBy(() -> migrations().apply());
		assertThat(migrations().validate().isValid()).isTrue();
		assertThat(recordedChain()).containsExactly("1");
		assertThat(count("Old")).isOne();
		assertThat(count("New")).isZero();
	}

	@Test // GH-557
	void noVariantOfASkippedVersionMustBeApplied() throws IOException {

		script("V1__A.cypher", IF_FLAG + "CREATE (:A)");
		script("V1__B.cypher", "// assume q' RETURN false\nCREATE (:B)");
		migrations().apply();
		assertThat(recordedChain()).containsExactly("1 (skipped)");

		setFlag();
		migrations().apply();
		assertThat(recordedChain()).containsExactly("1 (skipped)");
		assertThat(count("A")).isZero();
	}

	@Test // GH-557
	void changingSkippedMigrationsShouldNotFail() throws IOException {

		script("V1__One.cypher", IF_FLAG + "CREATE (:One)");
		migrations().apply();
		script("V1__One.cypher", IF_FLAG + "CREATE (:Changed)");

		assertThatNoException().isThrownBy(() -> migrations().apply());
		assertThat(migrations().validate().isValid()).isTrue();
	}

	@Test // GH-557
	void skippedRepeatableMigrationsShouldBeAppliedOnceAssumptionsAreMet() throws IOException {

		script("R1__One.cypher", IF_FLAG + "CREATE (:One)");
		script("V2__Two.cypher", "CREATE (:Two)");
		migrations().apply();
		assertThat(recordedChain()).containsExactly("1 (skipped)", "2");
		migrations().apply();
		assertThat(count("One")).isZero();

		setFlag();
		migrations().apply();
		assertThat(recordedChain()).containsExactly("1", "2");
		assertThat(states(migrations())).containsExactly("1 APPLIED", "2 APPLIED");
		assertThat(count("One")).isOne();

		// Not changed, hence not repeated
		migrations().apply();
		assertThat(count("One")).isOne();

		// Changed, but unmet again
		run("MATCH (f:Flag) DELETE f");
		script("R1__One.cypher", IF_FLAG + "CREATE (:One {changed: true})");
		migrations().apply();
		assertThat(states(migrations())).containsExactly("1 APPLIED", "2 APPLIED");
		assertThat(count("One")).isOne();

		setFlag();
		migrations().apply();
		assertThat(count("One")).isEqualTo(2);
	}

	@Test // GH-557
	void infoShouldContainMigrationsThatWillBeSkipped() throws IOException {

		script("V1__One.cypher", "CREATE (:One)");
		script("V2__Two.cypher", IF_FLAG + "CREATE (:Two)");

		var migrations = migrations();
		assertThat(states(migrations)).containsExactly("1 PENDING", "2 SKIPPED");
		assertThat(migrations.info(ChainBuilderMode.LOCAL).getElements()).extracting(MigrationChain.Element::getState)
			.containsExactly(MigrationState.PENDING, MigrationState.SKIPPED);
		assertThat(migrations.info().prettyPrint()).contains("SKIPPED");
		assertThat(migrations.validate().getOutcome()).isEqualTo(ValidationResult.Outcome.INCOMPLETE_DATABASE);
		migrations.apply();
		assertThat(migrations.info(ChainBuilderMode.REMOTE).getElements()).extracting(MigrationChain.Element::getState)
			.containsExactly(MigrationState.APPLIED, MigrationState.SKIPPED);
	}

	@Test // GH-557
	void targetVersionShouldBeRespected() throws IOException {

		script("V1__One.cypher", "CREATE (:One)");
		script("V2__Two.cypher", IF_FLAG + "CREATE (:Two)");
		script("V3__Three.cypher", "CREATE (:Three)");
		script("V4__Four.cypher", IF_FLAG + "CREATE (:Four)");

		migrations(b -> b.withTarget("next")).apply();
		assertThat(recordedChain()).containsExactly("1");
		migrations(b -> b.withTarget("V2")).apply();
		assertThat(recordedChain()).containsExactly("1", "2 (skipped)");
		migrations(b -> b.withTarget("next")).apply();
		assertThat(recordedChain()).containsExactly("1", "2 (skipped)", "3");
		migrations(b -> b.withTarget("latest")).apply();
		assertThat(recordedChain()).containsExactly("1", "2 (skipped)", "3", "4 (skipped)");
	}

	@Test // GH-557
	void repairShouldKeepMigrationsWithUnmetAssumptions() throws IOException {

		script("V1__One.cypher", "CREATE (:One)");
		script("V2__Two.cypher", IF_NO_FLAG + "CREATE (:Two)");
		script("V3__Three.cypher", IF_FLAG + "CREATE (:Three)");
		script("V5__Five.cypher", "CREATE (:Five)");
		migrations().apply();
		var checksum = checksumOf("2");

		setFlag();
		script("V1__One.cypher", "CREATE (:Changed)");
		script("V2__Zwei.cypher", IF_FLAG + "CREATE (:Zwei)");
		script("V4__Four.cypher", "// assume q' RETURN false\nCREATE (:Four)");
		assertThat(migrations().validate().needsRepair()).isTrue();

		migrations().repair();
		assertThat(recordedChain()).containsExactly("1", "2", "3 (skipped)", "4 (skipped)", "5");
		assertThat(checksumOf("2")).isEqualTo(checksum);
		assertThat(migrations().validate().isValid()).isTrue();
	}

	@Test // GH-557
	void skippedMigrationsCanBeDeletedAndAppliedAfterwards() throws IOException {

		script("V1__One.cypher", "CREATE (:One)");
		script("V2__Two.cypher", IF_FLAG + "CREATE (:Two)");
		migrations().apply();
		setFlag();

		var result = migrations().delete(MigrationVersion.withValue("2"));
		assertThat(result.getVersion()).hasValue(MigrationVersion.withValue("2"));
		assertThat(migrations().apply()).hasValue(MigrationVersion.withValue("2"));
		assertThat(recordedChain()).containsExactly("1", "2");
		assertThat(count("Two")).isOne();
	}

	@Test // GH-557
	void localCatalogShouldOnlyContainItemsOfAppliedMigrations() throws IOException {

		catalog("V1__Skipped.xml", "count(f) = 1", "skipped");
		catalog("V2__Applied.xml", "count(f) = 0", "applied");
		assertThat(migrations().getLocalCatalog().getItems()).extracting(i -> i.getName().getValue())
			.containsExactly("applied");
		migrations().apply();
		setFlag();

		// Would contain "skipped" and miss "applied" if only the current assumptions
		// were taken into account
		assertThat(migrations().getLocalCatalog().getItems()).extracting(i -> i.getName().getValue())
			.containsExactly("applied");

		script("V3__Verify.xml", """
				<?xml version="1.0" encoding="UTF-8" standalone="no"?>
				<migration xmlns="https://michael-simons.github.io/neo4j-migrations">
					<verify/>
				</migration>
				""");
		assertThat(migrations().apply()).hasValue(MigrationVersion.withValue("3"));
	}

	private Path script(String name, String content) throws IOException {
		return Files.writeString(this.dir.resolve(name), name.endsWith(".xml") ? content : content + ";\n");
	}

	private void catalog(String name, String condition, String constraint) throws IOException {
		script(name, """
				<?xml version="1.0" encoding="UTF-8" standalone="no"?>
				<migration xmlns="https://michael-simons.github.io/neo4j-migrations">
					<?assume q' MATCH (f:Flag) RETURN %s ?>
					<catalog>
						<constraints>
							<constraint name="%2$s" type="unique">
								<label>%2$s</label>
								<properties>
									<property>id</property>
								</properties>
							</constraint>
						</constraints>
					</catalog>
					<create ref="%2$s"/>
				</migration>
				""".formatted(condition, constraint));
	}

	private Migrations migrations() {
		return migrations(UnaryOperator.identity());
	}

	/**
	 * Creates a new instance each time, as assumptions are evaluated only once per
	 * instance.
	 * @param customizer applied to the configuration
	 * @return a fresh instance
	 */
	private Migrations migrations(UnaryOperator<MigrationsConfig.Builder> customizer) {
		var builder = MigrationsConfig.builder().withLocationsToScan("file:" + this.dir.toAbsolutePath());
		return new Migrations(customizer.apply(builder).build(), this.driver);
	}

	private static List<String> states(Migrations migrations) {
		return migrations.info().getElements().stream().map(e -> e.getVersion() + " " + e.getState()).toList();
	}

	private void setFlag() {
		run("CREATE (:Flag)");
	}

	private void run(String query) {
		try (var session = this.driver.session()) {
			session.run(query).consume();
		}
	}

	private long count(String label) {
		try (var session = this.driver.session()) {
			return session.run("MATCH (n:%s) RETURN count(n)".formatted(label)).single().get(0).asLong();
		}
	}

	private String checksumOf(String version) {
		try (var session = this.driver.session()) {
			return session
				.run("MATCH (n:__Neo4jMigration {version: $version}) RETURN n.checksum", Map.of("version", version))
				.single()
				.get(0)
				.asString();
		}
	}

	private List<String> recordedChain() {
		try (var session = this.driver.session()) {
			return session.run("""
					MATCH p=(b:__Neo4jMigration {version:'BASELINE'})-[:MIGRATED_TO*]->(l:__Neo4jMigration)
					WHERE NOT (l)-[:MIGRATED_TO]->(:__Neo4jMigration)
					UNWIND tail(nodes(p)) AS n
					RETURN n.version + CASE WHEN n.skipped THEN ' (skipped)' ELSE '' END
					""").list(r -> r.get(0).asString());
		}
	}

}
