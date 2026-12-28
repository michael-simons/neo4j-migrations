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
package ac.simons.neo4j.migrations.examples.sb;

import ac.simons.neo4j.migrations.core.JavaBasedMigration;
import ac.simons.neo4j.migrations.core.MigrationContext;

import org.springframework.stereotype.Component;

/**
 * An example that migrations might also be Spring components.
 *
 * @author Michael J. Simons
 */
@Component
@SuppressWarnings("squid:S101") // The name is required to derive the version
public class V040__AFreshSpringMigration implements JavaBasedMigration {

	private final PersonRepository personRepository;

	public V040__AFreshSpringMigration(PersonRepository personRepository) {
		this.personRepository = personRepository;
	}

	@Override
	public void apply(MigrationContext context) {
		this.personRepository.save(new Person("Kasper was here"));
	}

}
