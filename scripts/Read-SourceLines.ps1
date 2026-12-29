# Read one or more file:start-end ranges. Both endpoints are one-based and inclusive.
param(
    [Parameter(Position = 0, ValueFromRemainingArguments)]
    [string[]]$Range
)

$ErrorActionPreference = 'Stop'
if (!$Range) { throw 'Expected file:start-end ...' }

# Keep the case-sensitive cache local to this call so edits are visible on the next run.
$files = [Collections.Generic.Dictionary[string,string[]]]::new()
foreach ($item in $Range) {
    if ($item -notmatch '^(.+\.(?:java|ts|vue|mjs)):(\d+)-(\d+)$') {
        throw "Expected a .java, .ts, .vue or .mjs file and a range: $item"
    }
    $file = $Matches[1]
    $first = [int]$Matches[2]
    $last = [int]$Matches[3]
    if ($first -lt 1 -or $last -lt $first) { throw "Invalid range: $item" }

    if (!$files.ContainsKey($file)) {
        $path = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($file)
        $files[$file] = [IO.File]::ReadAllLines($path, [Text.Encoding]::UTF8)
    }
    $lines = $files[$file]
    if ($first -gt $lines.Length) { throw "Range starts past end of file: $item" }
    $end = [Math]::Min($last, $lines.Length)
    for ($line = $first; $line -le $end; $line++) {
        '{0}:{1}:{2}' -f $file, $line, $lines[$line - 1]
    }
}
