/*******************************************************************************
 * Copyright (c) 2026 박재홍
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v1.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-v10.html
 *
 * Contributors:
 *     박재홍 - initial API and implementation
 *******************************************************************************/
package org.springframework.ide.vscode.boot.java.beans.test;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.ide.vscode.boot.bootiful.BootLanguageServerTest;
import org.springframework.ide.vscode.boot.bootiful.IndexerTestConf;
import org.springframework.ide.vscode.boot.test.DefinitionLinkAsserts;
import org.springframework.ide.vscode.commons.languageserver.java.JavaProjectFinder;
import org.springframework.ide.vscode.commons.util.text.LanguageId;
import org.springframework.ide.vscode.languageserver.testharness.Editor;
import org.springframework.ide.vscode.project.harness.BootLanguageServerHarness;
import org.springframework.ide.vscode.project.harness.ProjectsHarness;
import org.springframework.test.context.junit.jupiter.SpringExtension;

/**
 * Tests lifecycle method completion and navigation in the Java editor.
 *
 * @author 박재홍
 */
@ExtendWith(SpringExtension.class)
@BootLanguageServerTest
@Import({ IndexerTestConf.class, DefinitionLinkAsserts.class })
public class BeanLifecycleMethodProviderTest {

	private static final String SOURCE = """
			package org.test;
			import org.springframework.context.annotation.Bean;

			class Config {
				@Bean(%s)
				%s service() { return null; }
			}
			interface CloseableService {
				void close();
				private void helper() {}
			}
			class Parent {
				void inherited() {}
				void stop() {}
			}
			class Service extends Parent implements CloseableService {
				Service() {}
				private void start() {}
				void stop(int code) {}
				@Override void stop() {}
				public void close() {}
				void withArgument(String arg) {}
				static void factory() {}
				String value() { return ""; }
			}
			""";

	@Autowired private BootLanguageServerHarness harness;
	@Autowired private JavaProjectFinder projectFinder;
	@Autowired private DefinitionLinkAsserts links;
	private String uri;

	@BeforeEach
	public void setup() throws Exception {
		harness.intialize(null);
		Path project = Path.of(ProjectsHarness.class.getResource("/test-projects/test-spring-indexing/").toURI());
		uri = project.resolve("src/main/java/org/test/Config.java").toUri().toString();
	}

	private Editor editor(String attributes, String type) throws Exception {
		return harness.newEditor(LanguageId.JAVA, SOURCE.formatted(attributes, type), uri);
	}

	@Test
	public void completesPrivateAndInheritedMethodsWithoutDuplicates() throws Exception {
		editor("initMethod = \"<*>\"", "Service").assertCompletionLabels("close", "inherited", "start", "stop");
	}

	@Test
	public void replacesOnlyTheMethodName() throws Exception {
		Editor editor = editor("name = \"service\", destroyMethod = \"sto<*>p\"", "Service");
		var proposals = editor.assertCompletionLabels("stop");
		editor.apply(proposals.get(0));
		assertEquals(SOURCE.formatted("name = \"service\", destroyMethod = \"stop<*>\"", "Service"), editor.getText());
	}

	@Test
	public void completesAnInterfaceMethodFromAJar() throws Exception {
		editor("destroyMethod = <*>", "org.springframework.beans.factory.DisposableBean")
				.assertCompletionLabels("destroy");
	}

	@Test
	public void navigatesToAnInterfaceMethodFromAJar() throws Exception {
		String type = "org.springframework.beans.factory.DisposableBean";
		Editor editor = editor("destroyMethod = \"destroy\"", type);
		var project = projectFinder.find(new TextDocumentIdentifier(uri)).orElseThrow();
		links.assertLinkTargets(editor, "\"destroy\"", project, null, DefinitionLinkAsserts.method(type, "destroy"));
	}

