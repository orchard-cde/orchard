package dev.orchard.trellis;

import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the constructor-injection convention: no field injection outside the excluded types.
 * Annotations are matched by fully qualified name, resolved through each file's imports, so an
 * unrelated annotation with the same simple name does not count. Composed annotations do not count.
 */
class ConstructorInjectionRuleTest {

    private static final Set<String> INJECTION = Set.of(
            "org.springframework.beans.factory.annotation.Autowired",
            "jakarta.inject.Inject",
            "jakarta.annotation.Resource");

    private static final Set<String> EXCLUDED = Set.of(
            "org.springframework.stereotype.Controller",
            "org.springframework.web.bind.annotation.RestController",
            "org.springframework.boot.context.properties.ConfigurationProperties",
            "org.springframework.context.annotation.Configuration",
            "org.springframework.boot.autoconfigure.SpringBootApplication",
            "org.springframework.boot.test.context.SpringBootTest");

    /** Types whose own fields keep field injection; enclosing and nested types are not covered. */
    private static final Set<String> ALLOWLIST = Set.of(
            // This abstract nested class holds an @Autowired MockMvc, and its only subclasses are
            // excluded @SpringBootTest classes, which cannot pass it through a constructor.
            "dev.orchard.fence.security.OrchardUiClientTest.Base");

    private static final List<String> SOURCE_SETS = List.of("main", "test", "integrationTest");

