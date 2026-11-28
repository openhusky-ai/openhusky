package io.github.huskyruntime.skills;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Pure JDK 21 {@link SkillSource} loading {@code agentskills.io} bundles from a classpath prefix,
 * supporting both exploded {@code file:} directories and packaged {@code jar:} URLs.
 */
public final class ClasspathSkillSource implements SkillSource {

    private final ClassLoader classLoader;
    private final String resourcePrefix;

    private ClasspathSkillSource(ClassLoader classLoader, String resourcePrefix) {
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
        this.resourcePrefix = normalizePrefix(resourcePrefix);
    }

    public static ClasspathSkillSource of(String resourcePrefix) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl == null) {
            cl = ClasspathSkillSource.class.getClassLoader();
        }
        return new ClasspathSkillSource(cl, resourcePrefix);
    }

    public static ClasspathSkillSource of(ClassLoader classLoader, String resourcePrefix) {
        return new ClasspathSkillSource(classLoader, resourcePrefix);
    }

    public String resourcePrefix() {
        return resourcePrefix;
    }

    @Override
    public String sourceDescription() {
        return "classpath:" + resourcePrefix;
    }

    @Override
    public LoadResult load(boolean strict) {
        List<LoadedSkill> skills = new ArrayList<>();
        List<SkillLoadError> errors = new ArrayList<>();

        final Enumeration<URL> urls;
        try {
            urls = classLoader.getResources(resourcePrefix);
        } catch (IOException e) {
            SkillException ex = new SkillException("Failed to enumerate classpath resources for '" + resourcePrefix + "'", e);
            if (strict) {
                throw ex;
            }
            return new LoadResult(List.of(), List.of(new SkillLoadError(sourceDescription(), ex.getMessage(), ex)));
        }

        while (urls.hasMoreElements()) {
            URL url = urls.nextElement();
            String protocol = url.getProtocol();
            if ("file".equalsIgnoreCase(protocol)) {
                loadFromFileUrl(url, strict, skills, errors);
            } else if ("jar".equalsIgnoreCase(protocol)) {
                loadFromJarUrl(url, strict, skills, errors);
            } else {
                SkillException ex = new SkillException("Unsupported classpath URL protocol '" + protocol + "' for " + url);
                if (strict) {
                    throw ex;
                }
                errors.add(new SkillLoadError(url.toString(), ex.getMessage(), ex));
            }
        }

        return new LoadResult(skills, errors);
    }

    private void loadFromFileUrl(URL url,
                                 boolean strict,
                                 List<LoadedSkill> skills,
                                 List<SkillLoadError> errors) {
        try {
            Path rootPath = Path.of(url.toURI());
            DirectorySkillSource dirSource = DirectorySkillSource.of(rootPath);
            LoadResult dirResult = dirSource.load(strict);
            for (LoadedSkill loaded : dirResult.skills()) {
                SkillDefinition def = loaded.definition();
                SkillMetadata meta = withSourceDescription(def.metadata(), sourceDescription());
                skills.add(new ClasspathFileLoadedSkill(
                        new SkillDefinition(meta, def.body(), def.resources()),
                        loaded));
            }
            errors.addAll(dirResult.errors());
        } catch (Exception ex) {
            SkillException wrapped = ex instanceof SkillException se
                    ? se
                    : new SkillException("Failed to load classpath file skills from " + url + ": " + ex.getMessage(), ex);
            if (strict) {
                throw wrapped;
            }
            errors.add(new SkillLoadError(url.toString(), wrapped.getMessage(), wrapped));
        }
    }

    private void loadFromJarUrl(URL url,
                                boolean strict,
                                List<LoadedSkill> skills,
                                List<SkillLoadError> errors) {
        String basePrefix = resourcePrefix.endsWith("/") ? resourcePrefix : resourcePrefix + "/";
        try {
            URLConnection connection = url.openConnection();
            if (!(connection instanceof JarURLConnection jarConn)) {
                throw new SkillException("Expected JarURLConnection for URL: " + url);
            }
            jarConn.setUseCaches(false);
            URL jarFileUrl = jarConn.getJarFileURL();

            try (JarFile jarFile = openJarFile(jarConn, jarFileUrl)) {
                Map<String, List<JarEntry>> entriesBySkill = new TreeMap<>();
                Enumeration<JarEntry> entries = jarFile.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    if (entry.isDirectory()) {
                        continue;
                    }
                    String entryName = entry.getName();
                    if (!entryName.startsWith(basePrefix)) {
                        continue;
                    }
                    String rel = entryName.substring(basePrefix.length());
                    int slash = rel.indexOf('/');
                    if (slash <= 0 || slash == rel.length() - 1) {
                        continue;
                    }
                    String folderName = rel.substring(0, slash);
                    if (folderName.startsWith(".")) {
                        continue;
                    }
                    entriesBySkill.computeIfAbsent(folderName, k -> new ArrayList<>()).add(entry);
                }

                for (Map.Entry<String, List<JarEntry>> group : entriesBySkill.entrySet()) {
                    String folderName = group.getKey();
                    String skillRootPrefix = basePrefix + folderName + "/";
                    JarEntry skillMdEntry = null;
                    for (JarEntry e : group.getValue()) {
                        if ((skillRootPrefix + SkillPaths.SKILL_FILE).equals(e.getName())) {
                            skillMdEntry = e;
                            break;
                        }
                    }
                    if (skillMdEntry == null) {
                        continue;
                    }
                    try {
                        byte[] skillMdBytes = readEntryBytes(jarFile, skillMdEntry);
                        String rawContent = new String(skillMdBytes, StandardCharsets.UTF_8);
                        FrontmatterParser.ParsedSkill parsed = FrontmatterParser.parse(rawContent, sourceDescription());
                        if (!folderName.equals(parsed.metadata().name())) {
                            throw new SkillException("Classpath skill folder '" + folderName
                                    + "' does not match frontmatter name '" + parsed.metadata().name() + "'");
                        }

                        List<SkillResource> resources = new ArrayList<>();
                        Map<String, String> entryNamesByRel = new LinkedHashMap<>();
                        for (JarEntry e : group.getValue()) {
                            String innerRel = e.getName().substring(skillRootPrefix.length());
                            if (SkillPaths.SKILL_FILE.equals(innerRel)) {
                                continue;
                            }
                            String normalizedRel = SkillPaths.validateAndNormalizeRelativePath(innerRel);
                            long size = e.getSize();
                            if (size < 0) {
                                size = readEntryBytes(jarFile, e).length;
                            }
                            resources.add(new SkillResource(normalizedRel, size));
                            entryNamesByRel.put(normalizedRel, e.getName());
                        }
                        resources.sort(Comparator.comparing(SkillResource::relativePath));
                        SkillDefinition def = new SkillDefinition(parsed.metadata(), parsed.body(), resources);
                        skills.add(new ClasspathJarLoadedSkill(
                                def, jarFileUrl, skillRootPrefix + SkillPaths.SKILL_FILE, entryNamesByRel));
                    } catch (Exception ex) {
                        SkillException wrapped = ex instanceof SkillException se
                                ? se
                                : new SkillException("Failed to load classpath JAR skill '" + folderName + "': " + ex.getMessage(), ex);
                        if (strict) {
                            throw wrapped;
                        }
                        errors.add(new SkillLoadError(skillRootPrefix, wrapped.getMessage(), wrapped));
                    }
                }
            }
        } catch (Exception ex) {
            SkillException wrapped = ex instanceof SkillException se
                    ? se
                    : new SkillException("Failed to inspect JAR skills at " + url + ": " + ex.getMessage(), ex);
            if (strict) {
                throw wrapped;
            }
            errors.add(new SkillLoadError(url.toString(), wrapped.getMessage(), wrapped));
        }
    }

    private static JarFile openJarFile(JarURLConnection conn, URL jarFileUrl) throws IOException {
        if ("file".equalsIgnoreCase(jarFileUrl.getProtocol())) {
            try {
                return new JarFile(Path.of(jarFileUrl.toURI()).toFile());
            } catch (Exception ignored) {
                // Fall back to JarURLConnection#getJarFile().
            }
        }
        return conn.getJarFile();
    }

    private static byte[] readEntryBytes(JarFile jarFile, JarEntry entry) throws IOException {
        try (InputStream is = jarFile.getInputStream(entry)) {
            return is.readAllBytes();
        }
    }

    private static byte[] readEntryBytesBounded(JarFile jarFile,
                                                JarEntry entry,
                                                String skillName,
                                                String relPath,
                                                int maxBytes) throws IOException {
        if (maxBytes <= 0) {
            return readEntryBytes(jarFile, entry);
        }
        long declared = entry.getSize();
        if (declared > maxBytes) {
            throw new SkillException("Resource '" + relPath + "' in skill '" + skillName
                    + "' exceeds maxResourceBytes (" + declared + " > " + maxBytes + ")");
        }
        try (InputStream is = jarFile.getInputStream(entry);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = is.read(buf)) >= 0) {
                total += read;
                if (total > maxBytes) {
                    throw new SkillException("Resource '" + relPath + "' in skill '" + skillName
                            + "' exceeds maxResourceBytes (> " + maxBytes + ")");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static SkillMetadata withSourceDescription(SkillMetadata meta, String sourceDescription) {
        return new SkillMetadata(
                meta.name(),
                meta.description(),
                meta.license(),
                meta.compatibility(),
                meta.allowedTools(),
                meta.metadata(),
                sourceDescription
        );
    }

    private static String normalizePrefix(String rawPrefix) {
        if (rawPrefix == null || rawPrefix.isBlank()) {
            throw new SkillException("Classpath resourcePrefix must not be blank");
        }
        String normalized = SkillPaths.validateAndNormalizeRelativePath(
                rawPrefix.replaceAll("^/+", "").replaceAll("/+$", ""));
        return normalized;
    }

    private record ClasspathFileLoadedSkill(
            SkillDefinition definition,
            LoadedSkill delegate
    ) implements LoadedSkill {

        @Override
        public byte[] readResourceBytes(String normalizedRelativePath) {
            return delegate.readResourceBytes(normalizedRelativePath);
        }

        @Override
        public byte[] readResourceBytes(String normalizedRelativePath, int maxBytes) {
            return delegate.readResourceBytes(normalizedRelativePath, maxBytes);
        }

        @Override
        public Map<String, byte[]> exportFiles() {
            return delegate.exportFiles();
        }
    }

    private record ClasspathJarLoadedSkill(
            SkillDefinition definition,
            URL jarFileUrl,
            String skillMdEntryName,
            Map<String, String> entryNamesByRel
    ) implements LoadedSkill {

        @Override
        public byte[] readResourceBytes(String normalizedRelativePath) {
            return readResourceBytes(normalizedRelativePath, -1);
        }

        @Override
        public byte[] readResourceBytes(String normalizedRelativePath, int maxBytes) {
            String entryName = entryNamesByRel.get(normalizedRelativePath);
            if (entryName == null) {
                throw new SkillException("Resource not found in skill '"
                        + definition.metadata().name() + "': " + normalizedRelativePath);
            }
            return readSingleEntry(entryName, normalizedRelativePath, maxBytes);
        }

        @Override
        public Map<String, byte[]> exportFiles() {
            Map<String, byte[]> files = new LinkedHashMap<>();
            try (JarFile jarFile = openJar()) {
                files.put(SkillPaths.SKILL_FILE, readRequiredEntry(jarFile, skillMdEntryName, SkillPaths.SKILL_FILE, -1));
                for (Map.Entry<String, String> e : entryNamesByRel.entrySet()) {
                    files.put(e.getKey(), readRequiredEntry(jarFile, e.getValue(), e.getKey(), -1));
                }
            } catch (IOException e) {
                throw new SkillException("Failed to export skill '" + definition.metadata().name() + "' from JAR", e);
            }
            return Collections.unmodifiableMap(files);
        }

        private byte[] readSingleEntry(String entryName, String relPath, int maxBytes) {
            try (JarFile jarFile = openJar()) {
                return readRequiredEntry(jarFile, entryName, relPath, maxBytes);
            } catch (IOException e) {
                throw new SkillException("Failed to read JAR resource '" + entryName + "'", e);
            }
        }

        private byte[] readRequiredEntry(JarFile jarFile, String entryName, String relPath, int maxBytes) throws IOException {
            JarEntry entry = jarFile.getJarEntry(entryName);
            if (entry == null) {
                throw new SkillException("JAR entry missing: " + entryName);
            }
            return readEntryBytesBounded(jarFile, entry, definition.metadata().name(), relPath, maxBytes);
        }

        private JarFile openJar() throws IOException {
            if ("file".equalsIgnoreCase(jarFileUrl.getProtocol())) {
                try {
                    return new JarFile(Path.of(jarFileUrl.toURI()).toFile());
                } catch (Exception ignored) {
                    // Fall through to JarURLConnection.
                }
            }
            URI jarUri = URI.create("jar:" + jarFileUrl + "!/");
            JarURLConnection conn = (JarURLConnection) jarUri.toURL().openConnection();
            conn.setUseCaches(false);
            return conn.getJarFile();
        }
    }
}
