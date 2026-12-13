$ErrorActionPreference = 'Stop'
$code = $PSScriptRoot
$root = Split-Path -Parent $code
$driver = Join-Path $code 'lib\sqlite-jdbc-3.55.0.0.jar'
$build = Join-Path $code 'build'
if (-not (Test-Path -LiteralPath $driver)) {
    throw "Missing SQLite JDBC driver: $driver"
}
New-Item -ItemType Directory -Force -Path $build | Out-Null
$sources = Get-ChildItem -LiteralPath (Join-Path $code 'src\main\java') -Filter '*.java' -File | ForEach-Object FullName
& javac -encoding UTF-8 -d $build @sources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
$classPath = "$build;$driver"
$requests = Join-Path $root 'dataset\marketing_requests.csv'
$output = Join-Path $root 'output.csv'
$trace = Join-Path $code 'evaluation\agent_traces.jsonl'
& java -cp $classPath CampaignAgent --data (Join-Path $root 'dataset') --requests $requests --output $output --trace $trace
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& java -cp $classPath Evaluator --data (Join-Path $root 'dataset') --requests $requests --output $output --trace $trace --report (Join-Path $code 'evaluation\evaluation.md') --usage (Join-Path $code 'evaluation\usage_report.md')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
