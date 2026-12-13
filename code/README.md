# Campaign Planner (Java)

This implementation reads the campaign requests, client briefs, creative catalog and local media, plus the supplied SQLite performance archive. It writes one plan per request to the repository-root output.csv and records the evidence retrieval and decision steps used for each case.

## Requirements

- Java 17 or newer
- The Xerial SQLite JDBC driver at code/lib/sqlite-jdbc-3.55.0.0.jar

The JDBC driver is included so the project can run without Maven or a network connection. Its upstream artifact and license are documented in the JAR metadata; the source is [Maven Central](https://central.sonatype.com/artifact/org.xerial/sqlite-jdbc/versions).

## Run on Windows

From the repository root:

~~~powershell
powershell -ExecutionPolicy Bypass -File .\code\run.ps1
~~~

The script compiles the Java source, generates output.csv, writes code/evaluation/agent_traces.jsonl, then runs the evaluator to create code/evaluation/evaluation.md and code/evaluation/usage_report.md.

To generate plans from the sample requests while developing:

~~~powershell
$cp = ".\code\build;.\code\lib\sqlite-jdbc-3.55.0.0.jar"
javac -encoding UTF-8 -d .\code\build .\code\src\main\java\*.java
java -cp $cp CampaignAgent --requests .\dataset\sample_marketing_requests.csv --output .\code\build\sample-output.csv --trace .\code\build\sample-traces.jsonl
java -cp $cp Evaluator --requests .\dataset\sample_marketing_requests.csv --output .\code\build\sample-output.csv --trace .\code\build\sample-traces.jsonl --report .\code\build\sample-evaluation.md --usage .\code\build\sample-usage.md
~~~

## Run on macOS or Linux

Compile and run from the repository root:

~~~bash
mkdir -p code/build
javac -encoding UTF-8 -d code/build code/src/main/java/*.java
CP="code/build:code/lib/sqlite-jdbc-3.55.0.0.jar"
java -cp "$CP" CampaignAgent --requests dataset/marketing_requests.csv --output output.csv --trace code/evaluation/agent_traces.jsonl
java -cp "$CP" Evaluator --requests dataset/marketing_requests.csv --output output.csv --trace code/evaluation/agent_traces.jsonl --report code/evaluation/evaluation.md --usage code/evaluation/usage_report.md
~~~

## Agent tools and decision method

The agent has separate retrieval steps for campaign briefs, eligible case scopes, delivery outcomes, secondary metric reports, experiment arms, ad limits, creative catalog details and media files. It applies the request's as_of cutoff to deliveries and report publication/settlement dates. Local image files are decoded for dimensions and all referenced media files are read and fingerprinted; video timestamps and CTA engagement come from the supplied segment table. The agent does not infer visual meaning from a filename or use clicks as a substitute for qualifying outcomes.

For each ad and eligible scope, the planner pools settled delivery records, calculates the requested primary measure and the secondary rate from its numerator and denominator, and checks the client's operator and limit. A reproducible Beta posterior estimates the probability that the secondary rate meets its limit; the estimate affects ranking while the observed value still has to pass the stated limit. The plan then allocates from the highest-supported candidate while respecting the request budget, each scope cap, ad-specific spend/capacity limits, and any net-value requirement. Pending evidence, failed safeguards, missing support and exhausted caps leave funds unallocated.

Completed A/B tests are grouped by recorded comparison and arm. The report includes spend, qualifying outcomes, cost per outcome and secondary results per arm, along with the recorded change and held-fixed context. Proposed tests identify the variable, controls and a result-based switch rule; segment engagement is treated as diagnostic evidence rather than proof of business outcomes.

## Evaluator

Evaluator.java audits every output row and trace. For each case it checks the output contract, row coverage, JSON shape, evidence source IDs, tool steps, eligibility, campaign-ad ownership, total budget reconciliation, scope and ad limits, confirmed metric status, secondary-limit compliance, and support for completed or proposed comparisons. It writes one verdict and explanation per case.

## Model usage and reproducibility

The submitted full run is offline and uses no hosted language model, model API key, or paid model calls. Its statistical posterior uses a seed derived from case, ad, and scope IDs so repeated runs produce the same plans. The usage report records zero provider calls/tokens and $0 estimated model cost. No model API key or data is transmitted. The code is structured around retrieved evidence and the evaluator can be extended with an optional model reviewer if a provider and spend budget are explicitly configured.