	@Test
	public void prefersTheMostSpecificDefaultMethod() throws Exception {
		Editor editor = harness.newEditor(LanguageId.JAVA, """
				package org.test;
				import org.springframework.context.annotation.Bean;

				interface Base {
					default void start() {}
				}
				interface Child extends Base {
					@Override default void start() {}
				}
				class Service implements Base, Child {}
				class Config {
					@Bean(initMethod = "st<*>art")
					Service service() { return null; }
				}
				""", uri);
		editor.assertCompletionLabels("start");
		Range range = editor.rangeOf("@Override default void start()", "start");
		editor.assertDefinitionLinkTargets("\"start\"", List.of(new LocationLink(uri, range, range)));
	}

	@ParameterizedTest
	@ValueSource(strings = { "PropertyUsageOutsideOfBeans", "Derived" })
	public void resolvesMethodsInAnotherSourceFile(String type) throws Exception {
		Path source = Path.of(URI.create(uri)).resolveSibling("properties/PropertyUsageOutsideOfBeans.java");
		String target = source.toUri().toString();
		Editor other = harness.newEditor(LanguageId.JAVA, Files.readString(source), target);
		Range range = other.rangeOf("void scheduled()", "scheduled");
		Editor editor = harness.newEditor(LanguageId.JAVA, """
				package org.test;
				import org.springframework.context.annotation.Bean;
				import org.test.properties.PropertyUsageOutsideOfBeans;

				class Derived extends PropertyUsageOutsideOfBeans {}
				class Config {
					@Bean(initMethod = "sch<*>eduled")
					%s service() { return null; }
				}
				""".formatted(type), uri);
		editor.assertCompletionLabels("scheduled");
		editor.assertDefinitionLinkTargets("\"scheduled\"", List.of(new LocationLink(target, range, range)));
	}

	@Test
	public void navigatesToPrivateAndOverriddenMethods() throws Exception {
		Editor editor = editor("initMethod = \"start\", destroyMethod = \"stop\"", "Service");
		Range start = editor.rangeOf("private void start()", "start");
		Range stop = editor.rangeOf("@Override void stop()", "stop");
		editor.assertDefinitionLinkTargets("\"start\"", List.of(new LocationLink(uri, start, start)));
		editor.assertDefinitionLinkTargets("\"stop\"", List.of(new LocationLink(uri, stop, stop)));
	}

	@Test
	public void navigatesToInheritedMethodFromConcatenatedValue() throws Exception {
		Editor editor = editor("initMethod = \"inher\" + \"ited\"", "Service");
		Range inherited = editor.rangeOf("void inherited()", "inherited");
		editor.assertDefinitionLinkTargets("\"inher\"", List.of(new LocationLink(uri, inherited, inherited)));
	}

	@Test
	public void ignoresUnrelatedAttributesAndIneligibleMethods() throws Exception {
		Editor editor = editor("name = \"sta<*>rt\", destroyMethod = \"withArgument\"", "Service");
		editor.assertCompletionLabels();
		editor.assertNoDefinitionLinkTargets("\"start\"");
		editor.assertNoDefinitionLinkTargets("\"withArgument\"");
	}

	@Test
	public void ignoresUnknownReturnTypes() throws Exception {
		editor("initMethod = \"<*>\"", "Unknown").assertCompletionLabels();
	}

	@Test
	public void canDisableCompletionWithoutDisablingNavigation() throws Exception {
		harness.changeConfiguration(Map.of("boot-java", Map.of("feature-flags", Map.of("bean-lifecycle-method-completion", false))));
		Editor editor = editor("initMethod = \"sta<*>rt\"", "Service");
		editor.assertCompletionLabels();
		Range range = editor.rangeOf("private void start()", "start");
		editor.assertDefinitionLinkTargets("\"start\"", List.of(new LocationLink(uri, range, range)));
	}

	@Test
	public void canDisableNavigationWithoutDisablingCompletion() throws Exception {
		harness.changeConfiguration(Map.of("boot-java", Map.of("feature-flags", Map.of("bean-lifecycle-method-navigation", false))));
		Editor editor = editor("initMethod = \"sta<*>rt\"", "Service");
		editor.assertCompletionLabels("start");
		editor.assertNoDefinitionLinkTargets("\"start\"");
	}
}
