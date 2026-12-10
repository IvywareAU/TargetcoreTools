<#
  Builds the tree-sitter native libraries that jtreesitter loads at run time (Windows x64):
    tree-sitter.dll      the tree-sitter runtime (must match the jtreesitter version)
    tree-sitter-cpp.dll  the C++ grammar, exporting tree_sitter_cpp

  Toolchain: Visual Studio 2026 only (vswhere -version "[18.0,19.0)"), no fallback.
  Sources: pinned GitHub release tarballs, downloaded into <BuildDir>\natives-src.

  Usage: build-natives.ps1 -BuildDir <dir> [-TreeSitterVersion 0.27.2] [-CppGrammarVersion 0.23.4]
#>
param(
    [Parameter(Mandatory = $true)][string]$BuildDir,
    [string]$TreeSitterVersion = '0.27.2',
    [string]$CppGrammarVersion = '0.23.4'
)
$ErrorActionPreference = 'Stop'

$srcRoot = Join-Path $BuildDir 'natives-src'
$outDir  = Join-Path $BuildDir 'natives\windows-x64'
$objDir  = Join-Path $BuildDir 'natives-obj'
New-Item -ItemType Directory -Force $srcRoot, $outDir, $objDir | Out-Null

function Get-Source([string]$repo, [string]$version) {
    $dir = Join-Path $srcRoot "$repo-$version"
    if (Test-Path $dir) { return $dir }
    $tgz = Join-Path $srcRoot "$repo-$version.tar.gz"
    $url = "https://github.com/tree-sitter/$repo/archive/refs/tags/v$version.tar.gz"
    Write-Host "Downloading $url"
    Invoke-WebRequest -Uri $url -OutFile $tgz -UseBasicParsing
    # Windows bsdtar: a GNU tar earlier on PATH (Git Bash) reads "C:" as a remote host.
    & (Join-Path $env:SystemRoot 'System32\tar.exe') -xzf $tgz -C $srcRoot
    if ($LASTEXITCODE -ne 0) { throw "tar failed for $tgz" }
    Remove-Item $tgz
    return $dir
}

# --- Visual Studio 2026 environment ---------------------------------------------------
$vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
if (-not (Test-Path $vswhere)) { throw "vswhere.exe not found at $vswhere" }
$vsPath = & $vswhere -version '[18.0,19.0)' -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath | Select-Object -First 1
if (-not $vsPath) { throw 'Visual Studio 2026 (18.x) with the C++ x64 tools was not found. No other version is used.' }
$vcvars = Join-Path $vsPath 'VC\Auxiliary\Build\vcvars64.bat'
$env:PATH = "$(Split-Path $vswhere);$env:PATH"   # vcvars itself calls vswhere
# Import the vcvars64 environment into this PowerShell process.
cmd /c "`"$vcvars`" >nul && set" | ForEach-Object {
    if ($_ -match '^([^=]+)=(.*)$') { Set-Item -Path "env:$($Matches[1])" -Value $Matches[2] }
}
Write-Host "Using Visual Studio at $vsPath (cl $((Get-Command cl).Source))"

function Invoke-Tool([string]$exe, [string[]]$toolArgs) {
    & $exe @toolArgs
    if ($LASTEXITCODE -ne 0) { throw "$exe failed with exit code $LASTEXITCODE" }
}

# --- tree-sitter runtime ---------------------------------------------------------------
$ts = Get-Source 'tree-sitter' $TreeSitterVersion
$tsObj = Join-Path $objDir 'tree-sitter-lib.obj'
Invoke-Tool cl @('/nologo', '/c', '/O2', '/MT', '/std:c11', '/utf-8', '/W0',
    "/I$ts\lib\include", "/I$ts\lib\src", "/Fo$tsObj", "$ts\lib\src\lib.c")

# api.h has no __declspec(dllexport) under MSVC, so export every external ts_* function
# the object defines (taken from dumpbin, so only symbols that really exist are listed).
$defFile = Join-Path $objDir 'tree-sitter.def'
$symbols = & dumpbin /nologo /symbols $tsObj |
    Where-Object { $_ -match '\bSECT[0-9A-F]+\b.*\bExternal\s+\|\s+(ts_\w+)\s*$' } |
    ForEach-Object { $Matches[1] } | Sort-Object -Unique
if (-not $symbols) { throw 'No ts_* symbols found in tree-sitter object' }
@('LIBRARY tree-sitter', 'EXPORTS') + $symbols | Set-Content -Encoding ascii $defFile
Invoke-Tool link @('/nologo', '/DLL', "/DEF:$defFile", "/OUT:$outDir\tree-sitter.dll",
    "/IMPLIB:$objDir\tree-sitter.lib", $tsObj)
Write-Host "tree-sitter.dll: $($symbols.Count) exports"

# --- C++ grammar ----------------------------------------------------------------------
$cpp = Get-Source 'tree-sitter-cpp' $CppGrammarVersion
$parserObj  = Join-Path $objDir 'cpp-parser.obj'
$scannerObj = Join-Path $objDir 'cpp-scanner.obj'
Invoke-Tool cl @('/nologo', '/c', '/O1', '/MT', '/std:c11', '/utf-8', '/W0', "/I$cpp\src", "/Fo$parserObj", "$cpp\src\parser.c")
Invoke-Tool cl @('/nologo', '/c', '/O2', '/MT', '/std:c11', '/utf-8', '/W0', "/I$cpp\src", "/Fo$scannerObj", "$cpp\src\scanner.c")
Invoke-Tool link @('/nologo', '/DLL', "/OUT:$outDir\tree-sitter-cpp.dll",
    "/IMPLIB:$objDir\tree-sitter-cpp.lib", $parserObj, $scannerObj)

Write-Host "Natives written to $outDir"
