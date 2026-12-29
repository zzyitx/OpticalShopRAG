$ErrorActionPreference = 'Stop'
$reader = Join-Path $PSScriptRoot 'Read-SourceLines.ps1'
$fixture = Join-Path ([IO.Path]::GetTempPath()) ("source lines [{0}].ts" -f [guid]::NewGuid())

try {
    # Spaces and brackets in the literal file name must survive argument parsing.
    $text = @('alpha', '', [string][char]0x4e2d)
    [IO.File]::WriteAllLines($fixture, [string[]]$text, [Text.Encoding]::UTF8)
    $actual = @(& $reader "${fixture}:2-10" "${fixture}:1-1")
    $expected = @("${fixture}:2:", ("{0}:3:{1}" -f $fixture, $text[2]), "${fixture}:1:alpha")
    if (($actual -join '|') -cne ($expected -join '|')) { throw 'Wrong range or encoding' }
    [IO.File]::WriteAllText($fixture, 'updated')
    if ((& $reader "${fixture}:1-1") -cne "${fixture}:1:updated") { throw 'Stale content' }

    foreach ($bad in @('0-1', '2-1', '2-3', 'a-b', '1-')) {
        $rejected = $false
        try { & $reader ("{0}:{1}" -f $fixture, $bad) } catch { $rejected = $true }
        if (!$rejected) { throw "Unexpected success for $bad" }
    }
} finally {
    if (Test-Path -LiteralPath $fixture) { Remove-Item -LiteralPath $fixture }
}
'Read-SourceLines tests passed'