    static {
        StaticJavaParser.getParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_25);
    }

    static List<String> violationsIn(String fileName, String source) {
        CompilationUnit unit;
        try {
            unit = StaticJavaParser.parse(source);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Cannot parse " + fileName, e);
        }
        List<String> violations = new ArrayList<>();
        for (FieldDeclaration field : unit.findAll(FieldDeclaration.class)) {
            if (field.getAnnotations().stream().noneMatch(a -> resolvesToOneOf(unit, a, INJECTION))) {
                continue;
            }
            List<TypeDeclaration<?>> chain = enclosingTypes(field);
            boolean excluded = chain.stream().anyMatch(type ->
                    type.getAnnotations().stream().anyMatch(a -> resolvesToOneOf(unit, a, EXCLUDED)));
            boolean allowlisted = field.getParentNode()
                    .filter(parent -> parent instanceof TypeDeclaration<?> type
                            && type.getFullyQualifiedName().filter(ALLOWLIST::contains).isPresent())
                    .isPresent();
            if (excluded || allowlisted) {
                continue;
            }
            String owner = String.join(".", chain.stream().map(TypeDeclaration::getNameAsString).toList());
            field.getVariables().forEach(v -> violations.add(owner + "." + v.getNameAsString()));
        }
        return violations;
    }

    /** Scans every module under {@code repoRoot}; each violation is prefixed with its file. */
    static List<String> violationsUnder(Path repoRoot) {
        List<Path> sources = javaSources(repoRoot);
        if (sources.isEmpty()) {
            throw new IllegalStateException("No Java sources under " + repoRoot.toAbsolutePath());
        }
        List<String> violations = new ArrayList<>();
        for (Path file : sources) {
            String name = repoRoot.relativize(file).toString();
            try {
                violationsIn(name, Files.readString(file))
                        .forEach(violation -> violations.add(name + ": " + violation));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return violations;
    }

    private static List<Path> javaSources(Path repoRoot) {
        try (Stream<Path> modules = Files.list(repoRoot)) {
            List<Path> roots = modules
                    .filter(module -> !module.getFileName().toString().equals("build"))
                    .flatMap(module -> SOURCE_SETS.stream()
                            .map(set -> module.resolve("src").resolve(set).resolve("java")))
                    .filter(Files::isDirectory)
                    .toList();
            List<Path> files = new ArrayList<>();
            for (Path root : roots) {
                try (Stream<Path> walk = Files.walk(root)) {
                    walk.filter(file -> file.toString().endsWith(".java")).forEach(files::add);
                }
            }
            return files.stream().sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Named types around {@code node}, outermost first. */
    private static List<TypeDeclaration<?>> enclosingTypes(Node node) {
        List<TypeDeclaration<?>> chain = new ArrayList<>();
        for (Optional<Node> parent = node.getParentNode(); parent.isPresent(); parent = parent.get().getParentNode()) {
            if (parent.get() instanceof TypeDeclaration<?> type) {
                chain.addFirst(type);
            }
        }
        return chain;
    }

    /** Fully qualified use first, then single-type imports, then on-demand imports. */
    private static boolean resolvesToOneOf(CompilationUnit unit, AnnotationExpr annotation, Set<String> names) {
        String written = annotation.getNameAsString();
        if (written.contains(".")) {
            return names.contains(written);
        }
        List<ImportDeclaration> imports = unit.getImports().stream().filter(i -> !i.isStatic()).toList();
        Optional<String> single = imports.stream()
                .filter(i -> !i.isAsterisk() && i.getName().getIdentifier().equals(written))
                .map(ImportDeclaration::getNameAsString)
                .findFirst();
        if (single.isPresent()) {
            return names.contains(single.get());
        }
        return imports.stream()
                .filter(ImportDeclaration::isAsterisk)
                .anyMatch(i -> names.contains(i.getNameAsString() + "." + written));
    }

    @Test
    void fieldInjectionInComponentIsFlagged() {
        assertThat(violationsIn("Sample.java", """
                import org.springframework.beans.factory.annotation.Autowired;
                import org.springframework.stereotype.Component;
                @Component class A {
                    @Autowired private B b;
                }
                """)).containsExactly("A.b");
    }

    @Test
    void injectAndResourceAreFlagged() {
        assertThat(violationsIn("Sample.java", """
                import org.springframework.stereotype.Service;
                import jakarta.inject.Inject;
                import jakarta.annotation.Resource;
                @Service class A {
                    @Inject B b;
                    @Resource C c;
                }
                """)).containsExactly("A.b", "A.c");
    }

    @Test
    void constructorInjectionIsIgnored() {
        assertThat(violationsIn("Sample.java", """
                import org.springframework.beans.factory.annotation.Autowired;
                import org.springframework.stereotype.Component;
                @Component class A {
                    private final B b;
                    @Autowired A(B b) { this.b = b; }
                }
                """)).isEmpty();
    }

    @Test
    void springBootTestFieldIsIgnored() {
        assertThat(violationsIn("Sample.java", """
                import org.springframework.beans.factory.annotation.Autowired;
                import org.springframework.boot.test.context.SpringBootTest;
                @SpringBootTest class T {
                    @Autowired private B b;
                }
                """)).isEmpty();
    }

    @Test
    void nestedInsideSpringBootTestIsIgnored() {
        assertThat(violationsIn("Sample.java", """
                import org.springframework.beans.factory.annotation.Autowired;
                import org.springframework.boot.test.context.SpringBootTest;
                import org.junit.jupiter.api.Nested;
                @SpringBootTest class T {
                    @Nested class N {
                        @Autowired B b;
                    }
                }
                """)).isEmpty();
    }

    @Test
    void nestedFieldInNonExcludedOuterIsFlagged() {
        assertThat(violationsIn("Sample.java", """
                import org.springframework.beans.factory.annotation.Autowired;
                import org.junit.jupiter.api.Nested;
                class T {
                    @Nested class N {
                        @Autowired B b;
                    }
                }
                """)).containsExactly("T.N.b");
    }

    @Test
    void unrelatedResourceAnnotationIsIgnored() {
        assertThat(violationsIn("Sample.java", """
                import com.example.Resource;
                class A {
                    @Resource B b;
                }
                """)).isEmpty();
    }

    @Test
    void allowlistedBaseIsIgnored() {
        assertThat(violationsIn("Sample.java", """
                package dev.orchard.fence.security;
                import org.springframework.beans.factory.annotation.Autowired;
                import org.springframework.test.web.servlet.MockMvc;
                class OrchardUiClientTest {
                    abstract static class Base {
                        @Autowired MockMvc mockMvc;
                    }
                }
                """)).isEmpty();
    }

    @Test
    void fieldOutsideAllowlistedBaseIsFlagged() {
        assertThat(violationsIn("Sample.java", """
                package dev.orchard.fence.security;
                import org.springframework.beans.factory.annotation.Autowired;
                import org.springframework.test.web.servlet.MockMvc;
                class OrchardUiClientTest {
                    @Autowired MockMvc mockMvc;
                    abstract static class Base { }
                }
                """)).containsExactly("OrchardUiClientTest.mockMvc");
    }

    @Test
    void positiveControlWithoutImportsIsNotMatched() {
        assertThat(violationsIn("Sample.java", """
                class A {
                    @Autowired private B b;
                }
                """)).isEmpty();
    }

    @Test
    void noInjectionOutsideExclusions() {
        // Gradle runs tests from the module directory, so ".." is the repository root.
        assertThat(violationsUnder(Path.of(".."))).isEmpty();
    }
}
