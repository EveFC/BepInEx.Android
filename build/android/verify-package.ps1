param(
    [string]$Path = 'bin/BepInEx.Android.zip'
)

$ErrorActionPreference = 'Stop'

# The native build can report a warning and still produce a managed DLL.
# Check the embedded resources in the actual archive without executing its code.
function Assert-EmbeddedHelper {
    param([System.IO.Compression.ZipArchiveEntry]$Entry, [string]$Name)

    $stream = $Entry.Open()
    $buffer = [System.IO.MemoryStream]::new()
    $pe = $null
    try {
        $stream.CopyTo($buffer)
        $buffer.Position = 0
        $pe = [System.Reflection.PortableExecutable.PEReader]::new($buffer)
        $metadata = [System.Reflection.Metadata.PEReaderExtensions]::GetMetadataReader($pe)
        foreach ($handle in $metadata.ManifestResources) {
            $resource = $metadata.GetManifestResource($handle)
            if ($resource.Implementation.IsNil -and $metadata.GetString($resource.Name) -ceq $Name) {
                return
            }
        }
        throw "Missing embedded $Name in $($Entry.FullName)"
    }
    finally {
        if ($pe) { $pe.Dispose() }
        $buffer.Dispose()
        $stream.Dispose()
    }
}

$zip = [System.IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $Path).Path)
try {
    $helpers = @{
        'core/Il2CppInterop.HarmonySupport.dll' = 'bridge_helper_arm64_linux.so'
        'core/MonoMod.Core.dll' = 'exhelper_linux_arm64.so'
    }
    $required = @(
        'config/BepInEx.cfg'
        'core/BepInEx.Core.dll'
        'core/BepInEx.Preloader.Core.dll'
        'core/BepInEx.Unity.IL2CPP.dll'
        'core/Cpp2IL.Core.dll'
        'core/Il2CppInterop.Runtime.dll'
    )
    foreach ($name in $required + $helpers.Keys) {
        $entry = $zip.GetEntry($name)
        if (!$entry -or !$entry.Length) { throw "Missing or empty $name in $Path" }
        if ($helpers.ContainsKey($name)) {
            Assert-EmbeddedHelper $entry $helpers[$name]
        }
    }
    Write-Host "Verified $Path and both embedded ARM64 helpers."
}
finally {
    $zip.Dispose()
}
