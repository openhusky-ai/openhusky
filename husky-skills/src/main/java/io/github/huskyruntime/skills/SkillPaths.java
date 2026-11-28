package io.github.huskyruntime.skills;

import java.util.ArrayList;
import java.util.List;

/**
 * Internal relative-path normalization and traversal-guard helpers for skill resources.
 */
final class SkillPaths {

    static final String SKILL_FILE = "SKILL.md";

    private SkillPaths() {}

    static String validateAndNormalizeRelativePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new SkillException("Skill resource path must not be blank");
        }
        if (rawPath.indexOf('\0') >= 0) {
            throw new SkillException("Skill resource path contains illegal null byte");
        }
        if (rawPath.startsWith("/") || rawPath.startsWith("\\")) {
            throw new SkillException("Skill resource path must be relative: " + rawPath);
        }
        if (rawPath.indexOf('\\') >= 0) {
            throw new SkillException("Skill resource path must use forward slashes: " + rawPath);
        }
        String[] segments = rawPath.split("/", -1);
        List<String> clean = new ArrayList<>(segments.length);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                throw new SkillException("Path traversal ('..') is not allowed in skill resource path: " + rawPath);
            }
            clean.add(seg);
        }
        if (clean.isEmpty()) {
            throw new SkillException("Skill resource path must not be empty: " + rawPath);
        }
        return String.join("/", clean);
    }

    static String validateResourceMapKey(String rawPath) {
        String normalized = validateAndNormalizeRelativePath(rawPath);
        if (SKILL_FILE.equals(normalized)) {
            throw new SkillException("Resource map must not contain '" + SKILL_FILE + "'");
        }
        return normalized;
    }
}
