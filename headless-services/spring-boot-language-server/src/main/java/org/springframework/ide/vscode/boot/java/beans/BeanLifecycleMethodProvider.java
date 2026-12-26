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
package org.springframework.ide.vscode.boot.java.beans;

import static org.springframework.ide.vscode.boot.app.FeatureFlagGuards.onlyWhen;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Stream;

import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.ITypeBinding;
import org.eclipse.jdt.core.dom.MethodDeclaration;
import org.eclipse.jdt.core.dom.Modifier;
import org.eclipse.jdt.core.dom.NodeFinder;
import org.eclipse.jdt.core.dom.SimpleName;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.jsonrpc.CancelChecker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ide.vscode.boot.app.BootJavaConfig;
import org.springframework.ide.vscode.boot.app.FeatureFlag;
import org.springframework.ide.vscode.boot.java.Annotations;
import org.springframework.ide.vscode.boot.java.IJavaLocationLinksProvider;
import org.springframework.ide.vscode.boot.java.annotations.AnnotationAttributeCompletionProvider;
import org.springframework.ide.vscode.boot.java.annotations.AnnotationAttributeProposal;
import org.springframework.ide.vscode.boot.java.annotations.AnnotationHierarchies;
import org.springframework.ide.vscode.boot.java.links.JavaElementLocationProvider;
import org.springframework.ide.vscode.boot.java.links.SourceLinks;
import org.springframework.ide.vscode.boot.java.utils.ASTUtils;
import org.springframework.ide.vscode.boot.java.utils.DocumentContentProvider;
import org.springframework.ide.vscode.boot.java.utils.SpringIndexerJavaParserUtils;
import org.springframework.ide.vscode.commons.java.IJavaProject;
import org.springframework.ide.vscode.commons.java.IMethod;
import org.springframework.ide.vscode.commons.java.IType;
import org.springframework.ide.vscode.commons.util.text.TextDocument;

/**
 * Completes and resolves lifecycle methods on the declared return type of a {@code @Bean} method.
 *
 * @author 박재홍
 */
public class BeanLifecycleMethodProvider implements IJavaLocationLinksProvider {

	private static final Logger log = LoggerFactory.getLogger(BeanLifecycleMethodProvider.class);

	private static final String INIT_METHOD = "initMethod";
	private static final String DESTROY_METHOD = "destroyMethod";

	private final DocumentContentProvider documents;
	private final JavaElementLocationProvider locations;

	public BeanLifecycleMethodProvider(DocumentContentProvider documents, JavaElementLocationProvider locations) {
		this.documents = documents;
		this.locations = locations;
	}

	static Map<String, AnnotationAttributeCompletionProvider> completionProviders(BootJavaConfig config, TextDocument doc) {
		AnnotationAttributeCompletionProvider candidates = (project, node) ->
				methods(project, ASTUtils.getNearestAnnotationParent(node), doc.getId(), uri -> doc.get()).stream()
						.map(method -> new AnnotationAttributeProposal(method.name(), method.owner()))
						.toList();
		var provider = onlyWhen(config, FeatureFlag.BEAN_LIFECYCLE_METHOD_COMPLETION, candidates);
		return Map.of(INIT_METHOD, provider, DESTROY_METHOD, provider);
	}

	// Keep only stable identifiers across compilation units.
	private record MethodTarget(String name, String owner, String key) {}

	private record Candidates(List<MethodTarget> methods, boolean incomplete) {}

	private static List<MethodTarget> methods(IJavaProject project, ASTNode annotation, TextDocumentIdentifier docId,
			DocumentContentProvider documents) {
		if (annotation == null || !(annotation.getParent() instanceof MethodDeclaration factory)) {
			return List.of();
		}
		Candidates initial = collectMethods(factory.resolveBinding());
		if (!initial.incomplete()) {
			return initial.methods();
		}

		// The editor cache only puts binaries on the classpath. For an unbuilt return type,
		// let JDT resolve the same declaration against the project's source folders as well.
		int offset = factory.getName().getStartPosition();
		int length = factory.getName().getLength();
		var targets = withSource(project, documents, URI.create(docId.getUri()), cu -> {
			ASTNode name = NodeFinder.perform(cu, offset, length);
			if (name != null && name.getParent() instanceof MethodDeclaration method) {
				return collectMethods(method.resolveBinding());
			}
			return null;
		});
		return targets == null ? initial.methods() : targets.methods();
	}

