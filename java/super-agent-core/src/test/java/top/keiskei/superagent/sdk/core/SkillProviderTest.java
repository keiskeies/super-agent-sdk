package top.keiskei.superagent.sdk.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SkillProviderTest {
    private static final int ONE_MIB = 1024 * 1024;

    @TempDir
    Path directory;

    @Test
    void listsMetadataAndLoadsFrontmatterBodyOnDemandWithoutExecutingScripts() throws Exception {
        Path root = Files.createDirectories(directory.resolve("api-testing"));
        Files.createDirectories(root.resolve("references"));
        Files.createDirectories(root.resolve("scripts"));
        Files.writeString(root.resolve("references/check.md"), "# Checklist\n");
        Files.writeString(root.resolve("scripts/check.cmd"), "@echo off > executed.txt\n");
        String body = "# API testing\n\nRead [the checklist](references/check.md) and `scripts/check.cmd`.\n";
        Path skill = write(root.resolve("SKILL.md"), """
                ---
                name: api-testing
                description: Design positive, negative, and boundary API tests.
                allowed-tools:
                  - power:read
                  - power:write
                ---

                """ + body);
        SdkConfig.SkillConfig config = config(skill.toUri().toString());
        config.setAllowedTools(List.of("power:*"));

        try (SkillProvider provider = new SkillProvider(getClass().getClassLoader(), Map.of("configured", config))) {
            List<SkillDefinition> definitions = provider.listEnabled();
            assertThat(definitions).hasSize(1);
            SkillDefinition definition = definitions.get(0);
            assertThat(definition.name()).isEqualTo("api-testing");
            assertThat(definition.description()).isEqualTo("Design positive, negative, and boundary API tests.");
            assertThat(definition.summary()).isEqualTo(definition.description());
            assertThat(definition.path()).isEqualTo(skill.toRealPath().toUri().toString());
            assertThat(definition.allowedTools()).containsExactly("power:read", "power:write");
            assertThat(definition.contentHash()).matches("sha256:[0-9a-f]{64}");
            assertThat(root.resolve("executed.txt")).doesNotExist();

            LoadedSkill loaded = provider.load("api-testing").orElseThrow();
            assertThat(loaded.definition()).isEqualTo(definition);
            assertThat(loaded.body()).isEqualTo("\n" + body);
            assertThat(loaded.body()).doesNotContain("allowed-tools", "name: api-testing");
            assertThat(loaded.references()).isEmpty();
            assertThat(loaded.referencePaths()).containsExactly("references/check.md");
            SkillReference reference = provider.loadReference("api-testing", "references/check.md").orElseThrow();
            assertThat(reference.path()).isEqualTo("references/check.md");
            assertThat(reference.content()).isEqualTo("# Checklist\n");
            assertThat(reference.contentHash()).matches("sha256:[0-9a-f]{64}");
            assertThat(root.resolve("executed.txt")).doesNotExist();
        }
    }

    @Test
    void supportsBodyOnlyFilesUsingConfigNameAndFirstHeading() throws Exception {
        Path skill = write(directory.resolve("SKILL.md"), """
                # Body-only skill

                Use this method when no frontmatter is present.
                """);

        try (SkillProvider provider = provider(Map.of("body-only", config("file:" + skill)))) {
            SkillDefinition definition = provider.listEnabled().get(0);
            assertThat(definition.name()).isEqualTo("body-only");
            assertThat(definition.description()).isEqualTo("Body-only skill");
            assertThat(definition.summary()).isEqualTo("Body-only skill");
            assertThat(provider.load("body-only").orElseThrow().body()).contains("Use this method");
        }
    }

    @Test
    void startupParsesFrontmatterWithoutDecodingTheBody() throws Exception {
        byte[] frontmatter = """
                ---
                name: metadata-only
                description: Metadata is available before the body is loaded.
                ---
                # Body
                """.getBytes(StandardCharsets.UTF_8);
        byte[] document = new byte[frontmatter.length + 2];
        System.arraycopy(frontmatter, 0, document, 0, frontmatter.length);
        document[frontmatter.length] = (byte) 0xC3;
        document[frontmatter.length + 1] = (byte) 0x28;
        Path skill = directory.resolve("SKILL.md");
        Files.write(skill, document);

        try (SkillProvider provider = provider(Map.of("metadata", config("file:" + skill)))) {
            assertThat(provider.listEnabled()).singleElement().satisfies(definition -> {
                assertThat(definition.name()).isEqualTo("metadata-only");
                assertThat(definition.description()).isEqualTo("Metadata is available before the body is loaded.");
            });
            assertThat(provider.loadingStatus()).containsEntry("metadata", "loaded");
            SuperAgentException error = failure(() -> provider.load("metadata"));
            assertThat(error).isNotNull();
            assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
            assertThat(error.getMessage()).isEqualTo("Skill file must be UTF-8");
        }
    }

    @Test
    void ignoresDisabledSkillsAndDoesNotResolveTheirSources() {
        SdkConfig.SkillConfig disabled = config("https://example.test/SKILL.md");
        disabled.setEnabled(false);

        try (SkillProvider provider = provider(Map.of("disabled", disabled))) {
            assertThat(provider.listEnabled()).isEmpty();
            assertThat(provider.load("disabled")).isEmpty();
            assertThat(provider.loadingStatus()).containsEntry("disabled", "disabled");
        }
    }

    @ParameterizedTest
    @MethodSource("malformedDocuments")
    void rejectsMalformedFrontmatterWithDeterministicErrors(String document) throws Exception {
        Path skill = write(directory.resolve("SKILL.md"), document);
        SkillProvider provider = provider(Map.of("broken", config("file:" + skill)));

        SuperAgentException error = failure(provider::listEnabled);
        assertThat(error).isNotNull();
        assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        assertThat(error.getMessage()).isNotBlank().doesNotContain(directory.toString(), "broken", "power:read");
        assertThat(provider.loadingStatus()).containsEntry("broken", "failed:CONFIG_SCHEMA_INVALID");
        assertThat(provider.loadingStatus().toString()).doesNotContain(directory.toString(), "power:read");
    }

    static Stream<String> malformedDocuments() {
        return Stream.of(
                "---\nname: [\ndescription: broken\n---\n# Body\n",
                "---\n- name: not-a-map\n- description: broken\n---\n# Body\n",
                "---\nname: first\nname: second\ndescription: broken\n---\n# Body\n",
                "---\nname: missing-description\n---\n# Heading cannot replace frontmatter metadata\n",
                "---\nname: bad-tools\ndescription: broken\nallowed-tools: power:read\n---\n# Body\n",
                "---\nname: bad-tools\ndescription: broken\nallowed-tools: [power:read, 7]\n---\n# Body\n",
                "---\nname: bad-tools\ndescription: broken\nallowed-tools: [power:read, power:read]\n---\n# Body\n",
                "---\nname: bad-tag\ndescription: !custom broken\n---\n# Body\n",
                "---\nname: unterminated\ndescription: broken\n# Body\n"
        );
    }

    @Test
    void rejectsFilesLargerThanOneMib() throws Exception {
        byte[] bytes = new byte[ONE_MIB + 1];
        Arrays.fill(bytes, (byte) 'a');
        Path skill = directory.resolve("SKILL.md");
        Files.write(skill, bytes);

        try (SkillProvider provider = provider(Map.of("large", config("file:" + skill)))) {
            SuperAgentException error = failure(provider::listEnabled);
            assertThat(error).isNotNull();
            assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
            assertThat(error.getMessage()).isEqualTo("Skill file exceeds 1 MiB");
        }
    }

    @Test
    void loadsSkillsFromClasspathResources() throws Exception {
        Path classpath = Files.createDirectories(directory.resolve("classpath"));
        write(classpath.resolve("skills/demo/SKILL.md"), """
                ---
                name: classpath-demo
                description: Loaded from a classpath resource.
                ---
                # Classpath body

                [Checklist](references/check.md)
                """);
        write(classpath.resolve("skills/demo/references/check.md"), "# Classpath checklist\n");
        URL url = classpath.toUri().toURL();

        try (URLClassLoader classLoader = new URLClassLoader(new URL[]{url}, null);
             SkillProvider provider = new SkillProvider(classLoader,
                     Map.of("demo", config("classpath:skills/demo/SKILL.md")))) {
            SkillDefinition definition = provider.listEnabled().get(0);
            assertThat(definition.name()).isEqualTo("classpath-demo");
            assertThat(definition.path()).isEqualTo("classpath:skills/demo/SKILL.md");
            LoadedSkill loaded = provider.load("classpath-demo").orElseThrow();
            assertThat(loaded.body()).contains("# Classpath body");
            assertThat(loaded.references()).isEmpty();
            assertThat(loaded.referencePaths()).containsExactly("references/check.md");
            assertThat(provider.loadReference("classpath-demo", "references/check.md").orElseThrow().content())
                    .isEqualTo("# Classpath checklist\n");
        }
    }

    @Test
    void rejectsEncodedClasspathTraversalBeforeResourceResolution() {
        ClassLoader classLoader = new ClassLoader(null) {
            @Override
            public URL getResource(String name) {
                throw new AssertionError("Encoded traversal must be rejected before lookup");
            }
        };

        try (SkillProvider provider = new SkillProvider(classLoader,
                Map.of("encoded", config("classpath:skills/%2e%2e/outside/SKILL.md")))) {
            SuperAgentException error = failure(provider::listEnabled);
            assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
            assertThat(error.getMessage()).isEqualTo("Skill configuration is invalid");
        }
    }

    @Test
    void sanitizesClassLoaderLookupFailures() {
        ClassLoader classLoader = new ClassLoader(null) {
            @Override
            public URL getResource(String name) {
                throw new IllegalStateException("sensitive-resource-name");
            }
        };

        try (SkillProvider provider = new SkillProvider(classLoader,
                Map.of("broken", config("classpath:skills/demo/SKILL.md")))) {
            SuperAgentException error = failure(provider::listEnabled);
            assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
            assertThat(error.getMessage()).isEqualTo("Skill configuration is invalid");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[escape](../outside.md)",
            "`../outside.md`",
            "[escape](..%2Foutside.md)",
            "[escape](C:/outside.md)",
            "[escape](/etc/passwd)",
            "[escape](file:outside.md)",
            "`file:outside.md`",
            "`C:/outside.md`",
            "`C:outside.md`",
            "`%2e%2e%2fsecret`",
            "`%252e%252e%252fsecret`",
            "`..`",
            "[escape][ref]\n\n[ref]: ../outside.md",
            "[escape][ref]\n\n[ref]:\n  ../outside.md"
    })
    void listsUnsafeBodiesButRejectsEscapingReferencesWhenLoaded(String reference) throws Exception {
        Path skill = write(directory.resolve("SKILL.md"), "# Traversal\n\n" + reference + "\n");

        try (SkillProvider provider = provider(Map.of("traversal", config("file:" + skill)))) {
            assertThat(provider.listEnabled()).hasSize(1);
            SuperAgentException error = failure(() -> provider.load("traversal"));
            assertThat(error).isNotNull();
            assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
            assertThat(error.getMessage()).doesNotContain("outside.md", directory.toString());
        }
    }

    @Test
    void acceptsReferencesThatNormalizeInsideTheSkillRoot() throws Exception {
        Files.createDirectories(directory.resolve("references"));
        Files.writeString(directory.resolve("references/check.md"), "# Safe\n");
        Path skill = write(directory.resolve("SKILL.md"), """
                # Safe references

                [Checklist](references/../references/check.md#heading)
                `references/check.md`
                """);

        try (SkillProvider provider = provider(Map.of("safe", config("file:" + skill)))) {
            LoadedSkill loaded = provider.load("safe").orElseThrow();
            assertThat(loaded.references()).isEmpty();
            assertThat(loaded.referencePaths()).singleElement().satisfies(path ->
                assertThat(path).isEqualTo("references/check.md"));
        }
    }

    @Test
    void rejectsSymlinkReferenceEscapesWhenSupported() throws Exception {
        Path root = Files.createDirectories(directory.resolve("root"));
        Path outside = Files.createDirectories(directory.resolve("outside"));
        Files.writeString(outside.resolve("secret.md"), "secret");
        Path skill = write(root.resolve("SKILL.md"), "# Symlink\n\n[secret](linked/secret.md)\n");
        assumeSymlinkSupported();
        Files.createSymbolicLink(root.resolve("linked"), outside);

        try (SkillProvider provider = provider(Map.of("symlink", config("file:" + skill)))) {
            assertThat(provider.listEnabled()).hasSize(1);
            SuperAgentException error = failure(() -> provider.load("symlink"));
            assertThat(error).isNotNull();
            assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
            assertThat(error.getMessage()).doesNotContain(outside.toString());
        }
    }

    @Test
    void rejectsDotDotTraversalAfterSymlinkResolutionWhenSupported() throws Exception {
        Path root = Files.createDirectories(directory.resolve("root"));
        Path outside = Files.createDirectories(directory.resolve("outside"));
        Path outsideChild = Files.createDirectories(outside.resolve("child"));
        Files.writeString(outside.resolve("secret.md"), "secret");
        Path skill = write(root.resolve("SKILL.md"), "# Symlink traversal\n\n[secret](linked/../secret.md)\n");
        assumeSymlinkSupported();
        Files.createSymbolicLink(root.resolve("linked"), outsideChild);

        try (SkillProvider provider = provider(Map.of("symlink", config("file:" + skill)))) {
            assertThat(provider.listEnabled()).hasSize(1);
            SuperAgentException error = failure(() -> provider.load("symlink"));
            assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
            assertThat(error.getMessage()).doesNotContain(outside.toString());
        }
    }

    @Test
    void rejectsSkillFileSymlinkEscapesWhenSupported() throws Exception {
        Path root = Files.createDirectories(directory.resolve("root"));
        Path outside = Files.createDirectories(directory.resolve("outside"));
        write(outside.resolve("SKILL.md"), "# Outside\n");
        assumeSymlinkSupported();
        Files.createSymbolicLink(root.resolve("SKILL.md"), outside.resolve("SKILL.md"));

        try (SkillProvider provider = provider(Map.of("symlink", config("file:" + root.resolve("SKILL.md"))))) {
            SuperAgentException error = failure(provider::listEnabled);
            assertThat(error).isNotNull();
            assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        }
    }

    @Test
    void rejectsTraversalFromClasspathJarRoots() throws Exception {
        Path jarPath = directory.resolve("skills.jar");
        try (var output = new java.util.jar.JarOutputStream(Files.newOutputStream(jarPath))) {
            output.putNextEntry(new java.util.jar.JarEntry("skills/demo/SKILL.md"));
            output.write("# Jar skill\n\n[escape](../outside.md)\n".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
            output.putNextEntry(new java.util.jar.JarEntry("outside.md"));
            output.write("outside".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }

        try (URLClassLoader classLoader = new URLClassLoader(new URL[]{jarPath.toUri().toURL()}, null);
             SkillProvider provider = new SkillProvider(classLoader,
                     Map.of("jar", config("classpath:skills/demo/SKILL.md")))) {
            assertThat(provider.listEnabled()).hasSize(1);
            SuperAgentException error = failure(() -> provider.load("jar"));
            assertThat(error).isNotNull();
            assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        }
    }

    @Test
    void loadsBoundedTextReferencesOnlyWhenRequestedAndSkipsExecutableResources() throws Exception {
        Files.createDirectories(directory.resolve("references"));
        Files.writeString(directory.resolve("references/check.md"), "# Checklist\n");
        Files.writeString(directory.resolve("references/data.json"), "{\"ok\":true}\n");
        write(directory.resolve("scripts/check.py"), "raise SystemExit(1)\n");
        Path skill = write(directory.resolve("SKILL.md"), """
                # References

                [Checklist](references/check.md)
                [Data](references/data.json)
                [Missing](references/missing.md)
                [Script](scripts/check.py)
                """);

        try (SkillProvider provider = provider(Map.of("bounded", config("file:" + skill)))) {
            LoadedSkill loaded = provider.load("bounded").orElseThrow();
            assertThat(loaded.references()).isEmpty();
            assertThat(loaded.referencePaths()).containsExactly("references/check.md", "references/data.json",
                    "references/missing.md");
            assertThat(provider.loadReference("bounded", "references/check.md").orElseThrow().content())
                    .isEqualTo("# Checklist\n");
            assertThat(provider.loadReference("bounded", "references/data.json").orElseThrow().content())
                    .isEqualTo("{\"ok\":true}\n");
            assertThat(provider.loadReference("bounded", "references/missing.md")).isEmpty();
            assertThat(provider.loadReference("bounded", "scripts/check.py")).isEmpty();
        }
    }

    @Test
    void rejectsOversizedOrInvalidUtf8References() throws Exception {
        Files.createDirectories(directory.resolve("references"));
        Files.write(directory.resolve("references/large.md"), new byte[256 * 1024 + 1]);
        Files.write(directory.resolve("references/binary.md"), new byte[]{(byte) 0xC3, (byte) 0x28});
        Path skill = write(directory.resolve("SKILL.md"), "# References\n\n[Large](references/large.md)\n");

        try (SkillProvider provider = provider(Map.of("large-reference", config("file:" + skill)))) {
            assertThat(provider.load("large-reference").orElseThrow().referencePaths())
                    .containsExactly("references/large.md");
            SuperAgentException error = failure(() -> provider.loadReference("large-reference", "references/large.md"));
            assertThat(error.getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
            assertThat(error.getMessage()).isEqualTo("Skill reference exceeds 256 KiB");
        }

        Path binarySkill = write(directory.resolve("binary/SKILL.md"),
            "# References\n\n[Binary](references/binary.md)\n");
        Files.createDirectories(directory.resolve("binary/references"));
        Files.write(directory.resolve("binary/references/binary.md"), new byte[]{(byte) 0xC3, (byte) 0x28});
        try (SkillProvider provider = provider(Map.of("binary-reference", config("file:" + binarySkill)))) {
            assertThat(provider.load("binary-reference")).isPresent();
            SuperAgentException error = failure(() -> provider.loadReference("binary-reference", "references/binary.md"));
            assertThat(error.getMessage()).isEqualTo("Skill reference must be UTF-8");
        }
    }

    @Test
    void rejectsExcessiveReferenceCountsWhenSkillIsSelected() throws Exception {
        StringBuilder body = new StringBuilder("# References\n");
        for (int index = 0; index < 33; index++) {
            body.append("\n[Reference](references/").append(index).append(".md)\n");
        }
        Path skill = write(directory.resolve("SKILL.md"), body.toString());
        try (SkillProvider provider = provider(Map.of("many", config("file:" + skill)))) {
            assertThat(provider.listEnabled()).hasSize(1);
            SuperAgentException error = failure(() -> provider.load("many"));
            assertThat(error.getMessage()).isEqualTo("Skill has too many references");
        }
    }

    @Test
    void loadsReferencesFromClasspathJars() throws Exception {
        Path jarPath = directory.resolve("references.jar");
        try (var output = new java.util.jar.JarOutputStream(Files.newOutputStream(jarPath))) {
            output.putNextEntry(new java.util.jar.JarEntry("skills/demo/SKILL.md"));
            output.write("# Jar skill\n\n[Checklist](references/check.md)\n".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
            output.putNextEntry(new java.util.jar.JarEntry("skills/demo/references/check.md"));
            output.write("# Jar checklist\n".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }

        try (URLClassLoader classLoader = new URLClassLoader(new URL[]{jarPath.toUri().toURL()}, null);
             SkillProvider provider = new SkillProvider(classLoader,
                     Map.of("jar", config("classpath:skills/demo/SKILL.md")))) {
            LoadedSkill loaded = provider.load("jar").orElseThrow();
            assertThat(loaded.references()).isEmpty();
            assertThat(loaded.referencePaths()).containsExactly("references/check.md");
            assertThat(provider.loadReference("jar", "references/check.md").orElseThrow().content())
                    .isEqualTo("# Jar checklist\n");
        }
    }

    @Test
    void reportsUnknownAndInvalidNamesWithToolErrors() throws Exception {
        Path skill = write(directory.resolve("SKILL.md"), "# Known\n");
        try (SkillProvider provider = provider(Map.of("known", config("file:" + skill)))) {
            assertThat(provider.load("unknown")).isEmpty();
            SuperAgentException error = failure(() -> provider.load(" "));
            assertThat(error).isNotNull();
            assertThat(error.getCode()).isEqualTo(ErrorCode.TOOL_ARGUMENT_INVALID);
        }
    }

    private static SuperAgentException failure(ThrowingCallable action) {
        Throwable error = catchThrowable(action);
        assertThat(error).isInstanceOf(SuperAgentException.class);
        return (SuperAgentException) error;
    }

    private SkillProvider provider(Map<String, SdkConfig.SkillConfig> configs) {
        return new SkillProvider(getClass().getClassLoader(), configs);
    }

    private static SdkConfig.SkillConfig config(String path) {
        SdkConfig.SkillConfig config = new SdkConfig.SkillConfig();
        config.setPath(path);
        return config;
    }

    private Path write(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
        return path;
    }

    private void assumeSymlinkSupported() {
        Path probe = directory.resolve("link-probe");
        try {
            Files.createSymbolicLink(probe, directory);
            Files.delete(probe);
        } catch (IOException | UnsupportedOperationException | SecurityException error) {
            assumeTrue(false, "Symbolic links are not supported: " + error.getClass().getSimpleName());
        }
    }
}
