[CmdletBinding()]
param(
    [string] $IdeaHome = $env:IDEA_HOME,
    [switch] $Test
)
$ErrorActionPreference = 'Stop'
if (-not $IdeaHome) {
    $homeItem = Get-ChildItem -Directory -Path "$env:ProgramFiles\JetBrains\*" |
        Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'jbr\bin\javac.exe') } |
        Sort-Object @{Expression={$_.Name -like 'IntelliJ IDEA*'};Descending=$true}, @{Expression='Name';Descending=$true} |
        Select-Object -First 1
    if (!$homeItem) { throw 'Specify -IdeaHome with the IDE installation folder.' }
    $IdeaHome = $homeItem.FullName
}
$javac = Join-Path $IdeaHome 'jbr\bin\javac.exe'
$java = Join-Path $IdeaHome 'jbr\bin\java.exe'
$lib = "$IdeaHome\lib\*;$IdeaHome\modules\*"
$meta = [xml](Get-Content -Raw -Encoding UTF8 "$PSScriptRoot\src\main\resources\META-INF\plugin.xml")
$name = 'lowio-git-guard-' + $meta.'idea-plugin'.version
$build = Join-Path $PSScriptRoot 'build'
$dist = Join-Path $PSScriptRoot 'dist'
$work = Join-Path $build ('run-' + [Guid]::NewGuid().ToString('N'))
$classes = Join-Path $work 'classes'
$jar = Join-Path $work "$name.jar"
$zip = Join-Path $work "$name.zip"
$null = New-Item -ItemType Directory -Path $classes,$dist -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
Write-Output "Compiling against $IdeaHome"
$sources = (Get-ChildItem "$PSScriptRoot\src\main\java" -Recurse -Filter '*.java').FullName
& $javac --release 17 -encoding UTF-8 -proc:none -cp $lib -d $classes $sources
if ($LASTEXITCODE) { throw 'Compilation failed.' }
Copy-Item -Path "$PSScriptRoot\src\main\resources\*" -Destination $classes -Recurse
$jarArchive = [IO.Compression.ZipFile]::Open($jar, 'Create')
try {
    $baseLen = $classes.TrimEnd('\').Length + 1
    foreach ($f in (Get-ChildItem -Path $classes -Recurse -File)) {
        $entryName = $f.FullName.Substring($baseLen) -replace '\\', '/'
        $null = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($jarArchive, $f.FullName, $entryName)
    }
} finally {
    $jarArchive.Dispose()
}
if ($Test) {
    $tests = (Get-ChildItem "$PSScriptRoot\src\test\java" -Recurse -Filter '*.java').FullName
    & $javac --release 17 -encoding UTF-8 -proc:none -cp "$jar;$lib" -d "$work\tests" $tests
    if ($LASTEXITCODE) { throw 'Test compilation failed.' }
    $saved = @{}
    try {
        foreach ($item in (Get-ChildItem Env:GIT_*)) {
            $saved[$item.Name] = $item.Value
            Remove-Item -LiteralPath ("Env:" + $item.Name)
        }
        $env:GIT_CONFIG_GLOBAL = "$work\isolated-config"
        $env:GIT_CONFIG_NOSYSTEM = '1'
        $env:GIT_AUTHOR_NAME = $env:GIT_COMMITTER_NAME = 'Test'
        $env:GIT_AUTHOR_EMAIL = $env:GIT_COMMITTER_EMAIL = 'test@example.invalid'
        & $java -Xmx64m -cp "$work\tests;$jar;$lib" com.lowiogit.GitRegressionTest
        if ($LASTEXITCODE) { throw 'Integration tests failed.' }
    } finally {
        foreach ($item in (Get-ChildItem Env:GIT_*)) {
            Remove-Item -LiteralPath ("Env:" + $item.Name)
        }
        foreach ($key in $saved.Keys) {
            [Environment]::SetEnvironmentVariable($key, $saved[$key], 'Process')
        }
    }
}
$archive = [IO.Compression.ZipFile]::Open($zip, 'Create')
try {
    $null = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, $jar, "lowio-git-guard/lib/$name.jar")
} finally {
    $archive.Dispose()
}
Copy-Item -LiteralPath $jar -Destination "$build\$name.jar" -Force
Copy-Item -LiteralPath $zip -Destination "$dist\$name.zip" -Force
Write-Output "Built $dist\$name.zip"
