package dev.openhusky.session;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Pure {@code java.nio.file} single-file JSONL {@link SessionStore}.
 *
 * <p>Each session is stored in a single self-contained file {@code <baseDir>/<sessionId>.jsonl}
 * with line-delimited {@code header}, {@code entry}, and {@code leaf} records. Uses per-session
 * {@link ReentrantLock}s so virtual threads never pin carrier threads across disk I/O.</p>
 */
public final class JsonlSessionStore implements SessionStore {

    private static final Logger LOG = LoggerFactory.getLogger(JsonlSessionStore.class);
    private static final String EXTENSION = ".jsonl";

    private final Path baseDir;
    private final boolean lenientTrailingLine;
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final Map<String, Long> fencingEpochs = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<String>> approvalToSessions = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> sessionApprovals = new ConcurrentHashMap<>();

    private JsonlSessionStore(Path baseDir, boolean lenientTrailingLine) {
        this.baseDir = Objects.requireNonNull(baseDir, "baseDir").toAbsolutePath().normalize();
        this.lenientTrailingLine = lenientTrailingLine;
        try {
            Files.createDirectories(this.baseDir);
        } catch (IOException e) {
            throw new SessionException("Failed to create session directory: " + this.baseDir, e);
        }
    }

    public static JsonlSessionStore open(Path baseDir) {
        return new JsonlSessionStore(baseDir, false);
    }

    public static JsonlSessionStore open(Path baseDir, boolean lenientTrailingLine) {
        return new JsonlSessionStore(baseDir, lenientTrailingLine);
    }

