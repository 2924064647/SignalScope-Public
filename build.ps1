# SignalScope Public - offline APK build (aapt2 + javac + d8 + zipalign + apksigner)
# No Gradle, no network. Requires Android SDK build-tools + a JDK + Python 3.
param(
    [string]$Sdk       = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }),
    [string]$JavaHome  = $(if ($env:JAVA_HOME) { $env:JAVA_HOME } else { 'C:\Program Files\JetBrains\PyCharm 2026.2.4\jbr' }),
    [string]$Py        = $(if ($env:DSH_PYTHON) { $env:DSH_PYTHON } else { Join-Path $env:USERPROFILE '.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\python\python.exe' }),
    [ValidatePattern('^[A-Za-z0-9][A-Za-z0-9._-]*$')][string]$BuildTools = '36.1.0',
    [ValidatePattern('^[A-Za-z0-9][A-Za-z0-9._-]*$')][string]$Platform = 'android-34',
    [string]$Keystore = '',
    [switch]$SkipTests,
    [switch]$DebugBuild,
    [ValidateRange(1, 2100000000)][int]$VersionCode = 9,
    [ValidateNotNullOrEmpty()][ValidatePattern('^[^"\r\n\x00]+$')][string]$VersionName = '1.25.1'
)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
if ($SkipTests -and -not $DebugBuild -and -not $env:SIGNALSCOPE_ALLOW_SKIP_TESTS) {
    throw '-SkipTests is not allowed for release builds. Set SIGNALSCOPE_ALLOW_SKIP_TESTS=1 only for local troubleshooting.'
}

function Require-Path([string]$Path, [string]$Kind) {
    if (-not (Test-Path -LiteralPath $Path -PathType $Kind)) { throw "Required $Kind not found: $Path" }
}

# Refuse symlinks/junctions for output paths, including their ancestors. Do not
# clean the old build directory or follow a reparse point when publishing.
function Assert-PlainPath([string]$Path, [bool]$IsDirectory) {
    $current = $Path
    $directory = $IsDirectory
    while ($current) {
        $item = Get-Item -LiteralPath $current -Force -ErrorAction SilentlyContinue
        if ($null -ne $item -and (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
                ($item.PSIsContainer -ne $directory))) {
            throw "Unsafe output path (unexpected type or reparse point): $current"
        }
        $current = [IO.Path]::GetDirectoryName($current)
        $directory = $true
    }
}

function Find-SdkJar([string]$Name) {
    foreach ($directory in @((Join-Path $bt 'lib'), $bt, (Join-Path $bt '..\framework'))) {
        $candidate = Join-Path $directory $Name
        if (Test-Path -LiteralPath $candidate -PathType Leaf) { return $candidate }
    }
    throw "Required SDK jar not found: $Name (build-tools $BuildTools under $Sdk)"
}

function Run-Tool([string]$Step, [string]$Exe, [string[]]$Arguments) {
    & $Exe @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Step failed (exit $LASTEXITCODE)" }
}

function Compile-Java([string[]]$Sources, [string]$Classpath, [string]$Output, [string]$ArgFile) {
    if ($Sources.Count -eq 0) { throw "No Java sources for $Output" }
    # javac has its own @file syntax: quote each path, and use forward
    # slashes so that Windows backslashes cannot be read as escapes.
    $lines = foreach ($source in $Sources) { '"' + $source.Replace('\', '/') + '"' }
    [IO.File]::WriteAllLines($ArgFile, [string[]]$lines, $utf8NoBom)
    Run-Tool 'javac' $javac @('-J-Dfile.encoding=UTF-8', '-encoding', 'UTF-8', '-nowarn',
        '-source', '11', '-target', '11', '-classpath', $Classpath, '-d', $Output, "@$ArgFile")
}

function Link-Apk([string]$Manifest, [string]$Generated, [string]$BaseApk, [bool]$IsDebug) {
    $link = @('link', '-o', $BaseApk, '-I', $androidJar, '-A', $assets, '--manifest', $Manifest,
        '--java', $Generated, '--min-sdk-version', '24', '--target-sdk-version', '30',
        '--version-code', $VersionCode.ToString(), '--version-name', $VersionName)
    if ($IsDebug) { $link += '--debug-mode' }
    Run-Tool 'aapt2 link' $aapt2 ($link + "$b\res.zip")
}

# Resolve and validate all tools and inputs before creating any build output.
$Sdk = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Sdk)
$JavaHome = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($JavaHome)
$Py = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Py)
$bt = Join-Path $Sdk "build-tools\$BuildTools"
$aapt2 = Join-Path $bt 'aapt2.exe'
$align = Join-Path $bt 'zipalign.exe'
$dexdump = Join-Path $bt 'dexdump.exe'
$d8Jar = Find-SdkJar 'd8.jar'
$signJar = Find-SdkJar 'apksigner.jar'
$java = Join-Path $JavaHome 'bin\java.exe'
$javac = Join-Path $JavaHome 'bin\javac.exe'
$platformRoot = Join-Path $Sdk "platforms\$Platform"
$androidJar = Join-Path $platformRoot 'android.jar'
$apiVersions = Join-Path $platformRoot 'data\api-versions.xml'
$tools = Join-Path $root 'tools'
$jarPy = Join-Path $tools 'jar.py'
$packPy = Join-Path $tools 'pack.py'
$apiCheckPy = Join-Path $tools 'api24_check.py'
$allowlist = Join-Path $tools 'api24-allowlist.txt'
$releaseCertFile = Join-Path $tools 'release-cert.sha256'
$manifest = Join-Path $root 'AndroidManifest.xml'
$assets = Join-Path $root 'assets'
$res = Join-Path $root 'res'
$src = Join-Path $root 'src'
$test = Join-Path $root 'test'
$package = 'com.xinhaoshaobin.app.publicedition'
$debugPackage = "$package.debug"
foreach ($path in @($aapt2, $align, $dexdump, $java, $javac, $Py, $androidJar, $apiVersions,
        $jarPy, $packPy, $apiCheckPy, $allowlist, $manifest)) { Require-Path $path Leaf }
