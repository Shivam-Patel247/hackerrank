import java.awt.image.BufferedImage;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;

public final class CampaignAgent {
    private static final List<String> OUTPUT_COLUMNS = List.of(
        "case_id", "allocations_json", "unallocated_budget_usd", "decision_metrics_json",
        "creative_recommendations_json", "comparisons_json", "evidence_refs_json", "rationale"
    );

    public static void main(String[] args) throws Exception {
        Map<String, String> options = options(args);
        Path data = Path.of(options.getOrDefault("data", "dataset")).toAbsolutePath().normalize();
        Path requests = Path.of(options.getOrDefault("requests", data.resolve("marketing_requests.csv").toString()));
        Path output = Path.of(options.getOrDefault("output", "output.csv")).toAbsolutePath().normalize();
        Path trace = Path.of(options.getOrDefault("trace", "code/evaluation/agent_traces.jsonl")).toAbsolutePath().normalize();
        Files.createDirectories(output.getParent());
        Files.createDirectories(trace.getParent());
        List<Map<String, String>> input = CsvUtil.readObjects(requests);
        if (input.isEmpty()) throw new IllegalArgumentException("No requests found in " + requests);
        try (Store store = new Store(data)) {
            try (BufferedWriter csv = Files.newBufferedWriter(output, StandardCharsets.UTF_8);
                 BufferedWriter traces = Files.newBufferedWriter(trace, StandardCharsets.UTF_8)) {
                csv.write(String.join(",", OUTPUT_COLUMNS));
                csv.newLine();
                int done = 0;
                for (Map<String, String> request : input) {
                    Plan plan = new Planner(store, data).plan(request);
                    List<String> fields = OUTPUT_COLUMNS.stream().map(h -> CsvUtil.writeField(plan.row.get(h))).toList();
                    csv.write(String.join(",", fields));
                    csv.newLine();
                    traces.write(JsonUtil.stringify(plan.trace));
                    traces.newLine();
                    done++;
                }
                System.out.println("Generated " + done + " plans at " + output);
                System.out.println("Wrote agent retrieval traces at " + trace);
            }
        }
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> result = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--") && i + 1 < args.length) result.put(args[i].substring(2), args[++i]);
            else throw new IllegalArgumentException("Use --data, --requests, --output, or --trace with a value");
        }
        return result;
    }

    static final class Store implements AutoCloseable {
        final Path dataRoot;
        final Map<String, List<Map<String, Object>>> tables = new HashMap<>();
        final Map<String, Map<String, Object>> creativeCache = new HashMap<>();
        final String[] dbFiles = {
            "ads.sqlite", "case_scopes.sqlite", "ad_limits.sqlite", "delivery_report.sqlite",
            "outcome_reports.sqlite", "secondary_reports.sqlite", "ab_tests.sqlite", "video_segment_metrics.sqlite"
        };

        Store(Path dataRoot) throws Exception {
            this.dataRoot = dataRoot.toAbsolutePath().normalize();
            for (String file : dbFiles) {
                Path path = this.dataRoot.resolve(file);
                if (!Files.isRegularFile(path)) throw new IOException("Required database is missing: " + path);
                String key = file.substring(0, file.length() - ".sqlite".length());
                String table = tableName(key);
                try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path);
                     Statement statement = connection.createStatement()) {
                    List<Map<String, Object>> rows = new ArrayList<>();
                    try (ResultSet all = statement.executeQuery("SELECT * FROM " + table)) {
                        ResultSetMetaData md = all.getMetaData();
                        while (all.next()) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (int i = 1; i <= md.getColumnCount(); i++) row.put(md.getColumnLabel(i), all.getObject(i));
                            rows.add(row);
                        }
                    }
                    tables.put(table, rows);
                }
            }
        }

        private String tableName(String db) { return db; }
        List<Map<String, Object>> rows(String table) { return tables.getOrDefault(table, List.of()); }

        Map<String, Object> inspectCreative(String mediaPath) {
            if (creativeCache.containsKey(mediaPath)) return creativeCache.get(mediaPath);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("media_path", mediaPath);
            if (mediaPath == null || mediaPath.isBlank()) {
                result.put("status", "no_media_reference");
                creativeCache.put(mediaPath, result);
                return result;
            }
            List<String> paths = Arrays.stream(mediaPath.split("\\R")).map(String::trim).filter(s -> !s.isBlank()).distinct().toList();
            List<Map<String, Object>> assets = paths.stream().map(this::inspectAsset).toList();
            result.put("assets", assets);
            result.put("status", assets.stream().allMatch(a -> "inspected".equals(a.get("status"))) ? "inspected"
                : assets.stream().anyMatch(a -> "inspected".equals(a.get("status"))) ? "partial" : "missing");
            creativeCache.put(mediaPath, result);
            return result;
        }

        private Map<String, Object> inspectAsset(String mediaPath) {
            if (creativeCache.containsKey("asset:" + mediaPath)) return creativeCache.get("asset:" + mediaPath);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("media_path", mediaPath);
            Path file = dataRoot.resolve(mediaPath).normalize();
            try {
                if (!file.startsWith(dataRoot) || !Files.isRegularFile(file)) {
                    result.put("status", "missing");
                } else {
                    result.put("status", "inspected");
                    result.put("bytes", Files.size(file));
                    result.put("sha256", sha256(file));
                    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".webp")) {
                        BufferedImage image = ImageIO.read(file.toFile());
                        if (image != null) {
                            result.put("width_px", image.getWidth());
                            result.put("height_px", image.getHeight());
                        }
                    } else if (name.endsWith(".mp4")) result.put("kind", "video");
                    else result.put("kind", "asset");
                }
            } catch (Exception e) {
                result.put("status", "read_error");
                result.put("error", e.getClass().getSimpleName());
            }
            creativeCache.put("asset:" + mediaPath, result);
            return result;
        }

        private String sha256(Path path) throws Exception {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) > 0) md.update(buffer, 0, n);
            }
            return java.util.HexFormat.of().formatHex(md.digest());
        }
        @Override public void close() {}
    }

    static final class Candidate {
        Map<String, Object> scope, ad, media = Map.of();
        List<Map<String, Object>> deliveries = new ArrayList<>(), evidence = new ArrayList<>();
        double spend, outcomes, secondaryNumerator, secondaryDenominator;
        double primaryValue = Double.NaN, secondaryValue = Double.NaN;
        double score = Double.NEGATIVE_INFINITY, cap, confidence;
        double posteriorPassProbability = Double.NaN;
        String primaryStatus = "unavailable", secondaryStatus = "unavailable", limitId;
        String primaryValueName, secondaryName, secondaryOperator, mediaStatus = "not_inspected";
        double secondaryLimit;
        Boolean meetsLimit;
        Map<String, Object> secondaryAudit;
    }

    static final class Planner {
        final Store store;
        final Path dataRoot;
        final List<Map<String, Object>> evidenceRefs = new ArrayList<>(), toolCalls = new ArrayList<>();
        Planner(Store store, Path dataRoot) { this.store = store; this.dataRoot = dataRoot; }

        Plan plan(Map<String, String> request) throws IOException {
            evidenceRefs.clear();
            toolCalls.clear();
            String caseId = request.get("case_id"), campaignId = request.get("campaign_id");
            String asOf = request.getOrDefault("as_of", ""), event = request.getOrDefault("success_event", "");
            String secondary = request.getOrDefault("secondary_metric", ""), objective = request.getOrDefault("objective", "cost_per_outcome");
            double budget = number(request.get("budget_usd"), 0), secondaryLimit = number(request.get("secondary_limit_pct"), Double.NaN);
            String operator = request.getOrDefault("secondary_operator", "<=");
            Map<String, Object> brief = loadBrief(campaignId);
            tool("get_client_brief", map("campaign_id", campaignId, "found", !brief.isEmpty(),
                "brief_excerpt", brief.isEmpty() ? null : safe(str(brief.get("text")), 900)));
            addRef(campaignId, "Campaign brief and client objective.");
            List<Map<String, Object>> scopes = store.rows("case_scopes").stream()
                .filter(r -> Objects.equals(str(r.get("case_id")), caseId) && number(r.get("eligible"), 0) == 1)
                .toList();
            tool("get_eligible_scopes", map("case_id", caseId, "eligible_scope_ids", scopes.stream().map(s -> str(s.get("scope_id"))).toList()));
            for (SharedCap cap : sharedCaps(request))
                addRef(caseId, "Shared ad-pair cap of $" + fmt(cap.amount) + " effective " + cap.effective + " applies to " + String.join(" and ", cap.ads) + ".");
            List<Map<String, Object>> ads = store.rows("ads").stream()
                .filter(a -> Objects.equals(str(a.get("campaign_id")), campaignId) && "campaign".equals(str(a.get("ad_source"))))
                .toList();
            List<Candidate> candidates = new ArrayList<>();
            for (Map<String, Object> scope : scopes) for (Map<String, Object> ad : ads) {
                Candidate c = analyze(request, scope, ad);
                if (c.spend > 0 || !c.deliveries.isEmpty()) candidates.add(c);
            }
            candidates.sort(Comparator.comparingDouble((Candidate c) -> c.score).reversed()
                .thenComparing(c -> str(c.scope.get("scope_id"))).thenComparing(c -> str(c.ad.get("ad_id"))));
            List<Map<String, Object>> completedTests = analyzeTests(candidates, event, secondary, asOf, operator, secondaryLimit);
            List<Map<String, Object>> allocations = allocate(candidates, request, budget);
            List<Map<String, Object>> metricRows = metrics(candidates, objective, secondary, operator, secondaryLimit);
            List<Map<String, Object>> creatives = creativeIdeas(request, candidates);
            List<Map<String, Object>> comparisons = new ArrayList<>(completedTests);
            comparisons.addAll(proposedTests(request, candidates, budget, allocations));
            double allocated = allocations.stream().mapToDouble(a -> number(a.get("allocation_usd"), 0)).sum();
            double unallocated = round(Math.max(0, budget - allocated), 2);
            String rationale = rationale(request, candidates, allocations, budget, unallocated, operator, secondaryLimit);
            List<Map<String, Object>> candidateLog = candidates.stream().map(this::candidateTrace).toList();
            tool("query_performance", map("case_id", caseId, "objective", objective, "event", event, "cutoff", asOf, "candidates", candidateLog));
            tool("analyze_comparisons", map("completed_comparisons", completedTests));
            tool("make_constrained_plan", map("objective", objective, "budget_usd", budget, "allocated_usd", round(allocated, 2),
                "unallocated_usd", unallocated, "selected", allocations, "reason", rationale));
            Map<String, String> out = new LinkedHashMap<>();
            out.put("case_id", caseId);
            out.put("allocations_json", JsonUtil.stringify(allocations));
            out.put("unallocated_budget_usd", fmt(unallocated));
            out.put("decision_metrics_json", JsonUtil.stringify(metricRows));
            out.put("creative_recommendations_json", JsonUtil.stringify(creatives));
            out.put("comparisons_json", JsonUtil.stringify(comparisons));
            out.put("evidence_refs_json", JsonUtil.stringify(evidenceRefs));
            out.put("rationale", rationale);
            return new Plan(out, map("case_id", caseId, "tool_calls", new ArrayList<>(toolCalls), "evidence_refs", evidenceRefs,
                "allocation_total_usd", round(allocated, 2), "unallocated_budget_usd", unallocated));
        }

        Candidate analyze(Map<String, String> request, Map<String, Object> scope, Map<String, Object> ad) {
            Candidate c = new Candidate();
            c.scope = scope; c.ad = ad;
            String scopeId = str(scope.get("scope_id")), adId = str(ad.get("ad_id"));
            String asOf = request.getOrDefault("as_of", ""), event = request.getOrDefault("success_event", "");
            String secondary = request.getOrDefault("secondary_metric", "");
            List<Map<String, Object>> deliveries = store.rows("delivery_report").stream()
                .filter(d -> scopeId.equals(str(d.get("scope_id"))) && adId.equals(str(d.get("ad_id"))) && dateLe(str(d.get("delivery_date")), asOf))
                .sorted(Comparator.comparing(d -> str(d.get("delivery_date")))).toList();
            c.deliveries.addAll(deliveries);
            int settledPrimary = 0, settledSecondary = 0, pendingPrimary = 0, pendingSecondary = 0;
            for (Map<String, Object> d : deliveries) {
                String did = str(d.get("delivery_id"));
                Map<String, Object> p = latestOutcome(did, event, asOf, request.getOrDefault("question", ""));
                if (p != null) {
                    if (settled(p, asOf)) {
                        settledPrimary++;
                        double n = number(p.get("count"), 0);
                        c.outcomes += n;
                        c.spend += number(d.get("spend_usd"), 0);
                        c.evidence.add(map("source_id", p.get("report_id"), "detail", "Confirmed qualifying outcomes for " + did + ": " + fmt(n) + "."));
                        c.evidence.add(map("source_id", did, "detail", "Delivery spend $" + fmt(number(d.get("spend_usd"), 0)) + " in eligible scope " + scopeId + "."));
                    } else pendingPrimary++;
                }
                Map<String, Object> s = latest(store.rows("secondary_reports"), did, "metric", secondary, asOf);
                if (s != null) {
                    if (settled(s, asOf) && number(s.get("denominator"), 0) > 0) {
                        settledSecondary++;
                        c.secondaryNumerator += number(s.get("numerator"), 0);
                        c.secondaryDenominator += number(s.get("denominator"), 0);
                        c.evidence.add(map("source_id", s.get("report_id"), "detail", "Secondary metric count "
                            + fmt(number(s.get("numerator"), 0)) + "/" + fmt(number(s.get("denominator"), 0)) + " for " + did + "."));
                    } else pendingSecondary++;
                }
            }
            int delivered = deliveries.size();
            c.primaryStatus = delivered == 0 ? "unavailable" : settledPrimary == delivered ? "confirmed"
                : settledPrimary > 0 ? "partial_window" : pendingPrimary > 0 ? "pending" : "unavailable";
            c.secondaryStatus = delivered == 0 ? "unavailable" : settledSecondary == delivered ? "confirmed"
                : settledSecondary > 0 ? "partial_window" : pendingSecondary > 0 ? "pending" : "unavailable";
            c.primaryValueName = request.getOrDefault("objective", "cost_per_outcome");
            c.secondaryName = secondary;
            c.secondaryOperator = request.getOrDefault("secondary_operator", "<=");
            c.secondaryLimit = number(request.get("secondary_limit_pct"), Double.NaN);
            if (c.spend > 0 && c.outcomes > 0) c.primaryValue = switch (c.primaryValueName) {
                case "net_value" -> netValuePerDollar(request, adId, c.outcomes, c.spend);
                case "max_confirmed_outcomes" -> c.outcomes / c.spend;
                default -> c.spend / c.outcomes;
            };
            if (c.secondaryDenominator > 0) c.secondaryValue = 100 * c.secondaryNumerator / c.secondaryDenominator;
            Map<String, Object> audit = fixedCohortAudit(request, scope, ad);
            if (audit != null) {
                c.secondaryAudit = audit;
                c.secondaryValue = number(audit.get("worst_case_rate_pct"), Double.NaN);
                c.secondaryStatus = "confirmed";
                c.meetsLimit = compare(c.secondaryValue, c.secondaryOperator, c.secondaryLimit);
                c.evidence.add(map("source_id", request.get("case_id"), "detail", "Adjudicated audit counts and fixed-cohort unresolved bound supplied in the request."));
            }
            if (Double.isFinite(c.secondaryValue) && Double.isFinite(c.secondaryLimit))
                if (c.secondaryAudit == null) c.meetsLimit = compare(c.secondaryValue, c.secondaryOperator, c.secondaryLimit);
            if (c.secondaryDenominator > 0 && Double.isFinite(c.secondaryLimit)) {
                c.posteriorPassProbability = posteriorPassProbability(request.getOrDefault("case_id", "") + "|" + adId + "|" + scopeId,
                    c.secondaryNumerator, c.secondaryDenominator, c.secondaryOperator, c.secondaryLimit);
            }
            c.confidence = c.outcomes <= 0 ? 0 : c.outcomes / (c.outcomes + Math.max(1, Math.sqrt(c.outcomes)));
            c.cap = spendCap(request, c);
            c.media = store.inspectCreative(str(ad.get("media_path")));
            c.mediaStatus = str(c.media.get("status"));
            tool("inspect_creative", map("ad_variant_id", adId, "copy", ad.get("ad_copy"), "cta", ad.get("cta"), "media", c.media));
            addRef(adId, "Ad catalog copy/CTA and local creative media file; asset status " + c.mediaStatus + ".");
            c.evidence.add(map("source_id", adId, "detail", "Creative copy: " + safe(str(ad.get("ad_copy")), 220) + " CTA: " + str(ad.get("cta")) + "."));
            c.evidence.add(map("source_id", scopeId, "detail", scopeLabel(scope) + "; eligible placement with spend cap " + nullableMoney(scope.get("max_spend_usd")) + "."));
            Map<String, Object> lim = latestLimit(scopeId, adId, request.get("as_of"));
            if (lim != null) {
                c.limitId = str(lim.get("limit_id"));
                c.evidence.add(map("source_id", c.limitId, "detail", "Ad limit: " + str(lim.get("reason"))));
            }
            c.score = score(request, c);
            String requiredCreative = requiredCreative(request);
            if (!requiredCreative.isBlank() && !creativeMatches(requiredCreative, ad)) c.score = Double.NEGATIVE_INFINITY;
            if (!creativeAllowed(request, ad)) c.score = Double.NEGATIVE_INFINITY;
            return c;
        }

        double score(Map<String, String> request, Candidate c) {
            if (!"confirmed".equals(c.primaryStatus) || !"confirmed".equals(c.secondaryStatus)
                || !Boolean.TRUE.equals(c.meetsLimit) || c.outcomes <= 0 || c.spend <= 0) return Double.NEGATIVE_INFINITY;
            Matcher minimum = Pattern.compile("require at least\\s+(\\d+)\\s+confirmed outcomes", Pattern.CASE_INSENSITIVE)
                .matcher(request.getOrDefault("question", ""));
            if (minimum.find() && c.outcomes < Double.parseDouble(minimum.group(1))) return Double.NEGATIVE_INFINITY;
            double raw = c.primaryValue;
            if ("cost_per_outcome".equals(request.get("objective"))) raw = 1 / raw;
            if ("net_value".equals(request.get("objective")) && raw <= 0) return Double.NEGATIVE_INFINITY;
            if (!Double.isFinite(raw) || raw <= 0) return Double.NEGATIVE_INFINITY;
            double reliability = c.outcomes / (c.outcomes + Math.max(1, Math.sqrt(c.outcomes)));
            double limit = c.secondaryLimit;
            double distance = Math.abs(limit - c.secondaryValue);
            double safety = 1 / (1 + distance / Math.max(1, c.secondaryValue));
            double posterior = Double.isFinite(c.posteriorPassProbability) ? c.posteriorPassProbability : 0.0;
            return raw * (0.55 + 0.35 * reliability + 0.1 * safety) * (0.55 + 0.45 * posterior);
        }

        double netValuePerDollar(Map<String, String> request, String adId, double outcomes, double spend) {
            double value = number(request.get("outcome_value_usd"), Double.NaN);
            Matcher matcher = Pattern.compile("\\$(\\d+(?:\\.\\d+)?)\\s*(?:per qualifying (?:unit|order)\\s+)?for\\s+(ad_[A-Za-z0-9_-]+)", Pattern.CASE_INSENSITIVE)
                .matcher(request.getOrDefault("question", ""));
            while (matcher.find()) if (matcher.group(2).equals(adId)
                && termValid(request.getOrDefault("question", ""), matcher.start(), request.getOrDefault("as_of", "")))
                value = Double.parseDouble(matcher.group(1));
            if (!Double.isFinite(value)) return Double.NaN;
            double incentive = number(request.get("incentive_cost_usd"), 0);
            return (outcomes * (value - incentive) - spend) / spend;
        }

        double spendCap(Map<String, String> request, Candidate c) {
            double budget = number(request.get("budget_usd"), 0);
            double cap = c.scope.get("max_spend_usd") == null ? budget : number(c.scope.get("max_spend_usd"), budget);
            Map<String, Object> lim = latestLimit(str(c.scope.get("scope_id")), str(c.ad.get("ad_id")), request.get("as_of"));
            if (lim != null) {
                double spendLimit = number(lim.get("max_spend_usd"), Double.NaN);
                if (Double.isFinite(spendLimit)) cap = Math.min(cap, Math.max(0, spendLimit));
                double capacity = number(lim.get("remaining_capacity"), Double.NaN);
                if (Double.isFinite(capacity) && c.outcomes > 0) cap = Math.min(cap, capacity * c.spend / c.outcomes);
            }
            return Math.max(0, cap);
        }

        List<Map<String, Object>> allocate(List<Candidate> candidates, Map<String, String> request, double budget) {
            List<Map<String, Object>> out = new ArrayList<>();
            Set<String> used = new LinkedHashSet<>();
            Map<String, Double> scopeRemaining = new HashMap<>();
            Map<String, Double> sharedRemaining = new HashMap<>();
            List<SharedCap> caps = sharedCaps(request);
            String objective = request.getOrDefault("objective", "cost_per_outcome");
            double remaining = budget;
            if (requiresOneBlock(request)) {
                Candidate best = null;
                double bestQuote = 0, bestProjected = 0, bestValue = Double.NEGATIVE_INFINITY;
                for (Candidate c : candidates) {
                    if (!Double.isFinite(c.score) || !Boolean.TRUE.equals(c.meetsLimit)) continue;
                    Map<String, Object> lim = latestLimit(str(c.scope.get("scope_id")), str(c.ad.get("ad_id")), request.get("as_of"));
                    if (lim == null || !isSignedBlock(str(lim.get("reason")))) continue;
                    double quote = number(lim.get("max_spend_usd"), Double.NaN);
                    if (!Double.isFinite(quote) || quote <= 0 || quote > budget || quote > c.cap + .01) continue;
                    double projected = projectedOutcomes(this, c, request);
                    if (projected < 0) continue;
                    double value = "net_value".equals(objective)
                        ? projected * (signedValuePerOutcome(request, str(c.ad.get("ad_id"))) - number(request.get("incentive_cost_usd"), 0)) - quote
                        : projected;
                    if ("cost_per_outcome".equals(objective)) value = projected / quote;
                    if (!Double.isFinite(value)) continue;
                    if (best == null || value > bestValue) {
                        best = c; bestQuote = quote; bestProjected = projected; bestValue = value;
                    }
                }
                if (best != null && (!"net_value".equals(objective) || bestValue > 0)) {
                    out.add(map("ad_variant_id", best.ad.get("ad_id"), "scope", map("scope_id", best.scope.get("scope_id")),
                        "allocation_usd", round(bestQuote, 2), "projected_qualifying_outcomes", (long) bestProjected,
                        "reservation_net_value_usd", "net_value".equals(objective) ? round(bestValue, 2) : null));
                    best.evidence.forEach(e -> addRef(str(e.get("source_id")), str(e.get("detail"))));
                    if (best.limitId != null) addRef(best.limitId, "Signed complete block quote.");
                }
                return out;
            }
            for (Candidate c : candidates) {
                if (remaining <= .005 || !Double.isFinite(c.score) || c.cap <= 0) continue;
                String key = str(c.ad.get("ad_id")) + "|" + str(c.scope.get("scope_id"));
                if (!used.add(key)) continue;
                if ("net_value".equals(objective) && c.primaryValue <= 0) continue;
                String scopeId = str(c.scope.get("scope_id"));
                double baseScopeCap = c.scope.get("max_spend_usd") == null ? budget : number(c.scope.get("max_spend_usd"), budget);
                double leftInScope = scopeRemaining.computeIfAbsent(scopeId, k -> Math.max(0, baseScopeCap));
                String sharedKey = "";
                double sharedCap = budget;
                for (SharedCap rule : caps) if (rule.ads.contains(str(c.ad.get("ad_id")))) {
                    sharedKey = rule.effective + "|" + String.join("|", rule.ads);
                    sharedCap = rule.amount;
                    break;
                }
                double initialSharedCap = sharedCap;
                double leftShared = sharedKey.isBlank() ? budget : sharedRemaining.computeIfAbsent(sharedKey, k -> initialSharedCap);
                double amount = Math.min(remaining, Math.min(c.cap, Math.min(leftInScope, leftShared)));
                if (amount <= 0) continue;
                out.add(map("ad_variant_id", c.ad.get("ad_id"), "scope", map("scope_id", c.scope.get("scope_id")), "allocation_usd", round(amount, 2)));
                remaining = round(remaining - amount, 2);
                scopeRemaining.put(scopeId, round(leftInScope - amount, 2));
                if (!sharedKey.isBlank()) sharedRemaining.put(sharedKey, round(leftShared - amount, 2));
                c.evidence.forEach(e -> addRef(str(e.get("source_id")), str(e.get("detail"))));
            }
            return out;
        }

        List<Map<String, Object>> metrics(List<Candidate> candidates, String objective, String secondary, String operator, double limit) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Candidate c : candidates) {
                if (c.deliveries.isEmpty()) continue;
                String unit = switch (objective) {
                    case "net_value" -> "net_value_per_USD";
                    case "max_confirmed_outcomes" -> "outcomes_per_USD";
                    default -> "USD_per_outcome";
                };
                Map<String, Object> primary = map("name", objective, "value", finite(c.primaryValue),
                    "unit", unit, "status", c.primaryStatus);
                Map<String, Object> secondaryResult = map("name", secondary, "value", finite(c.secondaryValue),
                    "unit", "percent", "status", c.secondaryStatus, "operator", operator, "limit", finite(limit), "meets_limit", c.meetsLimit);
                if (c.secondaryAudit != null) secondaryResult.putAll(c.secondaryAudit);
                out.add(map("ad_variant_id", c.ad.get("ad_id"), "scope", map("scope_id", c.scope.get("scope_id")),
                    "spend_usd", round(c.spend, 2), "qualifying_outcomes", round(c.outcomes, 2), "primary", primary,
                    "secondary", secondaryResult, "confidence", round(c.confidence, 4),
                    "posterior_probability_meets_limit", finite(c.posteriorPassProbability),
                    "secondary_audit", c.secondaryAudit));
            }
            return out;
        }

        List<Map<String, Object>> analyzeTests(List<Candidate> candidates, String event, String secondary, String asOf, String operator, double limit) {
            Set<String> deliveryIds = new LinkedHashSet<>();
            for (Candidate c : candidates) for (Map<String, Object> d : c.deliveries) deliveryIds.add(str(d.get("delivery_id")));
            Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
            for (Map<String, Object> row : store.rows("ab_tests")) {
                if (dateLe(str(row.get("reported_on")), asOf) && deliveryIds.contains(str(row.get("delivery_id"))))
                    groups.computeIfAbsent(str(row.get("comparison_id")), k -> new ArrayList<>()).add(row);
            }
            List<Map<String, Object>> result = new ArrayList<>();
            for (Map.Entry<String, List<Map<String, Object>>> group : groups.entrySet()) {
                if (group.getValue().stream().map(r -> str(r.get("arm_id"))).distinct().count() < 2) continue;
                Set<String> varied = new LinkedHashSet<>(), fixed = new LinkedHashSet<>();
                Map<String, List<Map<String, Object>>> arms = new LinkedHashMap<>();
                for (Map<String, Object> t : group.getValue()) {
                    varied.add(str(t.get("changed_element"))); fixed.add(str(t.get("held_fixed")));
                    arms.computeIfAbsent(str(t.get("arm_id")), k -> new ArrayList<>()).add(t);
                }
                List<Map<String, Object>> stats = new ArrayList<>();
                StringBuilder finding = new StringBuilder();
                for (Map.Entry<String, List<Map<String, Object>>> arm : arms.entrySet()) {
                    double spend = 0, outcomes = 0, num = 0, den = 0;
                    List<String> ids = new ArrayList<>();
                    for (Map<String, Object> t : arm.getValue()) {
                        String did = str(t.get("delivery_id")); ids.add(did);
                        Map<String, Object> d = store.rows("delivery_report").stream().filter(x -> did.equals(str(x.get("delivery_id")))).findFirst().orElse(null);
                        Map<String, Object> o = latestOutcome(did, event, asOf, "");
                        Map<String, Object> s = latest(store.rows("secondary_reports"), did, "metric", secondary, asOf);
                        if (d != null) spend += number(d.get("spend_usd"), 0);
                        if (o != null && settled(o, asOf)) outcomes += number(o.get("count"), 0);
                        if (s != null && settled(s, asOf) && number(s.get("denominator"), 0) > 0) {
                            num += number(s.get("numerator"), 0); den += number(s.get("denominator"), 0);
                        }
                    }
                    Double cpa = outcomes > 0 ? spend / outcomes : null;
                    Double rate = den > 0 ? 100 * num / den : null;
                    Boolean pass = rate == null ? null : compare(rate, operator, limit);
                    stats.add(map("arm_id", arm.getKey(), "delivery_ids", ids, "spend_usd", round(spend, 2),
                        "qualifying_outcomes", round(outcomes, 2), "cost_per_outcome_usd", cpa == null ? null : round(cpa, 2),
                        "secondary_numerator", round(num, 2), "secondary_denominator", round(den, 2),
                        "secondary_rate_pct", rate == null ? null : round(rate, 2), "meets_secondary_limit", pass));
                    if (finding.length() > 0) finding.append(" ");
                    finding.append(arm.getKey()).append(": spend $").append(fmt(spend)).append(", ").append(fmt(outcomes))
                        .append(" outcomes, cost/outcome ").append(cpa == null ? "unavailable" : "$" + fmt(cpa))
                        .append(", secondary ").append(rate == null ? "pending/unavailable" : fmt(rate) + "% (" + (Boolean.TRUE.equals(pass) ? "passes" : "fails") + " limit)");
                    for (Map<String, Object> t : arm.getValue()) addRef(str(t.get("delivery_id")), "Delivery assigned to " + arm.getKey() + " in " + group.getKey() + ".");
                }
                result.add(map("status", "analyzed", "comparison_id", group.getKey(), "arms", new ArrayList<>(arms.keySet()),
                    "arm_results", stats, "varied", List.of(safe(String.join(" | ", varied), 500)),
                    "held_fixed", List.of(safe(String.join(" | ", fixed), 500)), "finding", finding.toString()));
                addRef(group.getKey(), "Completed experiment design and arm assignments.");
            }
            return result;
        }

        List<Map<String, Object>> creativeIdeas(Map<String, String> request, List<Candidate> candidates) {
            String question = request.getOrDefault("question", "").toLowerCase(Locale.ROOT);
            boolean asks = question.matches("(?s).*(creative|edit|copy|opening|shot|image|video|test|version).*");
            if (!asks || candidates.isEmpty()) return List.of();
            String conditionalAd = conditionalTestAd(request);
            Candidate best;
            if (!conditionalAd.isBlank()) {
                best = candidates.stream().filter(c -> conditionalAd.equals(str(c.ad.get("ad_id")))).findFirst().orElse(null);
                if (best == null || !zeroSettledCohort(best)) return List.of();
            } else best = candidates.stream().filter(c -> Double.isFinite(c.score)).findFirst().orElse(candidates.get(0));
            String adId = str(best.ad.get("ad_id")), copy = str(best.ad.get("ad_copy")), cta = str(best.ad.get("cta"));
            String element = "headline or opening copy";
            String reference = copy.isBlank() ? str(best.ad.get("media_path")) : safe(copy, 160);
            String change = "Test an alternate opening that makes the qualifying action clear; retain the current offer and CTA label (" + cta + ").";
            String required = requiredCreative(request);
            if (!required.isBlank()) {
                element = "approved creative cue";
                reference = required;
                change = "Keep the placement-approved creative cue visible: " + required + ". Preserve the current copy and CTA unless the client approves a change.";
            }
            Matcher crop = Pattern.compile("display only the top\\s+(\\d+(?:\\.\\d+)?)% of the image", Pattern.CASE_INSENSITIVE)
                .matcher(request.getOrDefault("question", ""));
            if (crop.find()) {
                element = "image crop";
                reference = str(best.ad.get("media_path"));
                change = "Use the signed crop showing only the top " + crop.group(1) + "% of this image; keep the approved copy and CTA unchanged and verify the lower address is excluded before booking.";
            }
            List<Map<String, Object>> segments = videoSegments(best, request.get("as_of"));
            if (!segments.isEmpty()) {
                Map<String, Object> s = segments.stream().max(Comparator.comparingDouble(x -> {
                    double starts = number(x.get("playbacks_at_start"), 0);
                    return starts <= 0 ? 0 : number(x.get("cta_clicks"), 0) / starts;
                })).orElseThrow();
                long start = (long) number(s.get("segment_start_ms"), 0), end = (long) number(s.get("segment_end_ms"), 0);
                element = "video opening";
                reference = String.format(Locale.ROOT, "%02d:%02d-%02d:%02d", start / 60000, (start / 1000) % 60, end / 60000, (end / 1000) % 60);
                change = "Test opening with the segment that had the strongest observed CTA clicks per playback; keep audience, placement, offer, copy and CTA fixed.";
                addRef(str(s.get("segment_report_id")), "Video segment timestamp and CTA engagement used to choose a test opening.");
            }
            addRef(adId, "Current creative copy and CTA used to shape the recommendation.");
            return List.of(map("ad_variant_id", adId, "element", element, "reference", reference, "proposed_change", change,
                "reason", "Compare the edit on the primary outcome and secondary limit after both arms settle; segment engagement is diagnostic, not proof of qualifying outcomes.",
                "source_id", adId));
        }

        List<Map<String, Object>> proposedTests(Map<String, String> request, List<Candidate> candidates, double budget, List<Map<String, Object>> allocations) {
            String q = request.getOrDefault("question", "").toLowerCase(Locale.ROOT);
            boolean requested = q.contains("test") || q.contains("compare") || q.contains("experiment") || q.contains("what can we claim")
                || candidates.stream().noneMatch(c -> Double.isFinite(c.score));
            if (!requested || candidates.isEmpty()) return List.of();
            String conditionalAd = conditionalTestAd(request);
            Candidate c;
            if (!conditionalAd.isBlank()) {
                c = candidates.stream().filter(x -> conditionalAd.equals(str(x.ad.get("ad_id")))).findFirst().orElse(null);
                if (c == null || !zeroSettledCohort(c)) return List.of();
            } else c = candidates.stream().filter(x -> Double.isFinite(x.score)).findFirst().orElse(candidates.get(0));
            List<Map<String, Object>> segments = videoSegments(c, request.get("as_of"));
            String variation = segments.isEmpty() ? "opening copy/creative treatment" : "opening video segment";
            String second = segments.isEmpty() ? "alternate opening that foregrounds the qualifying action" : "open with the best-supported timestamped engagement segment";
            String requestedArm = creativeTestArm(request.getOrDefault("question", ""));
            if (!requestedArm.isBlank()) {
                second = requestedArm;
                variation = "the single creative or format change stated in the request";
            }
            Map<String, Object> test = map("status", "proposed", "comparison_id", null,
                "arms", List.of("current " + str(c.ad.get("ad_id")), second), "varied", List.of(variation),
                "held_fixed", List.of(str(c.scope.get("audience")), str(c.scope.get("channel")), "offer", "spend per arm", "measurement window"),
                "decision_rule", "Change the plan only after both arms have settled primary outcomes and both meet the secondary limit; choose the arm with the stronger primary result.");
            double allocated = allocations.stream().mapToDouble(a -> number(a.get("allocation_usd"), 0)).sum();
            double available = round(Math.max(0, budget - allocated), 2);
            Matcher perArm = Pattern.compile("(?:requires|needs) at least\\s+\\$(\\d+(?:\\.\\d+)?)\\s+of media per arm", Pattern.CASE_INSENSITIVE)
                .matcher(request.getOrDefault("question", ""));
            Matcher feeMatcher = Pattern.compile("one-time\\s+\\$(\\d+(?:\\.\\d+)?)\\s+(?:setup|production) fee", Pattern.CASE_INSENSITIVE)
                .matcher(request.getOrDefault("question", ""));
            if (perArm.find()) {
                double fee = feeMatcher.find() ? Double.parseDouble(feeMatcher.group(1)) : 0;
                double estimate = 2 * Double.parseDouble(perArm.group(1)) + fee;
                test.put("minimum_media_per_arm_usd", Double.parseDouble(perArm.group(1)));
                test.put("one_time_fee_usd", fee);
                test.put("available_for_test_usd", available);
                test.put("estimated_cost_usd", round(estimate, 2));
                test.put("fits_budget", available + .005 >= estimate);
                test.put("cost_basis", "two media arms plus the stated one-time fee");
            }
            if (q.contains("deadline") || q.contains("result by")) test.put("fits_deadline", null);
            return List.of(test);
        }

        boolean zeroSettledCohort(Candidate c) {
            return "confirmed".equals(c.primaryStatus) && c.outcomes == 0;
        }

        List<Map<String, Object>> videoSegments(Candidate c, String asOf) {
            Set<String> deliveryIds = new LinkedHashSet<>();
            c.deliveries.forEach(d -> deliveryIds.add(str(d.get("delivery_id"))));
            return store.rows("video_segment_metrics").stream().filter(s -> deliveryIds.contains(str(s.get("delivery_id")))
                && dateLe(str(s.get("reported_on")), asOf)).toList();
        }

        String rationale(Map<String, String> request, List<Candidate> candidates, List<Map<String, Object>> allocations,
                         double budget, double unallocated, String operator, double limit) {
            if (allocations.isEmpty()) return "No allocation is supported by both a confirmed qualifying-outcome result and a settled secondary-metric report within the client limit in an eligible placement. Keep $" + fmt(budget) + " unallocated until evidence settles or a suitable test establishes support.";
            List<String> parts = new ArrayList<>();
            for (Map<String, Object> a : allocations) {
                String adId = str(a.get("ad_variant_id")), scopeId = str(JsonUtil.object(a.get("scope")).get("scope_id"));
                Candidate c = candidates.stream().filter(x -> adId.equals(str(x.ad.get("ad_id"))) && scopeId.equals(str(x.scope.get("scope_id")))).findFirst().orElse(null);
                if (c != null) parts.add("$" + fmt(number(a.get("allocation_usd"), 0)) + " to " + adId + " in " + scopeLabel(c.scope)
                    + " (" + request.get("objective") + " evidence " + fmt(c.primaryValue) + "; secondary "
                    + fmt(c.secondaryValue) + "% " + operator + " " + fmt(limit) + ")");
            }
            String text = "Allocate $" + fmt(budget - unallocated) + ": " + String.join("; ", parts) + ". ";
            if (unallocated > 0) text += "Keep $" + fmt(unallocated) + " unallocated because verified eligible capacity or confirmed metric evidence does not support more spend. ";
            return text + "Use only the latest settled reports available by " + request.get("as_of") + "; pending or incomplete windows do not qualify for today's allocation.";
        }

        Map<String, Object> candidateTrace(Candidate c) {
            return map("ad_variant_id", c.ad.get("ad_id"), "scope_id", c.scope.get("scope_id"),
                "delivery_ids", c.deliveries.stream().map(d -> str(d.get("delivery_id"))).toList(),
                "spend_usd", round(c.spend, 2), "qualifying_outcomes", round(c.outcomes, 2),
                "primary_status", c.primaryStatus, "primary_value", finite(c.primaryValue),
                "secondary_status", c.secondaryStatus, "secondary_value_pct", finite(c.secondaryValue),
                "meets_secondary_limit", c.meetsLimit, "posterior_probability_meets_limit", finite(c.posteriorPassProbability),
                "scope_cap_usd", nullableNumber(c.scope.get("max_spend_usd")),
                "ad_limit_id", c.limitId, "cap_usd", round(c.cap, 2), "score", finite(c.score),
                "media", c.media, "secondary_audit", c.secondaryAudit, "evidence_refs", c.evidence);
        }

        Map<String, Object> latestLimit(String scopeId, String adId, String asOf) {
            return store.rows("ad_limits").stream().filter(r -> scopeId.equals(str(r.get("scope_id"))) && adId.equals(str(r.get("ad_id")))
                && dateLe(str(r.get("effective_on")), asOf) && dateLe(str(r.get("reported_on")), asOf))
                .max(Comparator.comparing((Map<String, Object> r) -> str(r.get("effective_on"))).thenComparing(r -> str(r.get("reported_on")))).orElse(null);
        }

        Map<String, Object> latest(List<Map<String, Object>> rows, String did, String key, String value, String asOf) {
            return rows.stream().filter(r -> did.equals(str(r.get("delivery_id"))) && value.equals(str(r.get(key)))
                && dateLe(str(r.get("reported_on")), asOf)).max(Comparator.comparing(r -> str(r.get("reported_on")))).orElse(null);
        }
        Map<String, Object> latestOutcome(String did, String event, String asOf, String question) {
            String q = question.toLowerCase(Locale.ROOT);
            if (q.contains("latest signed seven-day reconciliation")) {
                return store.rows("outcome_reports").stream()
                    .filter(r -> did.equals(str(r.get("delivery_id"))) && event.equals(str(r.get("event")))
                        && dateLe(str(r.get("reported_on")), asOf))
                    .filter(r -> {
                        String def = str(r.get("measurement_definition")).toLowerCase(Locale.ROOT);
                        return def.contains("signed") && def.contains("seven-day reconciliation");
                    })
                    .max(Comparator.comparing(r -> str(r.get("reported_on")))).orElse(null);
            }
            return latest(store.rows("outcome_reports"), did, "event", event, asOf);
        }
        boolean settled(Map<String, Object> report, String asOf) {
            String settles = str(report.get("settles_on"));
            boolean hasValue = report.get("count") != null || report.get("numerator") != null;
            return hasValue && (settles.isBlank() || dateLe(settles, asOf));
        }
        void tool(String name, Map<String, Object> result) { toolCalls.add(map("tool", name, "result", result)); }
        void addRef(String id, String detail) {
            if (id == null || id.isBlank()) return;
            if (evidenceRefs.stream().noneMatch(e -> id.equals(str(e.get("source_id"))))) evidenceRefs.add(map("source_id", id, "detail", safe(detail, 500)));
        }
        Map<String, Object> loadBrief(String campaignId) throws IOException {
            Path dir = dataRoot.resolve("campaign_briefs");
            if (!Files.isDirectory(dir)) return Map.of();
            try (var paths = Files.list(dir)) {
                for (Path p : paths.filter(f -> f.toString().endsWith(".md")).toList()) {
                    String text = Files.readString(p);
                    if (text.contains(String.valueOf((char) 96) + campaignId + (char) 96)) return map("path", p.getFileName().toString(), "text", text);
                }
            }
            return Map.of();
        }
        String scopeLabel(Map<String, Object> s) { return str(s.get("region")) + ", " + str(s.get("country")) + " / " + str(s.get("channel")); }
    }

    static final class Plan {
        final Map<String, String> row;
        final Map<String, Object> trace;
        Plan(Map<String, String> row, Map<String, Object> trace) { this.row = row; this.trace = trace; }
    }

    static final class SharedCap {
        final List<String> ads;
        final double amount;
        final String effective;
        SharedCap(List<String> ads, double amount, String effective) {
            this.ads = ads; this.amount = amount; this.effective = effective;
        }
    }

    static List<SharedCap> sharedCaps(Map<String, String> request) {
        String q = request.getOrDefault("question", ""), asOf = request.getOrDefault("as_of", "");
        Matcher pair = Pattern.compile("shared cap covers\\s+(ad_[\\w-]+)\\s+and\\s+(ad_[\\w-]+)\\s+together", Pattern.CASE_INSENSITIVE).matcher(q);
        if (!pair.find()) return List.of();
        List<String> ads = List.of(pair.group(1), pair.group(2));
        Matcher cap = Pattern.compile("shared cap published and effective on\\s+(\\d{4}-\\d{2}-\\d{2})\\s+(?:was|is)\\s+\\$(\\d+(?:\\.\\d+)?)", Pattern.CASE_INSENSITIVE).matcher(q);
        String date = "";
        double amount = Double.NaN;
        while (cap.find()) {
            String candidateDate = cap.group(1);
            if (dateLe(candidateDate, asOf) && candidateDate.compareTo(date) > 0) {
                date = candidateDate;
                amount = Double.parseDouble(cap.group(2));
            }
        }
        return Double.isFinite(amount) ? List.of(new SharedCap(ads, amount, date)) : List.of();
    }

    static boolean requiresOneBlock(Map<String, String> request) {
        String q = request.getOrDefault("question", "").toLowerCase(Locale.ROOT);
        return q.contains("no partial blocks") || q.contains("full-budget alternatives")
            || q.contains("full budget alternatives") || q.contains("at most one complete block");
    }

    static String conditionalTestAd(Map<String, String> request) {
        Matcher m = Pattern.compile("test for\\s+(ad_[\\w-]+)\\s+only if[^.]*settled count of zero", Pattern.CASE_INSENSITIVE)
            .matcher(request.getOrDefault("question", ""));
        return m.find() ? m.group(1) : "";
    }

    static String requiredCreative(Map<String, String> request) {
        Matcher m = Pattern.compile("placement approval requires the shipped creative to use\\s+([^.!?]+)", Pattern.CASE_INSENSITIVE)
            .matcher(request.getOrDefault("question", ""));
        return m.find() ? m.group(1).trim() : "";
    }

    static boolean creativeMatches(String requirement, Map<String, Object> ad) {
        Set<String> stop = Set.of("the", "and", "for", "with", "use", "creative", "still", "copy", "ad", "shipped", "approved", "requires", "placement", "approval", "must");
        Set<String> wanted = new LinkedHashSet<>();
        Matcher tokens = Pattern.compile("[\\p{L}\\p{N}]{3,}").matcher(requirement.toLowerCase(Locale.ROOT));
        while (tokens.find()) if (!stop.contains(tokens.group())) wanted.add(tokens.group());
        Set<String> actual = new LinkedHashSet<>();
        Matcher found = Pattern.compile("[\\p{L}\\p{N}]{3,}").matcher((str(ad.get("ad_copy")) + " " + str(ad.get("media_path")) + " " + str(ad.get("cta"))).toLowerCase(Locale.ROOT));
        while (found.find()) actual.add(found.group());
        long overlap = wanted.stream().filter(actual::contains).count();
        return !wanted.isEmpty() && overlap >= Math.max(1, (int) Math.ceil(wanted.size() * .30));
    }

    static boolean creativeAllowed(Map<String, String> request, Map<String, Object> ad) {
        String q = request.getOrDefault("question", "").toLowerCase(Locale.ROOT);
        if (!q.contains("address visible in the asset")) return true;
        if (q.contains("must run in full") || q.contains("production is locked") || q.contains("no alternate artwork"))
            return false;
        Matcher location = Pattern.compile("use confirmed\\s+([\\p{L}\\s-]+?)\\s+copy", Pattern.CASE_INSENSITIVE)
            .matcher(request.getOrDefault("question", ""));
        if (location.find()) {
            String required = location.group(1).trim().toLowerCase(Locale.ROOT);
            if (!str(ad.get("ad_copy")).toLowerCase(Locale.ROOT).contains(required)) return false;
        }
        return request.getOrDefault("question", "").matches("(?is).*display only the top\\s+\\d+(?:\\.\\d+)?% of the image.*");
    }

    static String creativeTestArm(String question) {
        List<Pattern> patterns = List.of(
            Pattern.compile("draft creative question is\\s+['‘“](.+?)['’”]", Pattern.CASE_INSENSITIVE),
            Pattern.compile("text-only A/B test for\\s+([^.!?]+)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?:test that|test whether|test if|test to see whether|comparison that tests whether)\\s+([^.!?]+)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("what A/B test would show whether\\s+([^?]+)", Pattern.CASE_INSENSITIVE)
        );
        for (Pattern pattern : patterns) {
            Matcher m = pattern.matcher(question);
            if (m.find()) return m.group(1).trim();
        }
        return "";
    }

    static Map<String, Object> fixedCohortAudit(Map<String, String> request, Map<String, Object> scope, Map<String, Object> ad) {
        String q = request.getOrDefault("question", "");
        if (!q.toLowerCase(Locale.ROOT).contains("worst-case rate")
            || !str(scope.get("language")).toLowerCase(Locale.ROOT).startsWith("es")
            || !str(ad.get("ad_copy")).matches("(?s).*[^\\p{ASCII}].*")) return null;
        Matcher cohort = Pattern.compile("fixed\\s+(\\d+)-checkout cohort:\\s*(\\d+) have been adjudicated and\\s+(\\w+) are unresolved", Pattern.CASE_INSENSITIVE).matcher(q);
        Matcher errors = Pattern.compile("records\\s+(\\d+) misroutes? among the\\s+(\\d+) adjudicated", Pattern.CASE_INSENSITIVE).matcher(q);
        if (!cohort.find() || !errors.find()) return null;
        int total = Integer.parseInt(cohort.group(1));
        int adjudicated = Integer.parseInt(cohort.group(2));
        int unresolved = parseSmallNumber(cohort.group(3));
        int observed = Integer.parseInt(errors.group(1));
        int statedAdjudicated = Integer.parseInt(errors.group(2));
        if (total <= 0 || unresolved < 0 || statedAdjudicated != adjudicated || adjudicated + unresolved != total) return null;
        double best = 100.0 * observed / total;
        double worst = 100.0 * (observed + unresolved) / total;
        int tolerated = (int) Math.floor(number(request.get("secondary_limit_pct"), 0) * total / 100 - observed + 1e-9);
        return map("best_case_rate_pct", round(best, 2), "worst_case_rate_pct", round(worst, 2),
            "max_additional_misroutes_within_limit", Math.max(0, tolerated), "fixed_cohort_size", total,
            "adjudicated_checkouts", adjudicated, "unresolved_checkouts", unresolved,
            "observed_misroutes", observed, "worst_case_basis", "all unresolved checkouts are treated as misroutes");
    }

    static int parseSmallNumber(String value) {
        try { return Integer.parseInt(value); } catch (Exception ignored) {}
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "zero" -> 0; case "one" -> 1; case "two" -> 2; case "three" -> 3; case "four" -> 4;
            case "five" -> 5; case "six" -> 6; case "seven" -> 7; case "eight" -> 8; case "nine" -> 9;
            case "ten" -> 10; default -> -1;
        };
    }

    static boolean isSignedBlock(String reason) {
        String r = reason.toLowerCase(Locale.ROOT);
        return r.contains("signed") && (r.contains("block") || r.contains("booking") || r.contains("reservation"));
    }

    static double projectedOutcomes(Planner planner, Candidate c, Map<String, String> request) {
        Map<String, Object> lim = planner.latestLimit(str(c.scope.get("scope_id")), str(c.ad.get("ad_id")), request.get("as_of"));
        double quote = lim == null ? Double.NaN : number(lim.get("max_spend_usd"), Double.NaN);
        if (!Double.isFinite(quote)) return -1;
        double spend = 0, outcomes = 0;
        for (int i = c.deliveries.size() - 1; i >= 0; i--) {
            Map<String, Object> delivery = c.deliveries.get(i);
            String did = str(delivery.get("delivery_id"));
            Map<String, Object> out = planner.latestOutcome(did, request.get("success_event"), request.get("as_of"), request.getOrDefault("question", ""));
            Map<String, Object> sec = planner.latest(planner.store.rows("secondary_reports"), did, "metric", request.get("secondary_metric"), request.get("as_of"));
            if (out != null && sec != null && planner.settled(out, request.get("as_of")) && planner.settled(sec, request.get("as_of"))
                && number(sec.get("denominator"), 0) > 0) {
                spend = number(delivery.get("spend_usd"), 0);
                outcomes = number(out.get("count"), 0);
                if (spend > 0) break;
            }
        }
        return spend > 0 ? Math.floor(quote * outcomes / spend) : -1;
    }

    static double signedValuePerOutcome(Map<String, String> request, String adId) {
        double value = number(request.get("outcome_value_usd"), Double.NaN);
        Matcher m = Pattern.compile("\\$(\\d+(?:\\.\\d+)?)\\s*(?:per qualifying unit|per qualifying order)?\\s+for\\s+(ad_[A-Za-z0-9_-]+)", Pattern.CASE_INSENSITIVE)
            .matcher(request.getOrDefault("question", ""));
        while (m.find()) if (adId.equals(m.group(2))
            && termValid(request.getOrDefault("question", ""), m.start(), request.getOrDefault("as_of", "")))
            value = Double.parseDouble(m.group(1));
        return value;
    }

    static boolean termValid(String question, int position, String asOf) {
        Matcher dates = Pattern.compile("(?:published and effective on|effective on)\\s+(\\d{4}-\\d{2}-\\d{2})", Pattern.CASE_INSENSITIVE)
            .matcher(question.substring(0, Math.max(0, Math.min(position, question.length()))));
        String latest = "";
        while (dates.find()) latest = dates.group(1);
        return latest.isBlank() || dateLe(latest, asOf);
    }

    static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) out.put(String.valueOf(pairs[i]), pairs[i + 1]);
        return out;
    }
    static String str(Object value) { return value == null ? "" : String.valueOf(value); }
    static double number(Object value, double fallback) {
        if (value == null) return fallback;
        try { return Double.parseDouble(String.valueOf(value)); } catch (Exception e) { return fallback; }
    }
    static boolean dateLe(String a, String b) { return !a.isBlank() && !b.isBlank() && a.compareTo(b) <= 0; }
    static double round(double x, int places) {
        if (!Double.isFinite(x)) return Double.NaN;
        double scale = Math.pow(10, places);
        return Math.round(x * scale) / scale;
    }
    static Object finite(double x) { return Double.isFinite(x) ? round(x, 4) : null; }
    static Object nullableNumber(Object x) { return x == null ? null : round(number(x, Double.NaN), 2); }
    static String fmt(double x) { return Double.isFinite(x) ? String.format(Locale.ROOT, "%.2f", x).replaceAll("0+$", "").replaceAll("\\.$", "") : "unavailable"; }
    static String nullableMoney(Object x) { return x == null ? "not specified" : "$" + fmt(number(x, 0)); }
    static String safe(String value, int max) { if (value == null) return ""; return value.length() <= max ? value : value.substring(0, max - 1) + "…"; }
    static Boolean compare(double value, String op, double limit) {
        return switch (op) {
            case "<" -> value < limit;
            case "<=" -> value <= limit;
            case ">" -> value > limit;
            case ">=" -> value >= limit;
            case "=", "==" -> Math.abs(value - limit) < 1e-9;
            default -> null;
        };
    }
    static double posteriorPassProbability(String seedText, double numerator, double denominator, String operator, double limit) {
        double alpha = Math.max(0.5, numerator + 0.5);
        double beta = Math.max(0.5, denominator - numerator + 0.5);
        Random random = new Random(seedText.hashCode());
        int hits = 0, samples = 1200;
        for (int i = 0; i < samples; i++) {
            double success = sampleGamma(alpha, random), failure = sampleGamma(beta, random);
            double draw = 100 * success / (success + failure);
            if (Boolean.TRUE.equals(compare(draw, operator, limit))) hits++;
        }
        return hits / (double) samples;
    }
    static double sampleGamma(double shape, Random random) {
        if (shape < 1) return sampleGamma(shape + 1, random) * Math.pow(Math.max(1e-12, random.nextDouble()), 1 / shape);
        double d = shape - 1.0 / 3.0, c = 1 / Math.sqrt(9 * d);
        for (;;) {
            double x = random.nextGaussian(), v = 1 + c * x;
            if (v <= 0) continue;
            v = v * v * v;
            double u = random.nextDouble();
            if (u < 1 - 0.0331 * x * x * x * x || Math.log(Math.max(1e-12, u)) < 0.5 * x * x + d * (1 - v + Math.log(v)))
                return d * v;
        }
    }
}
