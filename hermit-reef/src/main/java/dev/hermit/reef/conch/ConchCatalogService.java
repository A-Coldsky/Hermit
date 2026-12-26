package dev.hermit.reef.conch;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.validate.ConchDiff;
import dev.hermit.common.validate.ValidationIssue;
import dev.hermit.common.version.SemVer;
import dev.hermit.reef.web.ApiException;
import dev.hermit.reef.web.ReefErrorCode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class ConchCatalogService {

    /** 只给了 from、to 其中一端。 */
    public static final String DIFF_NEEDS_BOTH_ENDS = "版本对比需要同时提供 from 和 to";

    /** from 与 to 都没给，并且这个规则包不足两个版本。 */
    public static final String DIFF_NEEDS_TWO_VERSIONS = "至少需要两个版本才能对比";

    private static final Duration METRICS_WINDOW = Duration.ofDays(7);

    // 仅复用列表展示字段。每次仍经 ConchStorage 检查路径、读取实际内容，文件丢失或同版本
    // 撤回重传时不能沿用旧数据。上下架、负责人、统计和权限判断均在缓存之外。
    private record Metadata(String conch, String title, String description, String owner, List<String> tags,
                            int capabilityCount, McpPackageView.Projection mcp, String authUse) {}

    private final Map<String, Metadata> metadata = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Metadata> eldest) {
                    return size() > 512;
                }
            });

    private final ConchRepository repository;
    private final ConchAvailabilityRepository availability;
    private final IssueReportRepository issueReports;
    private final ConchIconRepository iconRepository;
    private final ConchIconService iconService;
    private final ConchOwnerRepository ownerRepository;
    private final ConchReadmeRepository readmeRepository;
    private final ConchReadmeService readmeService;
    private final ConchStorage storage;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public ConchCatalogService(
            ConchRepository repository,
            ConchAvailabilityRepository availability,
            IssueReportRepository issueReports,
            ConchIconRepository iconRepository,
            ConchIconService iconService,
            ConchOwnerRepository ownerRepository,
            ConchReadmeRepository readmeRepository,
            ConchReadmeService readmeService,
            ConchStorage storage,
            ObjectMapper objectMapper,
            Clock clock) {
        this.repository = repository;
        this.availability = availability;
        this.issueReports = issueReports;
        this.iconRepository = iconRepository;
        this.iconService = iconService;
        this.ownerRepository = ownerRepository;
        this.readmeRepository = readmeRepository;
        this.readmeService = readmeService;
        this.storage = storage;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public List<ConchSummary> list(boolean includeUnpublished) {
        Map<String, List<VersionRow>> grouped = group(repository.listForCatalog());
        Map<String, AvailabilityRow> flags = availability.all();
        Map<String, Long> pullInstances = repository.pullInstanceCounts();
        Map<String, Long> openIssues = issueReports.openCountsByConch();
        Map<String, String> icons = iconRepository.allHashes();
        Map<String, String> owners = ownerRepository.allOwners();
        Map<String, String> readmes = readmeRepository.allHashes();
        Map<String, ConchRepository.CallStats7d> callStats = repository.callStatsSince(clock.instant().minus(METRICS_WINDOW));
        List<ConchSummary> summaries = new ArrayList<>();
        for (List<VersionRow> rows : grouped.values()) {
            VersionRow current = singleCurrent(rows);
            if (current == null && !includeUnpublished) {
                continue;
            }
            VersionRow source = current != null ? current : highest(rows);
            Metadata doc = readMetadata(source);
            AvailabilityRow flag = flags.get(doc.conch());
            boolean disabled = flag != null && flag.disabled();
            McpPackageView.Projection mcp = doc.mcp();
            ConchRepository.CallStats7d stats = callStats.getOrDefault(doc.conch(), ConchRepository.CallStats7d.ZERO);
            String registeredOwner = owners.get(doc.conch());
            summaries.add(new ConchSummary(
                    doc.conch(),
                    current == null ? null : current.version(),
                    current != null,
                    doc.title(),
                    doc.description(),
                    ConchOwnerService.effectiveOwner(registeredOwner, doc.owner()),
                    registeredOwner != null && !registeredOwner.isBlank(),
                    doc.tags(),
                    doc.capabilityCount(),
                    latestPublishedAt(rows),
                    disabled,
                    disabled ? flag.disabledAt() : null,
                    disabled ? flag.disabledBy() : null,
                    disabled ? flag.disabledReason() : null,
                    pullTotal(rows),
                    pullInstances.getOrDefault(doc.conch(), 0L),
                    openIssues.getOrDefault(doc.conch(), 0L),
                    stats.calls(),
                    stats.failures(),
                    mcp.driver(),
                    mcp.upstream(),
                    mcp.snapshot(),
                    mcp.tools(),
                    doc.authUse(),
                    icons.get(doc.conch()),
                    readmes.get(doc.conch())));
        }
        summaries.sort(Comparator.comparing(ConchSummary::conch));
        return summaries;
    }

    public ConchDetail detail(String conch, boolean includeUnpublished) {
        return detail(conch, null, includeUnpublished);
    }

    public ConchDetail detail(String conch, String actor, boolean includeUnpublished) {
        List<VersionRow> rows = visibleRows(conch, includeUnpublished);
        VersionRow current = singleCurrent(rows);
        VersionRow source = current != null ? current : highest(rows);
        ConchDoc doc = readDoc(source);
        ConchRepository.CallStats7d stats = repository.callStatsSince(
                source.conch(), clock.instant().minus(METRICS_WINDOW));
        String iconSha256 = iconRepository.find(source.conch()).map(ConchIconRow::sha256).orElse(null);
        boolean canEditIcon = iconService.canEditIcon(source.conch(), actor, includeUnpublished);
        String registeredOwner = ownerRepository.find(source.conch()).map(ConchOwnerRow::ownerUsername).orElse(null);
        String readmeSha256 = readmeRepository.find(source.conch()).map(ConchReadmeRow::sha256).orElse(null);
        boolean canEditReadme = readmeService.canEditReadme(source.conch(), actor, includeUnpublished);
        return ConchDetail.from(
                doc,
                availability.find(source.conch()),
                pullTotal(rows),
                repository.pullInstanceCount(source.conch()),
                issueReports.countOpen(source.conch()),
                stats.calls(),
                stats.failures(),
                current != null,
                ConchOwnerService.effectiveOwner(registeredOwner, doc.owner()),
                registeredOwner != null && !registeredOwner.isBlank(),
                iconSha256,
                canEditIcon,
                readmeSha256,
                canEditReadme);
    }

    public List<ConchVersionItem> versions(String conch, boolean includeUnpublished) {
        List<VersionRow> rows = new ArrayList<>(visibleRows(conch, includeUnpublished));
        if (rows.isEmpty()) {
            throw notFound();
        }
        rows.sort(Comparator.comparing((VersionRow row) -> SemVer.parse(row.version())).reversed());
        Map<String, Long> byVersion = repository.pullInstanceCountsByVersion(conch);
        List<ConchVersionItem> items = new ArrayList<>();
        for (VersionRow row : rows) {
            List<ValidationIssue> warnings = warnings(row.validationJson());
            items.add(new ConchVersionItem(
                    row.version(),
                    row.status(),
                    row.uploadedBy(),
                    row.uploadedAt(),
                    row.publishedBy(),
                    row.publishedAt(),
                    row.current(),
                    warnings.size(),
                    warnings,
                    row.pullCount(),
                    byVersion.getOrDefault(row.version(), 0L)));
        }
        return items;
    }

    public byte[] yaml(String conch, String version, boolean includeUnpublished) {
        visibleRows(conch, includeUnpublished);
        VersionRow row = requireVersion(conch, version);
        return storage.readYaml(row.conch(), row.version());
    }

    public ConchDiff diff(String conch, String from, String to, boolean includeUnpublished) {
        visibleRows(conch, includeUnpublished);
        boolean fromBlank = from == null || from.isBlank();
        boolean toBlank = to == null || to.isBlank();
        if (fromBlank != toBlank) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, DIFF_NEEDS_BOTH_ENDS);
        }
        if (fromBlank) {
            List<VersionRow> ranked = new ArrayList<>(rowsOf(conch));
            ranked.sort(Comparator
                    .comparing((VersionRow row) -> SemVer.parse(row.version()), Comparator.reverseOrder())
                    .thenComparing(VersionRow::version, Comparator.reverseOrder()));
            if (ranked.size() < 2) {
                throw new ApiException(400, ReefErrorCode.INVALID_INPUT, DIFF_NEEDS_TWO_VERSIONS);
            }
            to = ranked.get(0).version();
            from = ranked.get(1).version();
        }
        ConchDoc oldDoc = readDoc(requireVersion(conch, from));
        ConchDoc newDoc = readDoc(requireVersion(conch, to));
        return ConchDiff.between(oldDoc, newDoc);
    }

    private VersionRow requireVersion(String conch, String version) {
        if (version == null || version.isBlank()) {
            throw ApiException.invalidInput();
        }
        SemVer parsed;
        try {
            parsed = SemVer.parse(version);
        } catch (IllegalArgumentException ex) {
            throw notFound();
        }
        return rowsOf(conch).stream()
                .filter(row -> row.version().equals(parsed.toString()))
                .findFirst()
                .orElseThrow(ConchCatalogService::notFound);
    }

    /**
     * 已经有版本、但没有 current，并且调用方不能看从未发布的包时，与不存在同一句 404。
     * 还没有任何版本行时交给调用方：版本列表是 404，对比仍是「至少需要两个版本才能对比」。
     * 已经有 current 的包仍返回全部版本行，包括更高的 {@code UPLOADED}。
     */
    private List<VersionRow> visibleRows(String conch, boolean includeUnpublished) {
        List<VersionRow> rows = rowsOf(conch);
        if (!rows.isEmpty() && !includeUnpublished && singleCurrent(rows) == null) {
            throw notFound();
        }
        return rows;
    }

    private List<VersionRow> rowsOf(String conch) {
        if (conch == null || conch.isBlank() || conch.length() > 128 || !ConchPaths.singleSegment(conch)) {
            throw notFound();
        }
        return repository.listByConch(conch);
    }

    private Metadata readMetadata(VersionRow row) {
        try {
            byte[] yaml = storage.readYaml(row.conch(), row.version());
            String hash = ConchHashes.sha256(yaml);
            Metadata cached = metadata.get(hash);
            if (cached != null) return cached;
            // 解析放在锁外，避免不同列表请求互相等待。
            ConchDoc doc = ConchParser.parse(new String(yaml, StandardCharsets.UTF_8));
            Metadata value = new Metadata(doc.conch(), doc.title(), doc.description(), doc.owner(), doc.tags(),
                    doc.actions().size(), McpPackageView.of(doc), AuthDependencies.authUse(doc));
            metadata.put(hash, value);
            return value;
        } catch (RuntimeException ex) {
            throw new ApiException(500, ReefErrorCode.INTERNAL, ReefErrorCode.INTERNAL.message());
        }
    }

    private ConchDoc readDoc(VersionRow row) {
        try {
            return ConchParser.parse(new String(storage.readYaml(row.conch(), row.version()), StandardCharsets.UTF_8));
        } catch (RuntimeException ex) {
            throw new ApiException(500, ReefErrorCode.INTERNAL, ReefErrorCode.INTERNAL.message());
        }
    }

    private List<ValidationIssue> warnings(String validationJson) {
        if (validationJson == null || validationJson.isBlank()) {
            return List.of();
        }
        try {
            List<ValidationIssue> warnings = objectMapper.readValue(validationJson, new TypeReference<List<ValidationIssue>>() {
            });
            return warnings == null ? List.of() : List.copyOf(warnings);
        } catch (IOException ex) {
            throw new ApiException(500, ReefErrorCode.INTERNAL, ReefErrorCode.INTERNAL.message());
        }
    }

    private static Map<String, List<VersionRow>> group(List<VersionRow> rows) {
        Map<String, List<VersionRow>> grouped = new LinkedHashMap<>();
        for (VersionRow row : rows) {
            grouped.computeIfAbsent(row.conch(), ignored -> new ArrayList<>()).add(row);
        }
        return grouped;
    }

    private static VersionRow singleCurrent(List<VersionRow> rows) {
        List<VersionRow> currents = rows.stream().filter(VersionRow::current).toList();
        if (currents.size() > 1) {
            throw new ApiException(500, ReefErrorCode.INTERNAL, ReefErrorCode.INTERNAL.message());
        }
        return currents.isEmpty() ? null : currents.get(0);
    }

    private static VersionRow highest(List<VersionRow> rows) {
        return rows.stream()
                .max(Comparator.comparing(row -> SemVer.parse(row.version())))
                .orElseThrow(ConchCatalogService::notFound);
    }

    private static long pullTotal(List<VersionRow> rows) {
        long total = 0;
        for (VersionRow row : rows) {
            total += row.pullCount();
        }
        return total;
    }

    private static Instant latestPublishedAt(List<VersionRow> rows) {
        Instant latest = null;
        for (VersionRow row : rows) {
            if (row.publishedAt() != null && (latest == null || row.publishedAt().isAfter(latest))) {
                latest = row.publishedAt();
            }
        }
        return latest;
    }

    private static ApiException notFound() {
        return new ApiException(404, ReefErrorCode.NOT_FOUND, ReefErrorCode.NOT_FOUND.message());
    }
}
