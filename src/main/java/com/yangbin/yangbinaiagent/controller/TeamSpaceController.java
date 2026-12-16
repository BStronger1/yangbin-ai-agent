package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.team.PublicSnapshotService;
import com.yangbin.yangbinaiagent.team.PublicSnapshotService.PublicSnapshotView;
import com.yangbin.yangbinaiagent.team.PublicSnapshotService.SnapshotTraceEntry;
import com.yangbin.yangbinaiagent.team.TeamSpaceService;
import com.yangbin.yangbinaiagent.team.TeamSpaceService.AccessDeniedException;
import com.yangbin.yangbinaiagent.team.TeamSpaceService.Role;
import com.yangbin.yangbinaiagent.team.TeamSpaceService.TeamSpace;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/ai")
public class TeamSpaceController {
    private final TeamSpaceService teamService;
    private final PublicSnapshotService snapshotService;

    public TeamSpaceController(TeamSpaceService teamService, PublicSnapshotService snapshotService) {
        this.teamService = teamService;
        this.snapshotService = snapshotService;
    }

    public record CreateTeamRequest(String name, double maxDailyUsd) {}
    public record MemberRequest(String userId, Role role) {}
    public record ShareAssetRequest(String kind, String title, double estimatedUsd) {}
    public record CreateSnapshotRequest(String title, String summary, Map<String, Object> metrics,
                                        List<SnapshotTraceEntry> traces, long ttlMinutes) {}

    private static void requireAuth() {
        try {
            UserContext.current();
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
    }

    @ModelAttribute
    public void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @GetMapping("/teams")
    public List<TeamSpace> listTeams() {
        requireAuth();
        return teamService.listMySpaces();
    }

    @PostMapping("/teams")
    public TeamSpace createTeam(@RequestBody CreateTeamRequest req) {
        requireAuth();
        try {
            return teamService.createSpace(req.name(), req.maxDailyUsd());
        } catch (IllegalArgumentException bad) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bad.getMessage());
        }
    }

    @PostMapping("/teams/{spaceId}/members")
    public TeamSpace setMember(@PathVariable String spaceId, @RequestBody MemberRequest req) {
        requireAuth();
        try {
            return teamService.setMemberRole(spaceId, req.userId(), req.role());
        } catch (AccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (NoSuchElementException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage());
        } catch (IllegalArgumentException bad) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bad.getMessage());
        }
    }

    @PostMapping("/teams/{spaceId}/assets")
    public TeamSpace shareAsset(@PathVariable String spaceId, @RequestBody ShareAssetRequest req) {
        requireAuth();
        try {
            return teamService.shareAsset(spaceId, req.kind(), req.title(), req.estimatedUsd());
        } catch (AccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalStateException quota) {
            throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, quota.getMessage());
        } catch (NoSuchElementException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage());
        }
    }

    @GetMapping("/snapshots")
    public List<PublicSnapshotView> listSnapshots() {
        requireAuth();
        return snapshotService.listMySnapshots();
    }

    @PostMapping("/snapshots/trace")
    public PublicSnapshotView createSnapshot(@RequestBody CreateSnapshotRequest req) {
        requireAuth();
        return snapshotService.createSnapshot(req.title(), req.summary(), req.metrics(), req.traces(), req.ttlMinutes());
    }

    @DeleteMapping("/snapshots/{token}")
    public Map<String, Object> revokeSnapshot(@PathVariable String token) {
        requireAuth();
        try {
            snapshotService.revoke(token);
            return Map.of("revoked", true, "token", token);
        } catch (AccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (NoSuchElementException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage());
        }
    }

    @GetMapping("/public/snapshots/{token}")
    public PublicSnapshotView viewPublicSnapshot(@PathVariable String token) {
        try {
            return snapshotService.getPublicSnapshot(token);
        } catch (NoSuchElementException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage());
        }
    }
}
