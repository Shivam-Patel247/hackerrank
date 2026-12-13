import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class Evaluator {
    private static final List<String> EXPECTED = List.of("case_id", "allocations_json", "unallocated_budget_usd",
        "decision_metrics_json", "creative_recommendations_json", "comparisons_json", "evidence_refs_json", "rationale");

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = new HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) opts.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        Path data = Path.of(opts.getOrDefault("data", "dataset")).toAbsolutePath().normalize();
        Path reqFile = Path.of(opts.getOrDefault("requests", data.resolve("marketing_requests.csv").toString()));
        Path outFile = Path.of(opts.getOrDefault("output", "output.csv")).toAbsolutePath().normalize();
        Path traceFile = Path.of(opts.getOrDefault("trace", "code/evaluation/agent_traces.jsonl")).toAbsolutePath().normalize();
        Path reportFile = Path.of(opts.getOrDefault("report", "code/evaluation/evaluation.md")).toAbsolutePath().normalize();
        Path usageFile = Path.of(opts.getOrDefault("usage", "code/evaluation/usage_report.md")).toAbsolutePath().normalize();
        Files.createDirectories(reportFile.getParent());
        Files.createDirectories(usageFile.getParent());
        List<Map<String, String>> requests = CsvUtil.readObjects(reqFile);
        List<Map<String, String>> output = CsvUtil.readObjects(outFile);
        List<Map<String, Object>> traces = new ArrayList<>();
        for (String line : Files.readAllLines(traceFile, StandardCharsets.UTF_8)) {
            if (!line.isBlank()) traces.add(JsonUtil.object(JsonUtil.parse(line)));
        }
        Map<String, Map<String, String>> byCase = new HashMap<>();
        output.forEach(r -> byCase.put(r.get("case_id"), r));
        Map<String, Map<String, Object>> traceByCase = new HashMap<>();
        traces.forEach(t -> traceByCase.put(CampaignAgent.str(t.get("case_id")), t));
        List<String> header = CsvUtil.read(outFile).get(0);
        Map<String, String> verdicts = new LinkedHashMap<>();
        int passed = 0, warned = 0, failed = 0;

        try (CampaignAgent.Store store = new CampaignAgent.Store(data);
             BufferedWriter report = Files.newBufferedWriter(reportFile, StandardCharsets.UTF_8)) {
            Set<String> validEvidence = evidenceIds(store);
            requests.forEach(r -> validEvidence.add(r.get("case_id")));
            report.write("# Full-run agent evaluation\n\n");
            report.write("Scope: " + requests.size() + " marketing requests. Checks cover exact output schema and case coverage, evidence retrieval/tool trace, source IDs, eligibility, client and ad spending caps, budget reconciliation, primary/secondary metric support, experiment arm citations, and media reads.\n\n");
            report.write("| Case | Verdict | Checks and findings |\n|---|---|---|\n");
            for (Map<String, String> req : requests) {
                String id = req.get("case_id");
                Map<String, String> row = byCase.get(id);
                Map<String, Object> trace = traceByCase.get(id);
                List<String> issues = new ArrayList<>();
                List<String> notes = new ArrayList<>();
                if (!header.equals(EXPECTED)) issues.add("output header/order differs from the required schema");
                if (row == null) {
                    issues.add("missing output row");
                } else {
                    inspectCase(req, row, trace, store, validEvidence, issues, notes);
                }
                if (trace == null) issues.add("missing agent trace");
                String verdict = issues.isEmpty() ? (notes.isEmpty() ? "PASS" : "PASS WITH NOTES") : "FAIL";
                if (verdict.startsWith("PASS")) passed++; else failed++;
                String detail = issues.isEmpty() ? "Checks passed" : String.join("; ", issues);
                if (!notes.isEmpty()) detail += (detail.equals("Checks passed") ? "" : "; ") + String.join("; ", notes);
                verdicts.put(id, verdict + " â€” " + detail);
                report.write("| " + id + " | " + verdict + " | " + escape(detail) + " |\n");
            }
            if (output.size() != requests.size()) {
                failed++;
                report.write("\nOutput row count " + output.size() + " does not equal request count " + requests.size() + ".\n");
            }
            report.write("\n## Summary\n\n- Cases evaluated: " + requests.size() + "\n- Passed: " + passed + "\n- Failed: " + failed + "\n");
        }
        int callCount = traces.stream().mapToInt(t -> {
            Object x = t.get("tool_calls");
            return x instanceof List<?> l ? l.size() : 0;
        }).sum();
        long retrieved = traces.stream().filter(t -> t.get("evidence_refs") instanceof List<?> l && !l.isEmpty()).count();
        try (BufferedWriter usage = Files.newBufferedWriter(usageFile, StandardCharsets.UTF_8)) {
            usage.write("# Full-run token and cost report\n\n");
            usage.write("This full dataset run used the local Java evidence retrieval and constrained decision engine. No external language-model provider was configured or called. A configurable model review can be added without changing the retrieved-evidence audit; no API key or private configuration was read.\n\n");
            usage.write("| Provider/model | Calls | Input tokens | Output tokens | Total tokens | Estimated cost |\n|---|---:|---:|---:|---:|---:|\n");
            usage.write("| None (offline run) | 0 | 0 | 0 | 0 | $0.00 |\n\n");
            usage.write("- Requests: " + requests.size() + "\n- Tool/retrieval steps recorded: " + callCount + "\n- Requests with cited evidence: " + retrieved + "\n- Average tokens per request: 0 (no model tokens)\n- Estimated cost per request: $0.00\n");
        }
        System.out.println("Evaluation complete: " + passed + " passed, " + failed + " failed. Reports: " + reportFile + ", " + usageFile);
    }

    private static void inspectCase(Map<String, String> req, Map<String, String> row, Map<String, Object> trace,
                                    CampaignAgent.Store store, Set<String> validEvidence,
                                    List<String> issues, List<String> notes) {
        if (!req.get("case_id").equals(row.get("case_id"))) issues.add("case_id mismatch");
        List<Map<String, Object>> allocations = parseObjects(row.get("allocations_json"), "allocations_json", issues);
        List<Map<String, Object>> metrics = parseObjects(row.get("decision_metrics_json"), "decision_metrics_json", issues);
        List<Map<String, Object>> creative = parseObjects(row.get("creative_recommendations_json"), "creative_recommendations_json", issues);
        List<Map<String, Object>> comparisons = parseObjects(row.get("comparisons_json"), "comparisons_json", issues);
        List<Map<String, Object>> refs = parseObjects(row.get("evidence_refs_json"), "evidence_refs_json", issues);
        double budget = CampaignAgent.number(req.get("budget_usd"), 0);
        double unallocated = CampaignAgent.number(row.get("unallocated_budget_usd"), Double.NaN);
        double allocated = 0;
        Map<String, Double> allocatedByScope = new HashMap<>();
        Map<String, Map<String, Object>> metricByPlacement = new HashMap<>();
        for (Map<String, Object> m : metrics) {
            Object scope = m.get("scope");
            String scopeId = scope instanceof Map<?, ?> sm ? CampaignAgent.str(sm.get("scope_id")) : "";
            metricByPlacement.put(CampaignAgent.str(m.get("ad_variant_id")) + "|" + scopeId, m);
        }
        String caseId = req.get("case_id");
        Map<String, Map<String, Object>> scopes = new HashMap<>();
        for (Map<String, Object> s : store.rows("case_scopes")) {
            if (caseId.equals(CampaignAgent.str(s.get("case_id")))) scopes.put(CampaignAgent.str(s.get("scope_id")), s);
        }
        Set<String> campaignAds = new HashSet<>();
        for (Map<String, Object> ad : store.rows("ads")) {
            if (req.get("campaign_id").equals(CampaignAgent.str(ad.get("campaign_id"))) && "campaign".equals(CampaignAgent.str(ad.get("ad_source"))))
                campaignAds.add(CampaignAgent.str(ad.get("ad_id")));
        }
        for (Map<String, Object> a : allocations) {
            String adId = CampaignAgent.str(a.get("ad_variant_id"));
            Object sObj = a.get("scope");
            String scopeId = sObj instanceof Map<?, ?> sm ? CampaignAgent.str(sm.get("scope_id")) : "";
            double amount = CampaignAgent.number(a.get("allocation_usd"), Double.NaN);
            allocated += amount;
            allocatedByScope.merge(scopeId, amount, Double::sum);
            Map<String, Object> scope = scopes.get(scopeId);
            if (scope == null || CampaignAgent.number(scope.get("eligible"), 0) != 1) issues.add(adId + "/" + scopeId + " is not an eligible case scope");
            if (!campaignAds.contains(adId)) issues.add(adId + " is not a client campaign ad");
            if (!Double.isFinite(amount) || amount <= 0) issues.add("allocation amount is invalid");
            if (scope != null && scope.get("max_spend_usd") != null && amount > CampaignAgent.number(scope.get("max_spend_usd"), 0) + .01)
                issues.add(adId + "/" + scopeId + " exceeds scope cap");
            Map<String, Object> metric = metricByPlacement.get(adId + "|" + scopeId);
            if (metric == null) issues.add(adId + "/" + scopeId + " has no decision metric record");
            else {
                Map<String, Object> p = metric.get("primary") instanceof Map<?, ?> m ? cast(m) : Map.of();
                Map<String, Object> s = metric.get("secondary") instanceof Map<?, ?> m ? cast(m) : Map.of();
                if (!"confirmed".equals(CampaignAgent.str(p.get("status")))) issues.add(adId + "/" + scopeId + " primary metric is not confirmed");
                if (!"confirmed".equals(CampaignAgent.str(s.get("status")))) issues.add(adId + "/" + scopeId + " secondary metric is not settled");
                if (!Boolean.TRUE.equals(s.get("meets_limit"))) issues.add(adId + "/" + scopeId + " does not pass its secondary limit");
                if (p.get("value") == null || s.get("value") == null) issues.add(adId + "/" + scopeId + " lacks a measured metric value");
            }
        }
        if (!Double.isFinite(unallocated) || unallocated < -.01) issues.add("unallocated budget is invalid");
        if (Math.abs(allocated + unallocated - budget) > .02) issues.add("allocations plus unallocated budget do not reconcile");
        if (allocated > budget + .01) issues.add("allocations exceed budget");
        for (Map.Entry<String, Double> entry : allocatedByScope.entrySet()) {
            Map<String, Object> scope = scopes.get(entry.getKey());
            if (scope != null && scope.get("max_spend_usd") != null && entry.getValue() > CampaignAgent.number(scope.get("max_spend_usd"), 0) + .01)
                issues.add(entry.getKey() + " exceeds the total scope cap across its ads");
        }
        for (Map<String, Object> ref : refs) {
            String source = CampaignAgent.str(ref.get("source_id"));
            if (!validEvidence.contains(source)) issues.add("unknown evidence source " + source);
        }
        if (trace != null) {
            Object calls = trace.get("tool_calls");
            Set<String> names = new HashSet<>();
            if (calls instanceof List<?> list) for (Object call : list) {
                if (call instanceof Map<?, ?> cm) names.add(CampaignAgent.str(cm.get("tool")));
            }
            for (String required : List.of("get_client_brief", "get_eligible_scopes", "query_performance", "make_constrained_plan"))
                if (!names.contains(required)) issues.add("trace is missing " + required);
            if (!names.contains("inspect_creative")) notes.add("creative inspector was not reached");
            Object traceRefs = trace.get("evidence_refs");
            if (!(traceRefs instanceof List<?> l) || l.isEmpty()) issues.add("trace contains no cited sources");
            Object totals = trace.get("allocation_total_usd");
            if (totals == null || Math.abs(CampaignAgent.number(totals, Double.NaN) - allocated) > .02) issues.add("trace allocation total disagrees with CSV");
        }
        checkCaps(req, allocations, store, issues);
        for (CampaignAgent.SharedCap cap : CampaignAgent.sharedCaps(req)) {
            double total = allocations.stream().filter(a -> cap.ads.contains(CampaignAgent.str(a.get("ad_variant_id"))))
                .mapToDouble(a -> CampaignAgent.number(a.get("allocation_usd"), 0)).sum();
            if (total > cap.amount + .01) issues.add("shared ad-pair cap exceeded ($" + CampaignAgent.fmt(total) + " > $" + CampaignAgent.fmt(cap.amount) + ")");
        }
        checkComparisons(comparisons, refs, store, issues);
        checkPromptConstraints(req, allocations, metrics, creative, comparisons, store, issues);
        if (allocated == 0) notes.add("unsupported funds remain unallocated");
        if (row.getOrDefault("rationale", "").isBlank()) issues.add("rationale is blank");
    }

    private static void checkPromptConstraints(Map<String, String> req, List<Map<String, Object>> allocations,
                                               List<Map<String, Object>> metrics, List<Map<String, Object>> creative,
                                               List<Map<String, Object>> comparisons, CampaignAgent.Store store,
                                               List<String> issues) {
        String question = req.getOrDefault("question", "");
        java.util.regex.Matcher minimum = java.util.regex.Pattern.compile("require at least\\s+(\\d+)\\s+confirmed outcomes", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(question);
        if (minimum.find()) {
            double n = Double.parseDouble(minimum.group(1));
            for (Map<String, Object> a : allocations) {
                String ad = CampaignAgent.str(a.get("ad_variant_id"));
                String scope = a.get("scope") instanceof Map<?, ?> sm ? CampaignAgent.str(sm.get("scope_id")) : "";
                Map<String, Object> m = metrics.stream().filter(x -> ad.equals(CampaignAgent.str(x.get("ad_variant_id")))
                    && x.get("scope") instanceof Map<?, ?> sm && scope.equals(CampaignAgent.str(sm.get("scope_id")))).findFirst().orElse(Map.of());
                if (CampaignAgent.number(m.get("qualifying_outcomes"), 0) < n) issues.add(ad + " is below the request's minimum confirmed outcomes");
            }
        }
        if (CampaignAgent.requiresOneBlock(req)) {
            if (allocations.size() > 1) issues.add("request permits at most one indivisible booking");
            for (Map<String, Object> a : allocations) {
                String ad = CampaignAgent.str(a.get("ad_variant_id"));
                String scopeId = a.get("scope") instanceof Map<?, ?> sm ? CampaignAgent.str(sm.get("scope_id")) : "";
                Map<String, Object> limit = store.rows("ad_limits").stream().filter(l -> ad.equals(CampaignAgent.str(l.get("ad_id")))
                    && scopeId.equals(CampaignAgent.str(l.get("scope_id"))) && CampaignAgent.dateLe(CampaignAgent.str(l.get("effective_on")), req.get("as_of"))
                    && CampaignAgent.dateLe(CampaignAgent.str(l.get("reported_on")), req.get("as_of")))
                    .max(java.util.Comparator.comparing((Map<String, Object> l) -> CampaignAgent.str(l.get("effective_on")))
                        .thenComparing(l -> CampaignAgent.str(l.get("reported_on")))).orElse(null);
                if (limit == null || !CampaignAgent.isSignedBlock(CampaignAgent.str(limit.get("reason")))) issues.add(ad + " is missing a signed complete-block quote");
                else if (Math.abs(CampaignAgent.number(a.get("allocation_usd"), 0) - CampaignAgent.number(limit.get("max_spend_usd"), 0)) > .01)
                    issues.add(ad + " allocation is not the full signed block amount");
            }
        }
        java.util.regex.Matcher armPrice = java.util.regex.Pattern.compile("(?:requires|needs) at least\\s+\\$(\\d+(?:\\.\\d+)?)\\s+of media per arm", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(question);
        if (armPrice.find()) {
            double perArm = Double.parseDouble(armPrice.group(1));
            java.util.regex.Matcher feeMatch = java.util.regex.Pattern.compile("one-time\\s+\\$(\\d+(?:\\.\\d+)?)\\s+(?:setup|production) fee", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(question);
            double fee = feeMatch.find() ? Double.parseDouble(feeMatch.group(1)) : 0;
            boolean found = false;
            for (Map<String, Object> c : comparisons) if ("proposed".equals(CampaignAgent.str(c.get("status"))) && c.containsKey("estimated_cost_usd")) {
                found = true;
                double expected = 2 * perArm + fee;
                if (Math.abs(expected - CampaignAgent.number(c.get("estimated_cost_usd"), Double.NaN)) > .01) issues.add("proposed test cost does not include both arms and the stated fee");
                double available = CampaignAgent.number(c.get("available_for_test_usd"), Double.NaN);
                if (available + .005 < expected && Boolean.TRUE.equals(c.get("fits_budget"))) issues.add("test is marked affordable above the remaining budget");
                if (available + .005 >= expected && Boolean.FALSE.equals(c.get("fits_budget"))) issues.add("test is marked unaffordable despite sufficient remaining budget");
            }
            if (!found) issues.add("request gives a test price but proposed comparison omits its budget calculation");
        }
        String requiredCreative = CampaignAgent.requiredCreative(req);
        if (!requiredCreative.isBlank()) for (Map<String, Object> a : allocations) {
            String adId = CampaignAgent.str(a.get("ad_variant_id"));
            Map<String, Object> ad = store.rows("ads").stream().filter(x -> adId.equals(CampaignAgent.str(x.get("ad_id")))).findFirst().orElse(null);
            if (ad == null || !CampaignAgent.creativeMatches(requiredCreative, ad)) issues.add(adId + " does not satisfy the placement-approved creative requirement");
        }
        if (question.toLowerCase(Locale.ROOT).contains("address visible in the asset")
            && (question.toLowerCase(Locale.ROOT).contains("must run in full") || question.toLowerCase(Locale.ROOT).contains("production is locked"))
            && !allocations.isEmpty()) issues.add("full-image address constraint blocks an unverified location-specific creative");
        String conditionalAd = CampaignAgent.conditionalTestAd(req);
        if (!conditionalAd.isBlank()) {
            Map<String, Object> metric = metrics.stream().filter(m -> conditionalAd.equals(CampaignAgent.str(m.get("ad_variant_id")))).findFirst().orElse(Map.of());
            Map<String, Object> primary = metric.get("primary") instanceof Map<?, ?> pm ? cast(pm) : Map.of();
            boolean zeroSettled = "confirmed".equals(CampaignAgent.str(primary.get("status")))
                && CampaignAgent.number(metric.get("qualifying_outcomes"), -1) == 0;
            boolean proposedForTarget = comparisons.stream().filter(c -> "proposed".equals(CampaignAgent.str(c.get("status"))))
                .anyMatch(c -> JsonUtil.stringify(c.get("arms")).contains(conditionalAd));
            if (!zeroSettled && proposedForTarget) issues.add("conditional creative test was proposed without a settled zero outcome count");
            if (zeroSettled && !proposedForTarget) issues.add("settled zero outcome condition is met but its requested test is missing");
        }
    }

    private static void checkCaps(Map<String, String> req, List<Map<String, Object>> allocations, CampaignAgent.Store store, List<String> issues) {
        String asOf = req.get("as_of");
        for (Map<String, Object> a : allocations) {
            String adId = CampaignAgent.str(a.get("ad_variant_id"));
            Object scope = a.get("scope");
            String scopeId = scope instanceof Map<?, ?> sm ? CampaignAgent.str(sm.get("scope_id")) : "";
            double amount = CampaignAgent.number(a.get("allocation_usd"), 0);
            Map<String, Object> cap = store.rows("ad_limits").stream()
                .filter(r -> scopeId.equals(CampaignAgent.str(r.get("scope_id"))) && adId.equals(CampaignAgent.str(r.get("ad_id")))
                    && CampaignAgent.dateLe(CampaignAgent.str(r.get("effective_on")), asOf) && CampaignAgent.dateLe(CampaignAgent.str(r.get("reported_on")), asOf))
                .max(java.util.Comparator.comparing((Map<String, Object> r) -> CampaignAgent.str(r.get("effective_on")))
                    .thenComparing(r -> CampaignAgent.str(r.get("reported_on")))).orElse(null);
            if (cap != null && cap.get("max_spend_usd") != null && amount > CampaignAgent.number(cap.get("max_spend_usd"), 0) + .01)
                issues.add(adId + "/" + scopeId + " exceeds the as-of ad limit");
            if (cap != null && CampaignAgent.number(cap.get("max_spend_usd"), 1) == 0) issues.add(adId + "/" + scopeId + " has a zero spend limit");
        }
    }

    private static void checkComparisons(List<Map<String, Object>> comparisons, List<Map<String, Object>> refs,
                                         CampaignAgent.Store store, List<String> issues) {
        Set<String> cited = new HashSet<>();
        refs.forEach(r -> cited.add(CampaignAgent.str(r.get("source_id"))));
        for (Map<String, Object> cmp : comparisons) {
            String status = CampaignAgent.str(cmp.get("status"));
            if ("analyzed".equals(status)) {
                String id = CampaignAgent.str(cmp.get("comparison_id"));
                boolean exists = store.rows("ab_tests").stream().anyMatch(r -> id.equals(CampaignAgent.str(r.get("comparison_id"))));
                if (!exists) issues.add("completed comparison " + id + " has no experiment records");
                if (!cited.contains(id)) issues.add("completed comparison " + id + " is not cited");
                Object arms = cmp.get("arms");
                if (!(arms instanceof List<?> l) || l.size() < 2) issues.add("completed comparison is missing two arms");
                Object results = cmp.get("arm_results");
                if (!(results instanceof List<?> l) || l.size() < 2) issues.add("comparison lacks arm-level metric calculations");
            } else if ("proposed".equals(status)) {
                if (cmp.get("comparison_id") != null) issues.add("proposed comparison must not claim a recorded comparison ID");
                if (cmp.get("decision_rule") == null) issues.add("proposed comparison lacks a switch rule");
            } else issues.add("unknown comparison status " + status);
        }
    }

    private static Set<String> evidenceIds(CampaignAgent.Store store) {
        Set<String> ids = new HashSet<>();
        for (String table : List.of("ads", "case_scopes", "ad_limits", "delivery_report", "outcome_reports", "secondary_reports", "ab_tests", "video_segment_metrics")) {
            for (Map<String, Object> r : store.rows(table)) {
                for (String key : List.of("ad_id", "campaign_id", "scope_id", "limit_id", "delivery_id", "report_id", "comparison_id", "segment_report_id")) {
                    Object x = r.get(key); if (x != null) ids.add(String.valueOf(x));
                }
            }
        }
        return ids;
    }

    private static List<Map<String, Object>> parseObjects(String value, String column, List<String> issues) {
        try {
            Object parsed = JsonUtil.parse(value);
            if (!(parsed instanceof List<?> list)) { issues.add(column + " is not a JSON array"); return List.of(); }
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?>)) { issues.add(column + " has a non-object entry"); continue; }
                result.add(cast((Map<?, ?>) item));
            }
            return result;
        } catch (Exception e) {
            issues.add(column + " has invalid JSON");
            return List.of();
        }
    }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) { return (Map<String, Object>) m; }
    private static String escape(String s) { return s.replace("|", "\\|").replace("\n", " "); }
}
