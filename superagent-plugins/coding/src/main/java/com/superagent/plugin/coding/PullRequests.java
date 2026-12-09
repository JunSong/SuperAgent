package com.superagent.plugin.coding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/** Opens the pull request (GitHub) or merge request (GitLab) for a pushed branch, as the task owner. */
final class PullRequests {

    static final String GITHUB = "github";
    static final String GITLAB = "gitlab";

    // Never follow a redirect with the token on: it would carry it to wherever the response points.
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json = new ObjectMapper();

    /**
     * Which of the owner's tokens may go to this remote: GitHub's only to github.com, GitLab's only to the exact site
     * that token was verified on; anything else gets none. Only over https.
     */
    static String connectorFor(String repo, String gitlabSite) {
        if (repo == null || !repo.strip().toLowerCase(java.util.Locale.ROOT).startsWith("https://")) {
            return null;
        }
        String host = Workspace.host(repo);
        if (host.equals("github.com")) {
            return GITHUB;
        }
        return gitlabSite != null && gitlabSite.equals(siteOf(repo)) ? GITLAB : null;
    }

    /** {@code https://host[:port]} of a remote. */
    static String siteOf(String repo) {
        URI u = URI.create(repo.strip());
        return "https://" + u.getHost().toLowerCase(java.util.Locale.ROOT) + (u.getPort() > 0 ? ":" + u.getPort() : "");
    }

    /** Returns the request's address; {@code connector} is what {@link #connectorFor} allowed for this remote. */
    String open(String connector, String repo, String token, String branch, String base, String title, String body)
            throws IOException {
        String path = Workspace.path(repo);
        return GITHUB.equals(connector) ? github(path, token, branch, base, title, body)
                : gitlab(siteOf(repo), path, token, branch, base, title, body);
    }

    private String github(String path, String token, String branch, String base, String title, String body) throws IOException {
        String payload = json.writeValueAsString(Map.of("title", title, "head", branch, "base", base, "body", body));
        JsonNode r = send(HttpRequest.newBuilder(URI.create("https://api.github.com/repos/" + path + "/pulls"))
                .header("Authorization", "Bearer " + token).header("Accept", "application/vnd.github+json")
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build());
        return r.path("html_url").asText();
    }

    private String gitlab(String site, String path, String token, String branch, String base, String title, String body)
            throws IOException {
        String project = URLEncoder.encode(path, StandardCharsets.UTF_8);
        String payload = json.writeValueAsString(Map.of("title", title, "source_branch", branch, "target_branch", base,
                "description", body, "remove_source_branch", true));
        JsonNode r = send(HttpRequest.newBuilder(URI.create(site + "/api/v4/projects/" + project + "/merge_requests"))
                .header("PRIVATE-TOKEN", token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build());
        return r.path("web_url").asText();
    }

    /**
     * The repository is there, readable with the owner's token, and has {@code branch} when one is named. Asked of its
     * host's API, the one merge requests are opened on: the control plane runs no git of its own.
     */
    void reachable(String connector, String repo, String token, String branch) {
        String path = Workspace.path(repo);
        String project, branchUrl;
        if (GITHUB.equals(connector)) {
            project = "https://api.github.com/repos/" + path;
            branchUrl = project + "/branches/";
        } else {
            project = siteOf(repo) + "/api/v4/projects/" + URLEncoder.encode(path, StandardCharsets.UTF_8);
            branchUrl = project + "/repository/branches/";
        }
        int found = status(project, connector, token);
        Integer hasBranch = found == 200 && branch != null
                ? status(branchUrl + URLEncoder.encode(branch, StandardCharsets.UTF_8), connector, token) : null;
        String problem = problem(repo, branch, found, hasBranch);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
    }

    /** What is wrong, in the owner's words, from the two answers (-1: no answer at all); null when nothing is. */
    static String problem(String repo, String branch, int project, Integer branchStatus) {
        if (project == -1) {
            return "连不上 " + siteOf(repo) + "：请确认这台服务器能访问它";
        }
        if (project == 401) {
            return "你授权的令牌在 " + siteOf(repo) + " 上不能用了：请到「连接」页更换（要带 api 和 write_repository 权限）";
        }
        if (project == 403 || project == 404) {
            return "读不到仓库 " + repo + "：请确认地址对、仓库存在，并且你授权的账号有权限访问";
        }
        if (project != 200) {
            return "检查仓库 " + repo + " 时出错（HTTP " + project + "），请稍后再试";
        }
        if (branchStatus != null && branchStatus == 404) {
            return "仓库 " + repo + " 里没有分支 " + branch;
        }
        return null;
    }

    private int status(String url, String connector, String token) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET();
        b = GITHUB.equals(connector) ? b.header("Authorization", "Bearer " + token).header("Accept", "application/vnd.github+json")
                : b.header("PRIVATE-TOKEN", token);
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException e) {
            org.slf4j.LoggerFactory.getLogger(PullRequests.class).info("checking {} failed: {}", url, e.toString());
            return -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    private JsonNode send(HttpRequest request) throws IOException {
        try {
            HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 300) {
                throw new IOException("HTTP " + resp.statusCode() + "：" + Git.tail(resp.body(), 400));
            }
            return json.readTree(resp.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }
}
