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
package ac.simons.neo4j.migrations.quarkus;

import java.util.stream.Collectors;

import ac.simons.neo4j.migrations.core.Migrations;
import io.quarkus.test.QuarkusDevModeTest;
import io.quarkus.test.common.WithTestResource;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.neo4j.driver.Driver;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Makes sure that changes to migrations are picked up in dev mode. The changes are
 * detected on the next HTTP request.
 *
 * @author Michael J. Simons
 */
@Testcontainers(disabledWithoutDocker = true)
@WithTestResource(Neo4jTestResource.class)
class DevModeIT {

	@RegisterExtension
	static QuarkusDevModeTest test = new QuarkusDevModeTest().withApplicationRoot(archive -> {
		archive.addClass(StateResource.class);
		archive.addAsResource("application.properties");
		archive.addAsResource("neo4j/migrations");
	});

	@Test
	void shouldPickUpNewAndChangedMigrations() {

		assertThat(get("/state/versions")).isEqualTo("0001:APPLIED");

		// Must be repeatable, so that it can be changed afterwards
		test.addResourceFile("neo4j/migrations/R0002__Repeatable.cypher", "CREATE (:DevMode {value: 'new'});");
		assertThat(get("/state/versions")).isEqualTo("0001:APPLIED,0002:APPLIED");
		assertThat(get("/state/values")).isEqualTo("new");

		test.modifyResourceFile("neo4j/migrations/R0002__Repeatable.cypher", s -> s.replace("new", "changed"));
		assertThat(get("/state/values")).isEqualTo("changed,new");
	}

	/**
	 * The database is shared with the other integration tests.
	 */
	@AfterEach
	void clean() {
		RestAssured.delete("/state").then().statusCode(204);
	}

	private static String get(String path) {
		return RestAssured.get(path).then().statusCode(200).extract().asString();
	}

	/**
	 * Exposes the state of the database, must be public for Quarkus.
	 */
	@Path("/state")
	public static class StateResource {

		@Inject
		Migrations migrations;

		@Inject
		Driver driver;

		@DELETE
		public void clean() {
			this.migrations.clean(true);
			this.driver.executableQuery("MATCH (n:DevMode) DELETE n").execute();
		}

		@GET
		@Path("/versions")
		public String versions() {
			return this.migrations.info()
				.getElements()
				.stream()
				.map(e -> e.getVersion() + ":" + e.getState())
				.collect(Collectors.joining(","));
		}

		@GET
		@Path("/values")
		public String values() {
			return this.driver.executableQuery("MATCH (n:DevMode) RETURN n.value AS value ORDER BY value")
				.execute()
				.records()
				.stream()
				.map(r -> r.get("value").asString())
				.collect(Collectors.joining(","));
		}

	}

}