if (-not $DebugBuild) { Require-Path $releaseCertFile Leaf }
foreach ($path in @($assets, $res, $src)) { Require-Path $path Container }
$mainSources = @(Get-ChildItem -LiteralPath $src -Recurse -File -Filter '*.java' | Sort-Object FullName)
if ($mainSources.Count -eq 0) { throw "No Java sources in $src" }
if (-not $SkipTests) {
    Require-Path $test Container
    $testSources = @(Get-ChildItem -LiteralPath $test -Recurse -File -Filter '*.java' | Sort-Object Name)
    $testMains = @($testSources | Where-Object { $_.Name -like '*Test.java' })
    if ($testMains.Count -eq 0) { throw "No Java test entry points in $test" }
}

if ($DebugBuild) {
    # This branch never resolves the release key path or reads its password variables.
    if (-not [string]::IsNullOrWhiteSpace($Keystore)) { throw '-Keystore is only for release builds' }
    $keytool = Join-Path $JavaHome 'bin\keytool.exe'
    Require-Path $keytool Leaf
    $outputDir = Join-Path $root 'build-debug'
    $destination = Join-Path $outputDir 'SignalScope-Public-debug.apk'
    $ks = Join-Path $outputDir 'debug-signing.p12'
    Assert-PlainPath $ks $false
    $signOptions = @('--ks', $ks, '--ks-key-alias', 'androiddebugkey',
        '--ks-pass', 'env:SIGNALSCOPE_LOCAL_DEBUG_PASS', '--key-pass', 'env:SIGNALSCOPE_LOCAL_DEBUG_PASS')
} else {
    if ([string]::IsNullOrWhiteSpace($Keystore)) {
        $Keystore = if ($env:SIGNALSCOPE_KEYSTORE) { $env:SIGNALSCOPE_KEYSTORE }
            else { Join-Path $env:USERPROFILE '.signalscope-public\public-signing.jks' }
    }
    Require-Path $Keystore Leaf
    $ks = (Get-Item -LiteralPath $Keystore -Force).FullName
    if ($ks.StartsWith(($root.TrimEnd('\') + '\'), [StringComparison]::OrdinalIgnoreCase)) {
        throw 'Keep the release signing key outside the project directory'
    }
    if ([string]::IsNullOrEmpty($env:SIGNALSCOPE_STORE_PASS)) {
        throw 'SIGNALSCOPE_STORE_PASS is not set; refusing to use a hard-coded signing password'
    }
    $keyPass = if ([string]::IsNullOrEmpty($env:SIGNALSCOPE_KEY_PASS)) { 'env:SIGNALSCOPE_STORE_PASS' }
        else { 'env:SIGNALSCOPE_KEY_PASS' }
    $outputDir = $root
    $destination = Join-Path $root 'SignalScope-Public.apk'
    $signOptions = @('--ks', $ks, '--ks-pass', 'env:SIGNALSCOPE_STORE_PASS', '--key-pass', $keyPass)
}
Assert-PlainPath $destination $false

# A fresh same-volume staging path per invocation; never delete a caller's
# build tree, and never write any build step directly to the final APK path.
$b = Join-Path $outputDir ('.stage-' + [Guid]::NewGuid().ToString('N'))
Assert-PlainPath $b $true
if (-not (Test-Path -LiteralPath $outputDir -PathType Container)) {
    [IO.Directory]::CreateDirectory($outputDir) | Out-Null
}
New-Item -ItemType Directory -Path $b | Out-Null
try {
    New-Item -ItemType Directory -Path "$b\gen", "$b\classes", "$b\dex" | Out-Null
    Write-Host '[1/10] aapt2 compile'
    Run-Tool 'aapt2 compile' $aapt2 @('compile', '--dir', $res, '-o', "$b\res.zip")

    if (-not $DebugBuild -or -not $SkipTests) {
        Write-Host '[2/10] aapt2 link (release package)'
        Link-Apk $manifest "$b\gen" "$b\base.apk" $false
        Write-Host '[3/10] javac (release package)'
        $generated = @(Get-ChildItem -LiteralPath "$b\gen" -Recurse -File -Filter '*.java' | Sort-Object FullName)
        Compile-Java @($mainSources.FullName + $generated.FullName) $androidJar "$b\classes" "$b\sources.txt"
    }

    if (-not $SkipTests) {
        Write-Host '[4/10] host Java unit tests (original sources and package)'
        $testOut = Join-Path $b 'test-classes'
        New-Item -ItemType Directory -Path $testOut | Out-Null
        Compile-Java $testSources.FullName "$b\classes;$androidJar" $testOut "$b\test-sources.txt"
        Push-Location -LiteralPath $root
        try {
            foreach ($f in $testMains) {
                $cls = "$package.$($f.BaseName)"
                Run-Tool "unit test $cls" $java @('-Dfile.encoding=UTF-8', '-classpath',
                    "$b\classes;$testOut;$androidJar", $cls)
            }
        } finally { Pop-Location }
    } else { Write-Host '[4/10] host Java unit tests SKIPPED (-SkipTests)' }

    $classes = "$b\classes"
    $baseApk = "$b\base.apk"
    if ($DebugBuild) {
        Write-Host 'Linking and compiling isolated .debug package'
        $debugSrc = Join-Path $b 'debug-src'
        $debugGen = Join-Path $b 'debug-gen'
        $classes = Join-Path $b 'debug-classes'
        $baseApk = Join-Path $b 'debug-base.apk'
        $debugManifest = Join-Path $b 'debug-manifest.xml'
        New-Item -ItemType Directory -Path $debugSrc, $debugGen, $classes | Out-Null
        # Keep release source untouched. Rename the Java package, all explicit
        # package references and the hard-coded sharing authority in lockstep.
        $manifestText = [IO.File]::ReadAllText($manifest)
        if (-not $manifestText.Contains('package="' + $package + '"')) {
            throw 'Debug build expects the release manifest package to match the Java package'
        }
        [IO.File]::WriteAllText($debugManifest, $manifestText.Replace($package, $debugPackage), $utf8NoBom)
        $debugSources = foreach ($source in $mainSources) {
            $copy = Join-Path $debugSrc ($source.FullName.Substring($src.Length + 1))
            [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($copy)) | Out-Null
            $text = [IO.File]::ReadAllText($source.FullName)
            [IO.File]::WriteAllText($copy, $text.Replace($package, $debugPackage), $utf8NoBom)
            $copy
        }
        Link-Apk $debugManifest $debugGen $baseApk $true
        $debugGenerated = @(Get-ChildItem -LiteralPath $debugGen -Recurse -File -Filter '*.java' | Sort-Object FullName)
        Compile-Java @($debugSources + $debugGenerated.FullName) $androidJar $classes "$b\debug-sources.txt"
    }

    Write-Host '[5/10] d8'
    # Using the official SDK JAR entry point avoids .bat/cmd re-parsing paths.
    Run-Tool 'jar' $Py @($jarPy, $classes, "$b\classes.jar")
    $dexMode = if ($DebugBuild) { '--debug' } else { '--release' }
    Run-Tool 'd8' $java @('-Xmx1024M', '-Xss1m', '-cp', $d8Jar, 'com.android.tools.r8.D8',
        '--min-api', '24', '--lib', $androidJar, $dexMode, '--output', "$b\dex", "$b\classes.jar")
    Require-Path "$b\dex\classes.dex" Leaf

    Write-Host '[6/10] API 24 check'
    Run-Tool 'API 24 check' $Py @($apiCheckPy, "$b\dex", $apiVersions, $dexdump, $allowlist)

    Write-Host '[7/10] package and zipalign'
    Run-Tool 'pack' $Py @($packPy, $baseApk, "$b\dex", "$b\unaligned.apk")
    Run-Tool 'zipalign' $align @('-f', '-p', '4', "$b\unaligned.apk", "$b\aligned.apk")

    Write-Host '[8/10] apksigner'
    $signedTmp = Join-Path $b 'signed.apk'
    try {
        if ($DebugBuild) {
            # The conventional Android debug password is public, for this
            # local test key only. Never reuse it for release signing.
            $savedDebugPass = $env:SIGNALSCOPE_LOCAL_DEBUG_PASS
            $env:SIGNALSCOPE_LOCAL_DEBUG_PASS = 'android'
            Assert-PlainPath $ks $false
            if (-not (Test-Path -LiteralPath $ks -PathType Leaf)) {
                $newDebugKey = Join-Path $b 'debug-signing.p12'
                Run-Tool 'keytool (local debug key)' $keytool @('-genkeypair', '-keystore', $newDebugKey,
                    '-storetype', 'PKCS12', '-storepass:env', 'SIGNALSCOPE_LOCAL_DEBUG_PASS',
                    '-keypass:env', 'SIGNALSCOPE_LOCAL_DEBUG_PASS', '-alias', 'androiddebugkey',
                    '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000',
                    '-dname', 'CN=Android Debug,O=SignalScope Public,C=US')
                Assert-PlainPath $ks $false
                [IO.File]::Move($newDebugKey, $ks)
            }
        }
        Run-Tool 'apksigner sign' $java (@('-Xmx1024M', '-Xss1m', '-jar', $signJar, 'sign') + $signOptions +
            @('--v1-signing-enabled', 'true', '--v2-signing-enabled', 'true', '--out', $signedTmp, "$b\aligned.apk"))
    } finally {
        if ($DebugBuild) { $env:SIGNALSCOPE_LOCAL_DEBUG_PASS = $savedDebugPass }
    }
    Require-Path $signedTmp Leaf

    Write-Host '[9/10] independently verify signature and alignment of signed APK'
    $verifyCmd = '"' + $java + '" -jar "' + $signJar + '" verify --verbose --print-certs "' +
        $signedTmp + '" 2>&1'
    $verifyOut = @(& cmd /c $verifyCmd)
    $verifyOut | ForEach-Object { Write-Host $_ }
    if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed (exit $LASTEXITCODE)" }
    if (-not $DebugBuild) {
        $expectedSigner = if ($env:SIGNALSCOPE_EXPECTED_SIGNER) {
            $env:SIGNALSCOPE_EXPECTED_SIGNER.Trim().ToLowerInvariant()
        } else {
            ((Get-Content -LiteralPath $releaseCertFile -Raw).Trim() -split '\s+')[0].ToLowerInvariant()
        }
        if ($expectedSigner -notmatch '^[0-9a-f]{64}$') { throw "Invalid expected signer SHA-256: $expectedSigner" }
        $verifyText = ($verifyOut -join "`n")
        if ($verifyText -match 'CN=Android Debug') { throw 'Refusing to publish an APK signed with the Android debug key' }
        $signerMatch = [regex]::Match($verifyText,
            'Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]{64})')
        if (-not $signerMatch.Success) { throw 'Could not read the signer certificate SHA-256 from apksigner output' }
        $actualSigner = $signerMatch.Groups[1].Value.ToLowerInvariant()
        if ($actualSigner -ne $expectedSigner) {
            throw "Release signer mismatch: expected $expectedSigner, got $actualSigner; refusing to publish. Only change tools\release-cert.sha256 for an intentional key rotation."
        }
        Write-Host ("Signer certificate SHA-256 pinned: {0}" -f $actualSigner)
    }
    Run-Tool 'zipalign check' $align @('-c', '-p', '4', $signedTmp)

    Write-Host '[10/10] publish verified APK'
    $length = (Get-Item -LiteralPath $signedTmp).Length
    $sha = (Get-FileHash -LiteralPath $signedTmp -Algorithm SHA256).Hash
    Assert-PlainPath $destination $false
    if (Test-Path -LiteralPath $destination -PathType Leaf) {
        # File.Replace works on the same volume and atomically swaps in the
        # verified APK. A failure (e.g. locked destination) is not retried as
        # delete/copy; the old APK is never intentionally removed first.
        [IO.File]::Replace($signedTmp, $destination, [NullString]::Value)
    } else {
        [IO.File]::Move($signedTmp, $destination)
    }
    Write-Host ('OK -> {0} ({1:N0} bytes) SHA256={2}' -f $destination, $length, $sha)
} finally {
    try {
        Assert-PlainPath $b $true
        if ([IO.Directory]::Exists($b)) { [IO.Directory]::Delete($b, $true) }
    } catch { Write-Warning "Could not clean staging directory $b : $_" }
}