	// The editor already holds the cache's read lock. Parse a snapshot without waiting on a
	// second cache request, taking unsaved edits and the project's source folders into account.
	private static <T> T withSource(IJavaProject project, DocumentContentProvider documents, URI uri,
			Function<CompilationUnit, T> action) {
		try {
			var parser = SpringIndexerJavaParserUtils.createParser(project, new AnnotationHierarchies(), true);
			try {
				String path = uri.getPath();
				parser.setUnitName(path.substring(path.lastIndexOf('/') + 1));
				parser.setSource(documents.fetchContent(uri).toCharArray());
				return action.apply((CompilationUnit) parser.createAST(null));
			} finally {
				parser.cleanup();
			}
		} catch (Exception e) {
			log.debug("Could not resolve lifecycle methods in {}", uri, e);
			return null;
		}
	}

	private static Candidates collectMethods(IMethodBinding factory) {
		if (factory == null || factory.getReturnType().isPrimitive() || factory.getReturnType().isArray()) {
			return new Candidates(List.of(), false);
		}
		// Visit class declarations before interfaces and keep the most specific no-arg method.
		Map<String, IMethodBinding> methods = new TreeMap<>();
		var pending = new ArrayDeque<ITypeBinding>();
		var visited = new HashSet<String>();
		boolean incomplete = false;
		pending.add(factory.getReturnType().getErasure());
		while (!pending.isEmpty()) {
			ITypeBinding type = pending.removeFirst();
			if (type.isRecovered()) {
				incomplete = true;
				continue;
			}
			if (!visited.add(type.getKey()) || "java.lang.Object".equals(type.getQualifiedName())) {
				continue;
			}
			for (IMethodBinding method : type.getDeclaredMethods()) {
				if (isLifecycleMethod(method)) {
					methods.merge(method.getName(), method, (first, next) -> next.overrides(first) ? next : first);
				}
			}
			if (type.getSuperclass() != null) {
				pending.addFirst(type.getSuperclass());
			}
			Collections.addAll(pending, type.getInterfaces());
		}
		List<MethodTarget> targets = methods.values().stream().map(IMethodBinding::getMethodDeclaration)
				.map(method -> new MethodTarget(method.getName(), method.getDeclaringClass().getBinaryName(), method.getKey()))
				.toList();
		return new Candidates(targets, incomplete);
	}

	private static boolean isLifecycleMethod(IMethodBinding method) {
		int modifiers = method.getModifiers();
		return !method.isConstructor() && !method.isSynthetic() && !Modifier.isStatic(modifiers)
				&& !(method.getDeclaringClass().isInterface() && Modifier.isPrivate(modifiers))
				&& method.getParameterTypes().length == 0 && "void".equals(method.getReturnType().getName());
	}

	@Override
	public List<LocationLink> getLocationLinks(CancelChecker cancelToken, IJavaProject project, TextDocumentIdentifier docId,
			CompilationUnit cu, ASTNode node, int offset) {
		return ASTUtils.resolveAnnotationAttributeAt(node)
				.filter(attr -> Annotations.BEAN.equals(attr.annotationType()))
				.filter(attr -> INIT_METHOD.equals(attr.attributeName()) || DESTROY_METHOD.equals(attr.attributeName()))
				.filter(attr -> attr.value() != null && !attr.value().isBlank())
				.flatMap(attr -> methods(project, attr.annotation(), docId, documents).stream()
						.filter(method -> method.name().equals(attr.value())).findFirst())
				.map(method -> definition(project, docId, cu, method))
				.map(List::of)
				.orElseGet(List::of);
	}

	private LocationLink definition(IJavaProject project, TextDocumentIdentifier docId, CompilationUnit cu, MethodTarget method) {
		String key = method.key();
		LocationLink local = declaration(cu, docId.getUri(), key);
		if (local != null) {
			return local;
		}

		String binaryName = method.owner();
		if (binaryName == null) {
			return null;
		}
		// Prefer the current source declaration over a location from a previous build.
		var source = SourceLinks.sourceFromSourceFolder(binaryName, project.getClasspath());
		if (source.isPresent()) {
			var uri = source.get().toUri();
			return withSource(project, documents, uri, target -> declaration(target, uri.toASCIIString(), key));
		}

		IType type = project.getIndex().findType(binaryName);
		IMethod indexed = type == null ? null : type.getMethod(method.name(), Stream.empty());
		Location location = indexed == null ? null : locations.findLocation(project, indexed);
		if (location == null || location.getUri() == null || location.getRange() == null) {
			return null;
		}
		return new LocationLink(location.getUri(), location.getRange(), location.getRange());
	}

	private static LocationLink declaration(CompilationUnit cu, String uri, String key) {
		if (cu == null || !(cu.findDeclaringNode(key) instanceof MethodDeclaration method)) {
			return null;
		}
		SimpleName name = method.getName();
		int start = name.getStartPosition();
		int end = start + name.getLength();
		Range range = new Range(new Position(cu.getLineNumber(start) - 1, cu.getColumnNumber(start)),
				new Position(cu.getLineNumber(end) - 1, cu.getColumnNumber(end)));
		return new LocationLink(uri, range, range);
	}
}