    @Override
    public SessionHeader create(SessionHeader header) {
        Objects.requireNonNull(header, "header");
        Path file = sessionPath(header.id());
        ReentrantLock lock = lockFor(header.id());
        lock.lock();
        try {
            if (Files.exists(file)) {
                throw new SessionException("Session already exists: " + header.id());
            }
            writeFileAtomically(file, header, List.of(), null);
            return header;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<SessionHeader> getHeader(String sessionId) {
        Path file = sessionPath(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            if (!Files.exists(file)) {
                return Optional.empty();
            }
            return Optional.of(readHeaderOnly(file));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public SessionEntry append(String sessionId, SessionEntry entry) {
        Objects.requireNonNull(entry, "entry");
        Path file = sessionPath(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            if (!Files.exists(file)) {
                writeFileAtomically(file, SessionHeader.defaults(sessionId), List.of(entry), null);
                indexApprovalIfPending(sessionId, entry);
                return entry;
            }
            LoadedSession loaded = readFull(file);
            if (loaded.entries().containsKey(entry.id())) {
                throw new SessionException("Duplicate entryId '" + entry.id() + "' in session " + sessionId);
            }
            String line = SessionJsonCodec.encodeJsonlLine(new JsonlLine.EntryLine(entry));
            appendLine(file, line);
            indexApprovalIfPending(sessionId, entry);
            return entry;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public SessionEntry appendToLeafFenced(String sessionId,
                                           long expectedEpoch,
                                           Function<String, SessionEntry> entryFactory) {
        Objects.requireNonNull(entryFactory, "entryFactory");
        Path file = sessionPath(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            long currentEpoch = fencingEpochs.getOrDefault(sessionId, 0L);
            if (expectedEpoch > 0L && expectedEpoch < currentEpoch) {
                throw new StaleSessionWriteException(sessionId, null, expectedEpoch,
                        "Stale fencing epoch for session '" + sessionId
                                + "' (expected=" + expectedEpoch + ", current=" + currentEpoch + ")");
            }
            if (!Files.exists(file)) {
                SessionEntry entry = Objects.requireNonNull(entryFactory.apply(null), "entryFactory returned null");
                if (entry.parentId() != null) {
                    throw new SessionException("appendToLeaf expected null parentId for new session " + sessionId
                            + " but factory produced '" + entry.parentId() + "'");
                }
                writeFileAtomically(file, SessionHeader.defaults(sessionId), List.of(entry), null);
                indexApprovalIfPending(sessionId, entry);
                if (expectedEpoch > currentEpoch) {
                    fencingEpochs.put(sessionId, expectedEpoch);
                }
                return entry;
            }
            LoadedSession loaded = readFull(file);
            String currentLeaf = loaded.leafId();
            SessionEntry entry = Objects.requireNonNull(entryFactory.apply(currentLeaf), "entryFactory returned null");
            if (!Objects.equals(currentLeaf, entry.parentId())) {
                throw new SessionException("appendToLeaf expected parentId '" + currentLeaf
                        + "' but factory produced '" + entry.parentId() + "' for session " + sessionId);
            }
            if (loaded.entries().containsKey(entry.id())) {
                throw new SessionException("Duplicate entryId '" + entry.id() + "' in session " + sessionId);
            }
            String line = SessionJsonCodec.encodeJsonlLine(new JsonlLine.EntryLine(entry));
            appendLine(file, line);
            indexApprovalIfPending(sessionId, entry);
            if (expectedEpoch > currentEpoch) {
                fencingEpochs.put(sessionId, expectedEpoch);
            }
            return entry;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long advanceFencingEpoch(String sessionId, long minPreviousEpoch) {
        SessionHeader.requireSafeSessionId(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            long current = fencingEpochs.getOrDefault(sessionId, 0L);
            long next = Math.max(current, Math.max(0L, minPreviousEpoch)) + 1L;
            fencingEpochs.put(sessionId, next);
            return next;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<String> currentLeafId(String sessionId) {
        Path file = sessionPath(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            if (!Files.exists(file)) {
                return Optional.empty();
            }
            return Optional.ofNullable(readFull(file).leafId());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void setLeaf(String sessionId, String leafEntryId) {
        Objects.requireNonNull(leafEntryId, "leafEntryId");
        Path file = sessionPath(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            if (!Files.exists(file)) {
                throw new SessionException("Session not found: " + sessionId);
            }
            LoadedSession loaded = readFull(file);
            if (!loaded.entries().containsKey(leafEntryId)) {
                throw new SessionException("Entry not found in session " + sessionId + ": " + leafEntryId);
            }
            String line = SessionJsonCodec.encodeJsonlLine(new JsonlLine.LeafLine(leafEntryId, Instant.now()));
            appendLine(file, line);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<SessionEntry> getBranch(String sessionId, String leafEntryId) {
        Path file = sessionPath(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            if (!Files.exists(file)) {
                return List.of();
            }
            LoadedSession loaded = readFull(file);
            return extractBranch(loaded, leafEntryId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<ActiveSessionWindow> loadActiveWindow(String sessionId) {
        Path file = sessionPath(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            if (!Files.exists(file)) {
                return Optional.empty();
            }
            LoadedSession loaded = readFull(file);
            List<SessionEntry> activeBranch = extractBranch(loaded, null);
            List<SessionEntry> windowEntries = SessionProjector.sliceActiveWindow(activeBranch);
            long epoch = fencingEpochs.getOrDefault(sessionId, 0L);
            return Optional.of(new ActiveSessionWindow(loaded.header(), loaded.leafId(), epoch, windowEntries));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<SessionHead> loadHead(String sessionId) {
        return loadActiveWindow(sessionId).map(SessionHead::fromWindow);
    }

    @Override
    public Optional<String> findSessionIdByApprovalId(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        CopyOnWriteArrayList<String> cached = approvalToSessions.get(approvalId);
        if (cached != null) {
            for (String candidate : cached) {
                if (Files.exists(sessionPath(candidate))) {
                    return Optional.of(candidate);
                }
            }
        }
        // Cold-start scan fallback for pre-existing JSONL files on disk
        List<Path> files;
        try (Stream<Path> stream = Files.list(baseDir)) {
            files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.endsWith(EXTENSION) && !name.startsWith(".");
                    })
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new SessionException("Failed to scan session files in " + baseDir, e);
        }
        String matchedSessionId = null;
        for (Path file : files) {
            String fileName = file.getFileName().toString();
            String sid = fileName.substring(0, fileName.length() - EXTENSION.length());
            ReentrantLock lock = lockFor(sid);
            lock.lock();
            try {
                if (!Files.exists(file)) {
                    continue;
                }
                LoadedSession loaded = readFull(file);
                for (SessionEntry entry : loaded.entries().values()) {
                    if (entry instanceof SessionEntry.PendingApprovalEntry pa) {
                        indexApproval(pa.approvalId(), sid);
                        if (matchedSessionId == null && approvalId.equals(pa.approvalId())) {
                            matchedSessionId = sid;
                        }
                    }
                }
            } finally {
                lock.unlock();
            }
            if (matchedSessionId != null) {
                return Optional.of(matchedSessionId);
            }
        }
        return Optional.empty();
    }

    @Override
    public List<SessionEntry> getAllEntries(String sessionId) {
        Path file = sessionPath(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            if (!Files.exists(file)) {
                return List.of();
            }
            return List.copyOf(readFull(file).entries().values());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public String fork(String sourceSessionId, String fromEntryId, String targetSessionId) {
        ForkSnapshot snapshot = readForkSnapshot(sourceSessionId, fromEntryId);
        SessionHeader targetHeader = SessionQuerySupport.buildForkHeader(
                snapshot.header(), sourceSessionId, snapshot.effectiveFromEntryId(), targetSessionId);
        return writeForkTarget(snapshot.branch(), targetHeader);
    }

    @Override
    public String fork(String sourceSessionId, String fromEntryId, SessionHeader targetHeader) {
        Objects.requireNonNull(targetHeader, "targetHeader");
        ForkSnapshot snapshot = readForkSnapshot(sourceSessionId, fromEntryId);
        SessionHeader normalized = SessionQuerySupport.normalizeForkHeader(
                targetHeader, sourceSessionId, snapshot.effectiveFromEntryId());
        return writeForkTarget(snapshot.branch(), normalized);
    }

    @Override
    public List<SessionSummary> list(SessionQuery query) {
        SessionQuery effective = query == null ? SessionQuery.all() : query;
        List<Path> files;
        try (Stream<Path> stream = Files.list(baseDir)) {
            files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.endsWith(EXTENSION) && !name.startsWith(".");
                    })
                    .toList();
        } catch (IOException e) {
            throw new SessionException("Failed to list session files in " + baseDir, e);
        }

        List<SessionSummary> matched = new ArrayList<>();
        for (Path file : files) {
            String fileName = file.getFileName().toString();
            String sessionId = fileName.substring(0, fileName.length() - EXTENSION.length());
            ReentrantLock lock = lockFor(sessionId);
            lock.lock();
            try {
                if (!Files.exists(file)) {
                    continue;
                }
                SessionHeader header = readHeaderOnly(file);
                if (!SessionQuerySupport.matchesMetadata(header, effective)) {
                    continue;
                }
                LoadedSession loaded = readFull(file);
                List<SessionEntry> activeBranch = extractBranch(loaded, null);
                String title = SessionQuerySupport.resolveTitle(activeBranch, loaded.entries().values());
                if (!SessionQuerySupport.matchesText(title, loaded.entries().values(), effective.textQuery())) {
                    continue;
                }
                matched.add(new SessionSummary(
                        loaded.header().id(),
                        title,
                        loaded.header().tenantId(),
                        loaded.header().principalId(),
                        loaded.header().agentId(),
                        loaded.header().sessionKey(),
                        loaded.header().createdAt(),
                        loaded.updatedAt(),
                        loaded.entries().size(),
                        loaded.leafId(),
                        loaded.header().parentSessionId()
                ));
            } finally {
                lock.unlock();
            }
        }
        return SessionQuerySupport.sortAndPaginate(matched, effective);
    }

    @Override
    public boolean delete(String sessionId) {
        Path file = sessionPath(sessionId);
        ReentrantLock lock = lockFor(sessionId);
        lock.lock();
        try {
            fencingEpochs.remove(sessionId);
            removeApprovalIndexEntries(sessionId);
            return Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new SessionException("Failed to delete session file: " + file, e);
        } finally {
            lock.unlock();
        }
    }

    private ReentrantLock lockFor(String sessionId) {
        return locks.computeIfAbsent(sessionId, ignored -> new ReentrantLock());
    }

    private Path sessionPath(String sessionId) {
        String safe = SessionHeader.requireSafeSessionId(sessionId);
        Path resolved = baseDir.resolve(safe + EXTENSION).normalize();
        if (!resolved.startsWith(baseDir) || !resolved.getParent().equals(baseDir)) {
            throw new SessionCorruptionException("Unsafe session path resolved for sessionId: " + sessionId);
        }
        return resolved;
    }

    private ForkSnapshot readForkSnapshot(String sourceSessionId, String fromEntryId) {
        Path sourceFile = sessionPath(sourceSessionId);
        ReentrantLock sourceLock = lockFor(sourceSessionId);
        sourceLock.lock();
        try {
            if (!Files.exists(sourceFile)) {
                throw new SessionException("Source session not found: " + sourceSessionId);
            }
            LoadedSession loaded = readFull(sourceFile);
            if (fromEntryId != null && !loaded.entries().containsKey(fromEntryId)) {
                throw new SessionException("Source entry not found in session " + sourceSessionId + ": " + fromEntryId);
            }
            List<SessionEntry> branch = extractBranch(loaded, fromEntryId);
            String effectiveFrom = fromEntryId != null ? fromEntryId : loaded.leafId();
            return new ForkSnapshot(loaded.header(), branch, effectiveFrom);
        } finally {
            sourceLock.unlock();
        }
    }

    private String writeForkTarget(List<SessionEntry> branch, SessionHeader targetHeader) {
        String targetId = targetHeader.id();
        Path targetFile = sessionPath(targetId);
        ReentrantLock targetLock = lockFor(targetId);
        targetLock.lock();
        try {
            if (Files.exists(targetFile)) {
                throw new SessionException("Target session already exists: " + targetId);
            }
            writeFileAtomically(targetFile, targetHeader, branch, null);
            for (SessionEntry entry : branch) {
                indexApprovalIfPending(targetId, entry);
            }
            return targetId;
        } finally {
            targetLock.unlock();
        }
    }

    private void writeFileAtomically(Path targetFile,
                                     SessionHeader header,
                                     List<SessionEntry> entries,
                                     String explicitLeafId) {
        StringBuilder sb = new StringBuilder();
        sb.append(SessionJsonCodec.encodeJsonlLine(new JsonlLine.HeaderLine(header))).append('\n');
        for (SessionEntry entry : entries) {
            sb.append(SessionJsonCodec.encodeJsonlLine(new JsonlLine.EntryLine(entry))).append('\n');
        }
        if (explicitLeafId != null) {
            sb.append(SessionJsonCodec.encodeJsonlLine(new JsonlLine.LeafLine(explicitLeafId, Instant.now()))).append('\n');
        }

        Path tempFile = null;
        try {
            Files.createDirectories(baseDir);
            tempFile = Files.createTempFile(baseDir, ".tmp-" + header.id() + "-", EXTENSION);
            Files.writeString(tempFile, sb.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tempFile, targetFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tempFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
            }
            tempFile = null;
        } catch (IOException e) {
            throw new SessionException("Failed to write session file: " + targetFile, e);
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                    // Best-effort temp cleanup
                }
            }
        }
    }

    private void appendLine(Path file, String jsonLine) {
        try {
            Files.writeString(
                    file,
                    jsonLine + '\n',
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } catch (IOException e) {
            throw new SessionException("Failed to append to session file: " + file, e);
        }
    }

    private SessionHeader readHeaderOnly(Path file) {
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String firstLine = reader.readLine();
            if (firstLine == null) {
                throw new SessionCorruptionException("Empty session file: " + file);
            }
            return parseHeaderLine(firstLine, file);
        } catch (IOException e) {
            throw new SessionException("Failed to read session header: " + file, e);
        }
    }

    private LoadedSession readFull(Path file) {
        List<String> lines = readAllLines(file);
        if (lines.isEmpty()) {
            throw new SessionCorruptionException("Empty session file: " + file);
        }
        SessionHeader header = parseHeaderLine(lines.get(0), file);
        Map<String, SessionEntry> entries = new LinkedHashMap<>();
        String leafId = null;
        Instant updatedAt = header.createdAt();

        int lastNonEmptyIdx = lines.size() - 1;
        while (lastNonEmptyIdx > 0 && lines.get(lastNonEmptyIdx).isEmpty()) {
            lastNonEmptyIdx--;
        }

        for (int i = 1; i <= lastNonEmptyIdx; i++) {
            String raw = lines.get(i);
            if (raw.isBlank()) {
                throw new SessionCorruptionException("Unexpected blank line at line " + (i + 1) + " in " + file);
            }
            final JsonlLine parsed;
            try {
                parsed = SessionJsonCodec.decodeJsonlLine(raw);
            } catch (SessionCorruptionException ex) {
                if (lenientTrailingLine && i == lastNonEmptyIdx) {
                    LOG.warn("Ignoring truncated trailing JSONL line {} in {}", i + 1, file, ex);
                    break;
                }
                throw new SessionCorruptionException("Corrupted JSONL line " + (i + 1) + " in " + file, ex);
            }
            if (parsed instanceof JsonlLine.EntryLine el) {
                SessionEntry entry = el.entry();
                entries.put(entry.id(), entry);
                leafId = entry.id();
                if (entry.timestamp().isAfter(updatedAt)) {
                    updatedAt = entry.timestamp();
                }
            } else if (parsed instanceof JsonlLine.LeafLine ll) {
                if (!entries.containsKey(ll.leafId())) {
                    throw new SessionCorruptionException(
                            "Leaf pointer references unknown entry '" + ll.leafId() + "' at line " + (i + 1));
                }
                leafId = ll.leafId();
                if (ll.timestamp().isAfter(updatedAt)) {
                    updatedAt = ll.timestamp();
                }
            } else if (parsed instanceof JsonlLine.HeaderLine) {
                throw new SessionCorruptionException("Unexpected duplicate header at line " + (i + 1));
            } else {
                throw new IllegalStateException("Unhandled JsonlLine: " + parsed);
            }
        }

        return new LoadedSession(header, entries, leafId, updatedAt);
    }

    private List<String> readAllLines(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new SessionException("Failed to read session file: " + file, e);
        }
    }

    private static SessionHeader parseHeaderLine(String firstLine, Path file) {
        if (firstLine == null || firstLine.isBlank()) {
            throw new SessionCorruptionException("Missing header line in session file: " + file);
        }
        final JsonNode root;
        try {
            root = SessionJsonCodec.sharedObjectMapper().readTree(firstLine);
        } catch (JsonProcessingException e) {
            throw new SessionCorruptionException("Corrupted header JSON in session file: " + file, e);
        }
        if (root == null || !root.isObject() || !"header".equals(root.path("recordType").asText(null))) {
            throw new SessionCorruptionException("First JSONL line must be a header record in " + file);
        }
        JsonNode versionNode = root.path("header").path("version");
        if (versionNode.isIntegralNumber() && versionNode.intValue() > SessionHeader.CURRENT_FORMAT_VERSION) {
            throw new SessionFormatException(
                    "Unsupported session format version " + versionNode.intValue()
                            + " (max supported: " + SessionHeader.CURRENT_FORMAT_VERSION
                            + "); please upgrade OpenHusky");
        }
        JsonlLine decoded = SessionJsonCodec.decodeJsonlLine(firstLine);
        if (!(decoded instanceof JsonlLine.HeaderLine hl)) {
            throw new SessionCorruptionException("First JSONL line must be a header record in " + file);
        }
        SessionHeader header = hl.header();
        if (header.version() > SessionHeader.CURRENT_FORMAT_VERSION) {
            throw new SessionFormatException(
                    "Unsupported session format version " + header.version()
                            + " (max supported: " + SessionHeader.CURRENT_FORMAT_VERSION
                            + "); please upgrade OpenHusky");
        }
        return header;
    }

    private static List<SessionEntry> extractBranch(LoadedSession loaded, String leafEntryId) {
        String cursor = leafEntryId != null ? leafEntryId : loaded.leafId();
        if (cursor == null) {
            return List.of();
        }
        List<SessionEntry> reversed = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        while (cursor != null && visited.add(cursor)) {
            SessionEntry current = loaded.entries().get(cursor);
            if (current == null) {
                break;
            }
            reversed.add(current);
            cursor = current.parentId();
        }
        Collections.reverse(reversed);
        return List.copyOf(reversed);
    }

    private void indexApprovalIfPending(String sessionId, SessionEntry entry) {
        if (entry instanceof SessionEntry.PendingApprovalEntry pa) {
            indexApproval(pa.approvalId(), sessionId);
        }
    }

    private void indexApproval(String approvalId, String sessionId) {
        sessionApprovals.computeIfAbsent(sessionId, ignored -> ConcurrentHashMap.newKeySet()).add(approvalId);
        approvalToSessions.computeIfAbsent(approvalId, ignored -> new CopyOnWriteArrayList<>()).addIfAbsent(sessionId);
    }

    private void removeApprovalIndexEntries(String sessionId) {
        Set<String> approvals = sessionApprovals.remove(sessionId);
        if (approvals != null) {
            for (String approvalId : approvals) {
                CopyOnWriteArrayList<String> owners = approvalToSessions.get(approvalId);
                if (owners != null) {
                    owners.remove(sessionId);
                    if (owners.isEmpty()) {
                        approvalToSessions.remove(approvalId, owners);
                    }
                }
            }
        }
    }

    private record LoadedSession(
            SessionHeader header,
            Map<String, SessionEntry> entries,
            String leafId,
            Instant updatedAt
    ) {}

    private record ForkSnapshot(
            SessionHeader header,
            List<SessionEntry> branch,
            String effectiveFromEntryId
    ) {}
}
