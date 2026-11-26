package top.keiskei.superagent.sdk.core;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class McpRegistrySupport {
    private static final int MAX_PACKAGE_ENTRIES = 100_000;
    private static final long MAX_PACKAGE_BYTES = 1_073_741_824L;
    private static final Set<String> EXECUTION_ENVIRONMENT = Set.of(
            "PATH", "PATHEXT", "COMSPEC", "SHELL", "BASH_ENV", "ENV", "CLASSPATH",
            "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "NODE_OPTIONS", "NODE_PATH",
            "PYTHONPATH", "PYTHONHOME", "PERL5OPT", "RUBYOPT", "LD_PRELOAD",
            "LD_LIBRARY_PATH", "DYLD_INSERT_LIBRARIES", "DYLD_LIBRARY_PATH");

    private McpRegistrySupport() { }

    static <T> T require(T value, String field) {
        if (value == null) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, field + " is required");
        }
        return value;
    }

    static URI httpUri(String value) {
        if (value == null || value.isBlank()) throw invalid("MCP HTTP URL is required");
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || !List.of("http", "https").contains(scheme)) {
                throw invalid("MCP HTTP URL must be an absolute HTTP(S) URL without credentials or fragments");
            }
            return uri;
        } catch (SuperAgentException error) {
            throw error;
        } catch (RuntimeException error) {
            throw invalid("MCP HTTP URL is invalid");
        }
    }

    static String transport(SdkConfig.McpConfig config) {
        String transport = config.getTransport() == null ? "" : config.getTransport().trim().toLowerCase(Locale.ROOT);
        if (!List.of("stdio", "streamable-http", "http", "in-process").contains(transport)) {
            if (List.of("sse", "websocket").contains(transport)) {
                throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY,
                        "This standalone MCP client supports stdio, Streamable HTTP, and in-process transports");
            }
            throw invalid("MCP transport is invalid");
        }
        return transport;
    }

    static void validateStdio(SdkConfig.McpConfig config) {
        validateStdioInputs(config);
        validateTrustedExecutable(config);
        validatePackage(config);
        validateRoots(config);
    }

    static McpProcessSandbox.Launch stdioLaunch(String serverId, SdkConfig.McpConfig config,
                                                 SdkConfig.NetworkConfig network) {
        validateStdio(config);
        Path workingDirectory = workingDirectory(config);
        Path executable = executable(config, workingDirectory);
        Set<Path> readable = new LinkedHashSet<>(roots(config.getReadablePaths(), "readable-paths"));
        Set<Path> writable = new LinkedHashSet<>(roots(config.getWritablePaths(), "writable-paths"));
        readable.add(workingDirectory);
        readable.add(executable.getParent());
        Path packagePath = "package".equals(config.getSource() == null ? "" : config.getSource().trim())
                ? packagePath(config) : null;
        if (packagePath != null) readable.add(packagePath);
        if (!readable.containsAll(writable)) throw invalid("MCP stdio writable paths must also be readable");
        return new McpProcessSandbox.Launch(serverId, executable, workingDirectory,
                List.copyOf(config.getArgs()), Map.copyOf(config.getEnv()), List.copyOf(readable), List.copyOf(writable),
                network, config.getTrust(), config.getSource(), config.getPackageName(), config.getPackageVersion(),
                config.getPackageDigest(), packagePath, config.getExecutableSha256().trim().toLowerCase(Locale.ROOT));
    }

    static void verifyLaunch(McpProcessSandbox.Launch launch) {
        verifyExecutable(launch.executable(), launch.executableSha256());
        try {
            if (launch.packagePath() != null) {
                verifyPackage(canonicalNoLinks(launch.packagePath(), "MCP package path"), launch.packageDigest());
            }
            for (Path root : launch.readableRoots()) canonicalNoLinks(root, "MCP stdio readable path");
            for (Path root : launch.writableRoots()) canonicalNoLinks(root, "MCP stdio writable path");
            canonicalNoLinks(launch.workingDirectory(), "MCP stdio working directory");
        } catch (SuperAgentException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw invalid("MCP stdio launch path is no longer available");
        }
    }

    private static void validateStdioInputs(SdkConfig.McpConfig config) {
        String command = config.getCommand();
        if (command == null || command.isBlank() || command.indexOf('\0') >= 0
                || command.indexOf('\r') >= 0 || command.indexOf('\n') >= 0) {
            throw invalid("MCP stdio command is invalid");
        }
        List<String> args = config.getArgs() == null ? List.of() : config.getArgs();
        for (String argument : args) {
            if (argument == null || argument.indexOf('\0') >= 0) throw invalid("MCP stdio argument is invalid");
        }
        Map<String, String> env = config.getEnv() == null ? Map.of() : config.getEnv();
        for (Map.Entry<String, String> entry : env.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().toUpperCase(Locale.ROOT);
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getKey().indexOf('=') >= 0
                    || entry.getKey().indexOf('\0') >= 0 || entry.getValue() == null
                    || entry.getValue().indexOf('\0') >= 0 || secretEnvironment(key)
                    || EXECUTION_ENVIRONMENT.contains(key)) {
                throw invalid("MCP stdio environment is invalid or contains an unsupported secret or execution override");
            }
        }
    }

    private static boolean secretEnvironment(String key) {
        String normalized = key.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        return normalized.equals("AUTH") || normalized.endsWith("APIKEY")
                || normalized.endsWith("TOKEN") || normalized.endsWith("SECRET")
                || normalized.endsWith("PASSWORD") || normalized.endsWith("CREDENTIAL");
    }

    private static void validateTrustedExecutable(SdkConfig.McpConfig config) {
        String source = config.getSource() == null ? "" : config.getSource().trim();
        if (source.isBlank() || source.length() > 128) throw invalid("MCP stdio provenance source is required");
        String executableName = config.getCommand().replace('\\', '/');
        executableName = executableName.substring(executableName.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        for (String extension : List.of(".exe", ".cmd", ".bat", ".com")) {
            if (executableName.endsWith(extension)) {
                executableName = executableName.substring(0, executableName.length() - extension.length());
                break;
            }
        }
        if (List.of("npx", "npm", "pnpm", "yarn", "bun", "bunx", "uv", "uvx", "pip", "pip3",
                "poetry", "conda", "go", "cargo", "gem", "bundle", "dnf", "yum", "apt", "apk",
                "choco", "scoop", "winget", "curl", "wget", "sh", "bash", "zsh", "cmd", "powershell", "pwsh")
                .contains(executableName)) {
            throw invalid("MCP trusted-preinstalled command cannot be a package manager, installer, or shell");
        }
        Path workingDirectory = workingDirectory(config);
        verifyExecutable(executable(config, workingDirectory), config.getExecutableSha256());
    }

    private static void validatePackage(SdkConfig.McpConfig config) {
        boolean packageSource = "package".equals(config.getSource() == null ? "" : config.getSource().trim());
        if (!packageSource) {
            if (config.getPackageName() != null || config.getPackageVersion() != null
                    || config.getPackageDigest() != null || config.getPackagePath() != null) {
                throw invalid("MCP package pinning requires package provenance");
            }
            return;
        }
        String name = config.getPackageName() == null ? "" : config.getPackageName().trim();
        String version = config.getPackageVersion() == null ? "" : config.getPackageVersion().trim();
        String digest = config.getPackageDigest() == null ? "" : config.getPackageDigest().trim().toLowerCase(Locale.ROOT);
        if (!name.matches("[A-Za-z0-9@._:/-]{1,256}") || name.contains("..")) {
            throw invalid("MCP package name is invalid");
        }
        if (!version.matches("[0-9A-Za-z][0-9A-Za-z._+:-]{0,127}")
                || Set.of("latest", "stable", "main", "master", "next").contains(version.toLowerCase(Locale.ROOT))) {
            throw invalid("MCP package version must be immutable");
        }
        if (!digest.matches("[0-9a-f]{64}")) {
            throw invalid("MCP package provenance requires a SHA-256 digest");
        }
        verifyPackage(packagePath(config), digest);
    }

    private static Path packagePath(SdkConfig.McpConfig config) {
        String value = config.getPackagePath();
        if (value == null || value.isBlank() || value.indexOf('\0') >= 0) {
            throw invalid("MCP package path is required");
        }
        try {
            Path path = Path.of(value);
            if (!path.isAbsolute()) throw invalid("MCP package path must be absolute");
            Path real = canonicalNoLinks(path, "MCP package path");
            if (!Files.isRegularFile(real) && !Files.isDirectory(real)) {
                throw invalid("MCP package path must be a regular file or directory without links");
            }
            return real;
        } catch (SuperAgentException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw invalid("MCP package path is invalid");
        }
    }

    private static void verifyPackage(Path path, String expectedDigest) {
        if (expectedDigest == null || !expectedDigest.matches("[0-9a-f]{64}")) {
            throw invalid("MCP package SHA-256 is required");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            if (Files.isRegularFile(path)) {
                hashFile(path, digest);
            } else if (Files.isDirectory(path)) {
                hashTree(path, digest);
            } else {
                throw invalid("MCP package path is invalid");
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(expectedDigest)) {
                throw invalid("MCP package digest does not match");
            }
        } catch (SuperAgentException error) {
            throw error;
        } catch (IOException | GeneralSecurityException | RuntimeException error) {
            throw invalid("MCP package integrity could not be verified");
        }
    }

    private static void hashTree(Path root, MessageDigest digest) throws IOException {
        int[] entries = {0};
        long[] bytes = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                if (attributes.isSymbolicLink()) throw invalid("MCP package cannot contain symbolic links");
                count();
                frame(digest, "D");
                frame(digest, root.relativize(directory).toString().replace('\\', '/'));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
                    throw invalid("MCP package can contain only regular files and directories");
                }
                count();
                bytes[0] += attributes.size();
                if (bytes[0] > MAX_PACKAGE_BYTES) throw invalid("MCP package exceeds the integrity scan limit");
                frame(digest, "F");
                frame(digest, root.relativize(file).toString().replace('\\', '/'));
                frame(digest, Long.toString(attributes.size()));
                hashFile(file, digest);
                return FileVisitResult.CONTINUE;
            }

            private void count() {
                if (++entries[0] > MAX_PACKAGE_ENTRIES) throw invalid("MCP package exceeds the entry limit");
            }
        });
    }

    private static void hashFile(Path path, MessageDigest digest) throws IOException {
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
        }
    }

    private static void frame(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] length = new byte[]{(byte) (bytes.length >>> 24), (byte) (bytes.length >>> 16),
                (byte) (bytes.length >>> 8), (byte) bytes.length};
        digest.update(length);
        digest.update(bytes);
    }

    private static void verifyExecutable(Path executable, String expected) {
        String normalized = expected == null ? "" : expected.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[0-9a-f]{64}")) throw invalid("MCP stdio executable SHA-256 is required");
        try {
            Path real = canonicalNoLinks(executable, "MCP stdio executable");
            if (!Files.isRegularFile(real)) {
                throw invalid("MCP stdio executable must be a regular file without links");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            hashFile(real, digest);
            if (!HexFormat.of().formatHex(digest.digest()).equals(normalized)) {
                throw invalid("MCP stdio executable digest does not match");
            }
        } catch (SuperAgentException error) {
            throw error;
        } catch (IOException | GeneralSecurityException | RuntimeException error) {
            throw invalid("MCP stdio executable or working directory is invalid");
        }
    }

    private static Path executable(SdkConfig.McpConfig config, Path workingDirectory) {
        Path executable = Path.of(config.getCommand());
        if (!executable.isAbsolute()) executable = workingDirectory.resolve(executable);
        executable = executable.toAbsolutePath().normalize();
        try {
            return canonicalNoLinks(executable, "MCP stdio executable");
        } catch (SuperAgentException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw invalid("MCP stdio executable is invalid");
        }
    }

    static Path workingDirectory(SdkConfig.McpConfig config) {
        String value = config.getWorkingDirectory();
        if (value == null || value.isBlank() || value.indexOf('\0') >= 0) {
            throw invalid("MCP stdio working directory is required");
        }
        try {
            Path path = Path.of(value).toAbsolutePath().normalize();
            if (!path.isAbsolute()) throw invalid("MCP stdio working directory must be absolute");
            Path real = canonicalNoLinks(path, "MCP stdio working directory");
            if (!Files.isDirectory(real) || real.getParent() == null) {
                throw invalid("MCP stdio working directory must be a non-root directory without links");
            }
            Path home = Path.of(System.getProperty("user.home", "")).toRealPath();
            Path temporary = Path.of(System.getProperty("java.io.tmpdir", "")).toRealPath();
            if (real.equals(home) || real.equals(temporary)) {
                throw invalid("MCP stdio working directory cannot be the user home or temporary root");
            }
            return real;
        } catch (SuperAgentException error) {
            throw error;
        } catch (IOException | RuntimeException error) {
            throw invalid("MCP stdio working directory is invalid");
        }
    }

    private static void validateRoots(SdkConfig.McpConfig config) {
        roots(config.getReadablePaths(), "readable-paths");
        roots(config.getWritablePaths(), "writable-paths");
    }

    private static List<Path> roots(List<String> values, String field) {
        if (values == null) return List.of();
        Set<Path> roots = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null || value.isBlank() || value.indexOf('\0') >= 0) {
                throw invalid("MCP stdio " + field + " is invalid");
            }
            try {
                Path path = Path.of(value).toAbsolutePath().normalize();
                if (!path.isAbsolute()) throw invalid("MCP stdio " + field + " must be absolute");
                Path real = canonicalNoLinks(path, "MCP stdio " + field);
                if (!Files.isRegularFile(real) && !Files.isDirectory(real)) {
                    throw invalid("MCP stdio " + field + " must contain existing paths without links");
                }
                roots.add(real);
            } catch (SuperAgentException error) {
                throw error;
            } catch (IOException | RuntimeException error) {
                throw invalid("MCP stdio " + field + " is invalid");
            }
        }
        return List.copyOf(roots);
    }

    private static Path canonicalNoLinks(Path path, String field) throws IOException {
        Path current = path.toAbsolutePath().normalize().getRoot();
        if (current == null) throw invalid(field + " is invalid");
        for (Path component : path.toAbsolutePath().normalize()) {
            current = current.resolve(component);
            if (!current.toRealPath().equals(current.toRealPath(LinkOption.NOFOLLOW_LINKS).normalize())) {
                throw invalid(field + " cannot contain links or reparse points");
            }
        }
        return current.toRealPath();
    }

    static SdkConfig.McpConfig snapshot(SdkConfig.McpConfig source) {
        SdkConfig.McpConfig copy = new SdkConfig.McpConfig();
        copy.setEnabled(source.isEnabled());
        copy.setTrust(source.getTrust());
        copy.setTransport(source.getTransport());
        copy.setCommand(source.getCommand());
        copy.setSource(source.getSource());
        copy.setExecutableSha256(source.getExecutableSha256());
        copy.setWorkingDirectory(source.getWorkingDirectory());
        copy.setUrl(source.getUrl());
        copy.setArgs(source.getArgs());
        copy.setEnv(source.getEnv());
        copy.setPackageName(source.getPackageName());
        copy.setPackageVersion(source.getPackageVersion());
        copy.setPackageDigest(source.getPackageDigest());
        copy.setPackagePath(source.getPackagePath());
        copy.setReadablePaths(source.getReadablePaths());
        copy.setWritablePaths(source.getWritablePaths());
        copy.setAuth(snapshot(source.getAuth()));
        copy.setAllowedTools(source.getAllowedTools());
        Map<String, Map<String, Object>> policies = new LinkedHashMap<>();
        source.getToolPolicies().forEach((tool, policy) -> policies.put(tool, McpJsonRpc.immutableMap(policy)));
        copy.setToolPolicies(Map.copyOf(policies));
        copy.setStartupTimeout(source.getStartupTimeout());
        copy.setRequestTimeout(source.getRequestTimeout());
        return copy;
    }

    private static SdkConfig.HandlerAuth snapshot(SdkConfig.HandlerAuth source) {
        if (source == null) return null;
        SdkConfig.HandlerAuth copy = new SdkConfig.HandlerAuth();
        copy.setType(source.getType());
        copy.setCredential(snapshot(source.getCredential()));
        copy.setTokenUrl(source.getTokenUrl());
        copy.setClientId(snapshot(source.getClientId()));
        copy.setClientSecret(snapshot(source.getClientSecret()));
        copy.setScopes(source.getScopes());
        copy.setAudience(source.getAudience());
        copy.setAuthenticator(source.getAuthenticator());
        return copy;
    }

    private static SdkConfig.SecretRef snapshot(SdkConfig.SecretRef source) {
        if (source == null) return null;
        SdkConfig.SecretRef copy = new SdkConfig.SecretRef();
        copy.setProvider(source.getProvider());
        copy.setKey(source.getKey());
        copy.setVersion(source.getVersion());
        return copy;
    }

    static SuperAgentException invalid(String message) {
        return new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, message);
    }

    static <V> Map<String, V> copy(Map<String, V> source) {
        Map<String, V> copy = new LinkedHashMap<>();
        source.forEach(copy::put);
        return Map.copyOf(copy);
    }
}
