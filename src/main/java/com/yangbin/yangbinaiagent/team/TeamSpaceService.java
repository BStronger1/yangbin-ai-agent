package com.yangbin.yangbinaiagent.team;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.*;

/**
 * Lightweight multi-tenant Team Workspace RBAC (OWNER / EDITOR / VIEWER),
 * shared asset bindings, and pooled daily USD quota enforcement backed by CRC32 WAL.
 */
@Service
public class TeamSpaceService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RNG = new SecureRandom();

    public enum Role {
        VIEWER(1), EDITOR(2), OWNER(3);
        public final int level;
        Role(int level) { this.level = level; }
        public boolean allows(Role required) { return this.level >= required.level; }
    }

    public record SharedAsset(String assetId, String kind, String title, String addedBy, long addedAtMs) {}

    public record TeamSpace(String spaceId, String name, String ownerId, double maxDailyUsd, double spentUsd,
                            Map<String, Role> members, List<SharedAsset> assets, long createdAtMs, long updatedAtMs) {
        public TeamSpace {
            members = Map.copyOf(members);
            assets = List.copyOf(assets);
        }
    }

    private final AccountStorageRegistry.Namespace<TeamSpace> store;

    @Autowired
    public TeamSpaceService(AccountStorageRegistry registry) {
        this.store = registry.register("team-spaces", new WalSegmentedStore.Codec<>() {
            @Override
            public String encode(String owner, TeamSpace value) throws IOException {
                return JSON.writeValueAsString(new Envelope(owner, value));
            }

            @Override
            public TeamSpace decode(String owner, String json) throws IOException {
                var node = JSON.readTree(json);
                if (!owner.equals(node.path("owner").textValue())) throw new IOException("Foreign team frame");
                return JSON.treeToValue(node.required("value"), TeamSpace.class);
            }

            @Override
            public String key(TeamSpace value) { return value.spaceId(); }

            @Override
            public long timestampMs(TeamSpace value) { return value.updatedAtMs(); }
        }, 256);
    }

    private record Envelope(String owner, TeamSpace value) {}

    public static final class AccessDeniedException extends SecurityException {
        public AccessDeniedException(String msg) { super(msg); }
    }

    public TeamSpace createSpace(String name, double maxDailyUsd) {
        String actor = UserContext.current().id();
        String cleanName = Objects.requireNonNullElse(name, "").trim();
        if (cleanName.isBlank()) throw new IllegalArgumentException("团队名称不能为空");
        double quota = Math.max(0.1, Math.min(1000.0, maxDailyUsd <= 0 ? 10.0 : maxDailyUsd));
        String spaceId = "team-" + randomHex(8);
        long now = System.currentTimeMillis();
        var members = Map.of(actor, Role.OWNER);
        var space = new TeamSpace(spaceId, cleanName, actor, quota, 0.0, members, List.of(), now, now);
        store.open("admin").append(space);
        return space;
    }

    public List<TeamSpace> listMySpaces() {
        String actor = UserContext.current().id();
        return store.open("admin").records().stream()
                .filter(s -> s.members().containsKey(actor))
                .sorted(Comparator.comparingLong(TeamSpace::updatedAtMs).reversed())
                .toList();
    }

    public TeamSpace requireMember(String spaceId, Role minimumRole) {
        String actor = UserContext.current().id();
        var space = store.open("admin").get(spaceId)
                .orElseThrow(() -> new NoSuchElementException("团队空间不存在: " + spaceId));
        Role role = space.members().get(actor);
        if (role == null || !role.allows(minimumRole)) {
            throw new AccessDeniedException("权限不足，需要角色: " + minimumRole);
        }
        return space;
    }

    public TeamSpace setMemberRole(String spaceId, String targetUserId, Role role) {
        TeamSpace space = requireMember(spaceId, Role.OWNER);
        if (!UserContext.validId(targetUserId)) throw new IllegalArgumentException("无效成员账号标识");
        if (space.ownerId().equals(targetUserId) && role != Role.OWNER) {
            throw new IllegalArgumentException("不可降级空间创建者 OWNER");
        }
        var updatedMembers = new LinkedHashMap<>(space.members());
        updatedMembers.put(targetUserId, Objects.requireNonNull(role));
        var updated = new TeamSpace(
                space.spaceId(), space.name(), space.ownerId(), space.maxDailyUsd(), space.spentUsd(),
                updatedMembers, space.assets(), space.createdAtMs(), System.currentTimeMillis());
        store.open("admin").append(updated);
        return updated;
    }

    public TeamSpace shareAsset(String spaceId, String kind, String title, double estimatedUsd) {
        String actor = UserContext.current().id();
        TeamSpace space = requireMember(spaceId, Role.EDITOR);
        double delta = Math.max(0.0, estimatedUsd);
        if (space.spentUsd() + delta > space.maxDailyUsd() + 1e-9) {
            throw new IllegalStateException("超出团队共享每日 USD 配额上限: $" + space.maxDailyUsd());
        }
        String assetKind = Set.of("PROMPT", "WORKFLOW_DAG", "EVAL_SUITE").contains(kind) ? kind : "PROMPT";
        String cleanTitle = Objects.requireNonNullElse(title, "未命名资产").trim();
        var assets = new ArrayList<>(space.assets());
        assets.add(new SharedAsset("asset-" + randomHex(6), assetKind, cleanTitle, actor, System.currentTimeMillis()));
        var updated = new TeamSpace(
                space.spaceId(), space.name(), space.ownerId(), space.maxDailyUsd(),
                Math.round((space.spentUsd() + delta) * 10000.0) / 10000.0,
                space.members(), assets, space.createdAtMs(), System.currentTimeMillis());
        store.open("admin").append(updated);
        return updated;
    }

    private static String randomHex(int bytesLen) {
        byte[] buf = new byte[bytesLen];
        RNG.nextBytes(buf);
        StringBuilder sb = new StringBuilder(bytesLen * 2);
        for (byte b : buf) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
