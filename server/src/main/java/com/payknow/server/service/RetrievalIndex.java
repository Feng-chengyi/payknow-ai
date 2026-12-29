package com.payknow.server.service;

import com.payknow.server.RegexPatterns;
import com.payknow.server.config.SampleDataLoader;
import com.payknow.server.entity.ChunkEntity;
import com.payknow.server.mapper.ChunkMapper;
import com.payknow.server.security.UserPrincipal;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 三份独立不可变检索快照（PUBLIC / OPERATIONS / ALL），与 web/app.js:240-250 rebuild() 等价。
 *
 * <p>P2 关键设计：按角色从 Map 取用对应快照，绝不使用全局可变 visibilityTier 字段，
 * 因此 20 并发混合角色请求不会串层；每份快照基于各自的 chunk 集合独立计算 idf 与 knownCodes，
 * 保证低权限角色既看不到 ADMIN_ONLY 正文，也看不到其独有错误码（必须 handoff）。
 * 文档变更在事务 afterCommit 后原子替换整个 Map。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class RetrievalIndex implements ApplicationRunner {

    public static final String TIER_PUBLIC = "PUBLIC";
    public static final String TIER_OPERATIONS = "OPERATIONS";
    public static final String TIER_ALL = "ALL";

    private final ChunkMapper chunkMapper;
    private volatile Map<String, Snapshot> snapshots = initialSnapshots();

    public RetrievalIndex(ChunkMapper chunkMapper) {
        this.chunkMapper = chunkMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        rebuildFromDatabase();
    }

    /** 从数据库按固定顺序重建三份快照（启动预热与文档变更后调用）。 */
    public synchronized void rebuildFromDatabase() {
        List<VisibleChunk> visible = buildVisibleChunks(chunkMapper.findAllJoinedOrdered());
        List<ChunkSnapshot> all = visible.stream().map(VisibleChunk::chunk).toList();
        List<ChunkSnapshot> operations = filterByVisibility(visible,
                Set.of(DocumentAccessGuard.PUBLIC, DocumentAccessGuard.OPERATIONS));
        List<ChunkSnapshot> publicOnly = filterByVisibility(visible,
                Set.of(DocumentAccessGuard.PUBLIC));

        Map<String, Snapshot> next = new LinkedHashMap<>();
        next.put(TIER_PUBLIC, buildSnapshot(publicOnly));
        next.put(TIER_OPERATIONS, buildSnapshot(operations));
        next.put(TIER_ALL, buildSnapshot(all));
        this.snapshots = Collections.unmodifiableMap(next);
    }

    /** 按当前用户角色取对应快照；未认证时回落最小 PUBLIC 快照。 */
    public Snapshot snapshotFor(UserPrincipal user) {
        String tier = user == null ? TIER_PUBLIC : user.visibleScope();
        return snapshot(tier);
    }

    /** 按层级名取不可变快照，未知层级回落 PUBLIC。 */
    public Snapshot snapshot(String tier) {
        return snapshots.getOrDefault(tier == null ? TIER_PUBLIC : tier,
                snapshots.getOrDefault(TIER_PUBLIC, Snapshot.empty()));
    }

    /** 包级私有兼容入口：仅限同包内部调用，Controller/HTTP 路径必须使用 snapshotFor(UserPrincipal)。 */
    @Deprecated
    Snapshot snapshot() {
        return snapshot(TIER_ALL);
    }

    /** 由不可变片段列表构建单份快照（评测隔离快照复用同一套 IDF 公式）。 */
    public static Snapshot buildSnapshot(List<ChunkSnapshot> chunks) {
        Map<String, Integer> df = new LinkedHashMap<>();
        for (ChunkSnapshot chunk : chunks) {
            for (String token : chunk.tf().keySet()) {
                df.merge(token, 1, Integer::sum);
            }
        }
        int n = Math.max(chunks.size(), 1);
        Map<String, Double> idf = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : df.entrySet()) {
            idf.put(entry.getKey(), Math.log((n + 1.0) / (entry.getValue() + 1)) + 1);
        }
        Set<String> knownCodes = new LinkedHashSet<>();
        for (ChunkSnapshot chunk : chunks) {
            knownCodes.addAll(RegexPatterns.matchCodes(chunk.text()));
        }
        return new Snapshot(List.copyOf(chunks),
                Collections.unmodifiableMap(idf), Collections.unmodifiableSet(knownCodes));
    }

    /** 从文档名与正文直接构建一份内存快照（评测隔离用）。 */
    public static Snapshot buildFromDocs(List<SampleDataLoader.SampleDoc> docs, ChunkingService chunkingService) {
        List<ChunkSnapshot> chunks = new ArrayList<>();
        for (SampleDataLoader.SampleDoc doc : docs) {
            for (ChunkingService.ChunkDraft draft : chunkingService.split(doc.name(), doc.content())) {
                Map<String, Integer> tf = new LinkedHashMap<>();
                for (String token : Tokenizer.tokenize(draft.headingPath() + " " + draft.text())) {
                    tf.merge(token, 1, Integer::sum);
                }
                chunks.add(new ChunkSnapshot(doc.name(), draft.clause(), draft.headingPath(),
                        draft.text(), Collections.unmodifiableMap(tf)));
            }
        }
        return buildSnapshot(chunks);
    }

    private List<VisibleChunk> buildVisibleChunks(List<ChunkEntity> rows) {
        List<VisibleChunk> visible = new ArrayList<>(rows.size());
        for (ChunkEntity row : rows) {
            Map<String, Integer> tf = new LinkedHashMap<>();
            for (String token : Tokenizer.tokenize(row.getHeadingPath() + " " + row.getText())) {
                tf.merge(token, 1, Integer::sum);
            }
            ChunkSnapshot chunk = new ChunkSnapshot(row.getDocumentName(), row.getClause(),
                    row.getHeadingPath(), row.getText(), Collections.unmodifiableMap(tf));
            visible.add(new VisibleChunk(row.getVisibility(), chunk));
        }
        return visible;
    }

    private List<ChunkSnapshot> filterByVisibility(List<VisibleChunk> visible, Set<String> allowed) {
        List<ChunkSnapshot> filtered = new ArrayList<>();
        for (VisibleChunk item : visible) {
            if (allowed.contains(item.visibility())) {
                filtered.add(item.chunk());
            }
        }
        return filtered;
    }

    private static Map<String, Snapshot> initialSnapshots() {
        Map<String, Snapshot> next = new LinkedHashMap<>();
        next.put(TIER_PUBLIC, Snapshot.empty());
        next.put(TIER_OPERATIONS, Snapshot.empty());
        next.put(TIER_ALL, Snapshot.empty());
        return Collections.unmodifiableMap(next);
    }

    /** 带可见性标记的片段快照，仅用于构建阶段过滤，不进入对外 Snapshot。 */
    private record VisibleChunk(String visibility, ChunkSnapshot chunk) {
    }

    /** 不可变片段快照。 */
    public record ChunkSnapshot(String document, String clause, String headingPath, String text,
                                Map<String, Integer> tf) {
    }

    /** 不可变单档快照：chunks / idf / knownCodes 顺序稳定且线程安全。 */
    public record Snapshot(List<ChunkSnapshot> chunks, Map<String, Double> idf, Set<String> knownCodes) {
        public static Snapshot empty() {
            return new Snapshot(List.of(), Map.of(), Set.of());
        }
    }
}
